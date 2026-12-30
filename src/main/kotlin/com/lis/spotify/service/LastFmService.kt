package com.lis.spotify.service

import com.google.common.cache.Cache
import com.lis.spotify.AppEnvironment.LastFm
import com.lis.spotify.MAX_RECENT_TRACKS_PAGES
import com.lis.spotify.boundedCache
import com.lis.spotify.domain.Song
import com.lis.spotify.persistence.CachedLastFmRecentTracksPage
import com.lis.spotify.persistence.LastFmRecentTracksCacheStore
import com.lis.spotify.persistence.StoredLastFmRecentTracksPage
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpStatusCodeException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonToken
import tools.jackson.module.kotlin.jacksonObjectMapper

@Service
class LastFmService(
  private val lastFmAuthService: LastFmAuthenticationService,
  private val lastFmRecentTracksCacheStore: LastFmRecentTracksCacheStore,
  private val clock: Clock,
  @Value("\${lastfm.recent-tracks.max-parallelism:4}")
  configuredRecentTracksParallelism: Int = DEFAULT_RECENT_TRACKS_MAX_PARALLELISM,
  @Value("\${lastfm.recent-tracks.cache-ttl:PT168H}")
  configuredCacheTtl: Duration = DEFAULT_CACHE_TTL,
  @Value("\${lastfm.recent-tracks.persistent-cache.enabled:false}")
  configuredPersistentRecentTracksCacheEnabled: Boolean =
    DEFAULT_PERSISTENT_RECENT_TRACKS_CACHE_ENABLED,
  restTemplateBuilder: RestTemplateBuilder = RestTemplateBuilder(),
) {

  internal var rest = restTemplateBuilder.withDefaultTimeouts().build()
  internal var sleeper: LastFmSleeper = LastFmSleeper { millis -> Thread.sleep(millis) }
  internal var recentTracksParallelism = configuredRecentTracksParallelism.coerceAtLeast(1)
  private val cacheTtl = configuredCacheTtl
  internal var persistentRecentTracksCacheEnabled = configuredPersistentRecentTracksCacheEnabled

  private val logger = LoggerFactory.getLogger(LastFmService::class.java)
  private val mapper = jacksonObjectMapper()
  private val recentTracksCache: Cache<String, StoredLastFmRecentTracksPage> =
    boundedCache(MAX_RECENT_TRACKS_PAGES, cacheTtl)
  private val similarTracksCache: Cache<String, List<LastFmSimilarTrack>> =
    boundedCache(1_024, Duration.ofHours(1))
  private val similarArtistsCache: Cache<String, List<LastFmSimilarArtist>> =
    boundedCache(1_024, Duration.ofHours(1))
  // One complete library can contain up to 10,000 artists.
  private val libraryExportCache: Cache<String, LastFmLibraryExport> =
    boundedCache(8, Duration.ofHours(1))

  private val libraryExportLoads =
    ConcurrentHashMap<String, CompletableFuture<LastFmLibraryExport>>()

  private fun buildUri(method: String, params: Map<String, Any>, sessionKey: String?): URI {
    var builder =
      UriComponentsBuilder.fromUriString(LastFm.API_URL)
        .queryParam("method", method)
        .queryParam("api_key", LastFm.API_KEY)
        .queryParam("format", "json")
    if (!sessionKey.isNullOrBlank()) {
      builder = builder.queryParam("sk", sessionKey)
    }
    params.forEach { (key, value) -> builder = builder.queryParam(key, value) }
    return builder.build().toUri()
  }

  private fun cachedRecentPage(
    key: String,
    requestedPage: Int,
    first: CachedLastFmRecentTracksPage? = null,
  ): CachedLastFmRecentTracksPage? {
    val stored = findFreshRecentTracksPage(key, clock.instant()) ?: return null
    val cached = readCachedRecentTracksPage(key, stored) ?: return null
    if (cached.songs.any { it.artist.isBlank() || it.title.isBlank() }) return null
    return cached.takeIf { it.isComplete(requestedPage) && it.sameHistoryAs(first) }
  }

  /** A changed total means this page cannot be combined with the rest of the year. */
  private fun fetchRecent(
    user: String,
    from: Long,
    to: Long,
    page: Int,
    sessionKey: String?,
    firstPage: CachedLastFmRecentTracksPage? = null,
  ): CachedLastFmRecentTracksPage? {
    val cacheKey = cacheKey(user, from, to, page, sessionKey)
    // The caller handles the first cache lookup so it can restart once with a fresh first page.
    if (firstPage != null) {
      cachedRecentPage(cacheKey, page, firstPage)?.let {
        return it
      }
    }
    val now = clock.instant()

    val uri =
      buildUri(
        "user.getRecentTracks",
        mapOf(
          "user" to user,
          "from" to from,
          "to" to to,
          "page" to page,
          "limit" to RECENT_TRACKS_PAGE_SIZE,
        ),
        sessionKey,
      )
    val recentTracksPage = fetchRecentTracksPage(uri, "recent tracks", page)
    if (!recentTracksPage.sameHistoryAs(firstPage)) return null
    saveRecentTracksPage(
      cacheKey = cacheKey,
      user = user,
      from = from,
      to = to,
      page = page,
      sessionKey = sessionKey,
      recentTracksPage = recentTracksPage,
      now = now,
    )
    return recentTracksPage
  }

  private fun CachedLastFmRecentTracksPage.sameHistoryAs(first: CachedLastFmRecentTracksPage?) =
    first == null ||
      (first.totalPages == totalPages &&
        first.totalTracks == totalTracks &&
        first.pageSize == pageSize)

  private fun CachedLastFmRecentTracksPage.isComplete(requestedPage: Int): Boolean {
    // Older entries have no page metadata. Never trust a cached empty/error page from that format.
    if (page == null) {
      return requestedPage == 1 &&
        totalPages == 1 &&
        totalTracks == null &&
        pageSize == null &&
        songs.size in 1..RECENT_TRACKS_PAGE_SIZE
    }
    val size = pageSize ?: RECENT_TRACKS_PAGE_SIZE
    if (page != requestedPage || totalPages < 0 || requestedPage !in 1..maxOf(1, totalPages))
      return false
    if (size !in 1..RECENT_TRACKS_PAGE_SIZE || songs.size > size) return false
    if (totalPages == 0) return songs.isEmpty() && (totalTracks == null || totalTracks == 0L)
    // A now-playing row is excluded before counting completed scrobbles.
    val total = totalTracks
    if (total == null) {
      if (requestedPage == totalPages)
        return totalPages == 1 || pageSize == null || songs.isNotEmpty()
      return songs.isNotEmpty() && (pageSize == null || songs.size == size)
    }
    if (total < 0) return false
    val expectedPages = if (total == 0L) 1L else 1 + (total - 1) / size
    val remaining = total - (requestedPage - 1L) * size
    return expectedPages == totalPages.toLong() &&
      minOf(size.toLong(), remaining) == songs.size.toLong()
  }

  private fun fetchRecentTracksPage(
    uri: URI,
    context: String,
    currentPage: Int,
  ): CachedLastFmRecentTracksPage {
    return executeWithRetries(context) {
      parseRecentTracksPage(rest.getForObject(uri, String::class.java).orEmpty(), currentPage)
    }
  }

  private fun fetchPayload(uri: URI, context: String): Map<String, Any?> {
    return executeWithRetries(context) {
      rest
        .getForObject(uri, Map::class.java)
        ?.entries
        ?.associate { (key, value) -> key.toString() to value }
        .orEmpty()
    }
  }

  private fun <T> executeWithRetries(context: String, request: () -> T): T {
    var attempt = 1
    while (true) {
      try {
        return request()
      } catch (ex: HttpStatusCodeException) {
        val err = parseError(ex)
        if (err.code == AUTHENTICATION_REQUIRED_CODE) {
          logger.warn("Last.fm authentication expired during {}", context)
          throw AuthenticationRequiredException("LASTFM")
        }
        if (shouldRetry(err, ex.statusCode.value(), attempt)) {
          val delayMs = retryDelayMs(attempt)
          logger.warn(
            "Last.fm transient error {} on attempt {}/{} for {}, retrying in {}ms",
            err.code,
            attempt,
            LASTFM_FETCH_ATTEMPTS,
            context,
            delayMs,
          )
          sleeper.sleep(delayMs)
          attempt++
          continue
        }
        logger.error("Last.fm error during {} (code {})", context, err.code)
        throw err
      } catch (ex: ResourceAccessException) {
        if (attempt < LASTFM_FETCH_ATTEMPTS) {
          val delayMs = retryDelayMs(attempt)
          logger.warn(
            "Last.fm network error on attempt {}/{} for {}, retrying in {}ms",
            attempt,
            LASTFM_FETCH_ATTEMPTS,
            context,
            delayMs,
          )
          sleeper.sleep(delayMs)
          attempt++
          continue
        }
        logger.error("Last.fm network error during {} ({})", context, ex.javaClass.simpleName)
        throw LastFmException(503, "Last.fm network request failed")
      }
    }
  }

  private fun parseError(ex: HttpStatusCodeException): LastFmException {
    // Upstream messages and HTTP exception text can include a login or the request URI.
    val code =
      try {
        val body = mapper.readValue(ex.responseBodyAsString, Map::class.java) as Map<*, *>
        (body["error"] as? Int) ?: ex.statusCode.value()
      } catch (_: Exception) {
        ex.statusCode.value()
      }
    return LastFmException(code, "Last.fm request failed (code $code)")
  }

  fun userExists(lastFmLogin: String): Boolean {
    logger.debug("Checking Last.fm profile")
    if (lastFmLogin.isBlank()) throw LastFmException(400, "user is required")
    val uri = buildUri("user.getInfo", mapOf("user" to lastFmLogin), null)
    return try {
      rest.getForObject(uri, Map::class.java)
      true
    } catch (ex: HttpStatusCodeException) {
      val err = parseError(ex)
      return if (err.code == 6) {
        logger.debug("Last.fm profile not found")
        false
      } else {
        logger.error("Last.fm profile lookup failed with code {}", err.code)
        throw err
      }
    } catch (ex: ResourceAccessException) {
      logger.error("Last.fm profile request failed ({})", ex.javaClass.simpleName)
      throw LastFmException(503, "Last.fm network request failed")
    }
  }

  fun yearlyChartlist(
    spotifyClientId: String,
    year: Int,
    lastFmLogin: String,
    limit: Int = Int.MAX_VALUE,
    startPage: Int = 1,
    sessionKey: String? = null,
  ): List<Song> {
    logger.info("Fetching Last.fm chart for year {}", year)
    if (lastFmLogin.isBlank()) throw LastFmException(400, "user is required")
    val from = LocalDate.of(year, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
    val to = LocalDate.of(year, 12, 31).atTime(23, 59, 59).toEpochSecond(ZoneOffset.UTC)
    suspend fun collectYear(firstPage: CachedLastFmRecentTracksPage): List<Song>? {
      if (firstPage.songs.isEmpty()) return emptyList()

      val pagesToFetch =
        pagesToFetch(
          firstPage.totalPages,
          startPage,
          limit,
          firstPage.pageSize ?: RECENT_TRACKS_PAGE_SIZE,
        )
      val songs = mutableListOf<Song>()
      appendSongsWithinLimit(songs, firstPage.songs, limit)
      var fetchedPages = 1
      val pageBatches = pagesToFetch.chunked(recentTracksParallelism.coerceAtLeast(1))

      if (songs.size < limit && pageBatches.isNotEmpty()) {
        var limitReached = false
        for ((index, pageBatch) in pageBatches.withIndex()) {
          val batchResults = coroutineScope {
            pageBatch
              .map { page ->
                async(Dispatchers.IO) {
                  page to fetchRecent(lastFmLogin, from, to, page, sessionKey, firstPage)
                }
              }
              .awaitAll()
              .sortedBy { it.first }
          }
          fetchedPages += batchResults.size
          for ((_, pageResult) in batchResults) {
            if (pageResult == null) return null
            if (appendSongsWithinLimit(songs, pageResult.songs, limit)) {
              limitReached = true
              break
            }
          }
          logger.debug(
            "yearlyChartlist {} completed batch {}/{} ({} pages fetched, {} songs accumulated)",
            year,
            index + 1,
            pageBatches.size,
            fetchedPages,
            songs.size,
          )
          if (limitReached) {
            break
          }
        }
      }

      logger.debug(
        "yearlyChartlist {} fetched {} pages and returned {} songs",
        year,
        fetchedPages,
        songs.size,
      )
      return songs
    }

    return runBlocking(Dispatchers.IO) {
      val key = cacheKey(lastFmLogin, from, to, startPage, sessionKey)
      val cached = cachedRecentPage(key, startPage)
      // New scrobbles can shift a live page relative to a cached one. Discard the partial pass.
      if (cached != null) {
        collectYear(cached)?.let {
          return@runBlocking it
        }
      }
      val fresh = fetchRecent(lastFmLogin, from, to, startPage, sessionKey) ?: invalidRecentPage()
      collectYear(fresh) ?: invalidRecentPage()
    }
  }

  /** Match the seven pages of all-time favorites from the original playlist builder. */
  suspend fun globalChartlist(lastFmLogin: String, sessionKey: String? = null): List<Song> {
    val login = lastFmLogin.trim()
    if (login.isEmpty()) throw LastFmException(400, "user is required")
    val songs = mutableListOf<Song>()
    var expectedPages: Int? = null
    for (page in 1..GLOBAL_CHART_MAX_PAGES) {
      currentCoroutineContext().ensureActive()
      val uri =
        buildUri(
          "user.getTopTracks",
          mapOf(
            "user" to login,
            "period" to "overall",
            "page" to page,
            "limit" to GLOBAL_CHART_PAGE_SIZE,
          ),
          sessionKey,
        )
      val payload = fetchPayload(uri, "all-time top tracks")
      currentCoroutineContext().ensureActive()
      val chart = payload["toptracks"] as? Map<*, *> ?: invalidChart()
      val attributes = chart["@attr"] as? Map<*, *> ?: invalidChart()
      val totalPages = attributes["totalPages"]?.toString()?.toIntOrNull() ?: invalidChart()
      if (totalPages < 0 || (expectedPages != null && totalPages != expectedPages)) invalidChart()
      expectedPages = totalPages
      if (
        ("page" in attributes || totalPages > 1) &&
          attributes["page"]?.toString()?.toIntOrNull() != page
      )
        invalidChart()
      val rows = chartRows(chart, allowEmpty = totalPages == 0)
      // A truncated page would turn previously matched favorites into deletions.
      if (
        rows.size > GLOBAL_CHART_PAGE_SIZE ||
          (page < totalPages && rows.size != GLOBAL_CHART_PAGE_SIZE) ||
          (totalPages == 0 && rows.isNotEmpty()) ||
          (page > 1 && rows.isEmpty())
      )
        invalidChart()
      if ("total" in attributes) {
        val total = attributes["total"]?.toString()?.toLongOrNull() ?: invalidChart()
        val received = songs.size.toLong() + rows.size
        if (page < totalPages && total <= received) invalidChart()
        if (page >= totalPages && total != received) invalidChart()
      }
      songs += rows.map(::chartSong)
      if (page >= totalPages) break
    }
    return songs.distinctBy { it.normalizedKey() }
  }

  /**
   * Last.fm's chart endpoint accepts a UTC interval. Never use a default weekly chart for a year.
   */
  fun yearlyTopTracks(lastFmLogin: String, year: Int, sessionKey: String? = null): List<Song> {
    val login = lastFmLogin.trim()
    if (login.isEmpty()) throw LastFmException(400, "user is required")
    val start = LocalDate.of(year, 1, 1)
    val from = start.atStartOfDay().toEpochSecond(ZoneOffset.UTC)
    val to =
      minOf(
        start.plusYears(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC),
        clock.instant().epochSecond,
      )
    if (to <= from) return emptyList()
    val uri =
      buildUri(
        "user.getWeeklyTrackChart",
        mapOf("user" to login, "from" to from, "to" to to),
        sessionKey,
      )
    val chart =
      fetchPayload(uri, "yearly top tracks")["weeklytrackchart"] as? Map<*, *> ?: invalidChart()
    val attributes = chart["@attr"] as? Map<*, *> ?: invalidChart()
    if (parseLongValue(attributes["from"]) != from || parseLongValue(attributes["to"]) != to)
      invalidChart()
    return chartRows(chart, allowEmpty = true)
      .map { row ->
        val count = parseLongValue(row["playcount"])?.takeIf { it > 0 } ?: invalidChart()
        chartSong(row) to count
      }
      .sortedByDescending { it.second }
      .map { it.first }
      .distinctBy { it.normalizedKey() }
      .take(GLOBAL_CHART_MAX_PAGES * GLOBAL_CHART_PAGE_SIZE)
  }

  private fun chartRows(chart: Map<*, *>, allowEmpty: Boolean): List<Map<*, *>> =
    when (val tracks = chart["track"]) {
      is List<*> -> tracks.map { it as? Map<*, *> ?: invalidChart() }
      is Map<*, *> -> listOf(tracks)
      null -> if (allowEmpty) emptyList() else invalidChart()
      else -> invalidChart()
    }

  private fun chartSong(track: Map<*, *>): Song {
    val artist = track["artist"] as? Map<*, *> ?: invalidChart()
    val name = (artist["name"] ?: artist["#text"]) as? String
    val title = track["name"] as? String
    if (name.isNullOrBlank() || title.isNullOrBlank()) invalidChart()
    return Song(name.trim(), title.trim())
  }

  private fun invalidChart(): Nothing =
    throw LastFmException(502, "Last.fm returned an incomplete or unexpected track chart.")

  fun trackSimilar(artist: String, track: String, limit: Int = 20): List<LastFmSimilarTrack> {
    require(artist.isNotBlank()) { "artist is required" }
    require(track.isNotBlank()) { "track is required" }
    val normalizedLimit = limit.coerceIn(1, 100)
    val cacheKey = sha256("track.getSimilar|${artist.trim()}|${track.trim()}|$normalizedLimit")
    similarTracksCache.getIfPresent(cacheKey)?.let { cached ->
      logger.debug("Last.fm similar track cache hit {}", cacheKey)
      return cached
    }

    val payload =
      fetchPayload(
        buildUri(
          "track.getSimilar",
          mapOf(
            "artist" to artist.trim(),
            "track" to track.trim(),
            "limit" to normalizedLimit,
            "autocorrect" to 1,
          ),
          null,
        ),
        "similar tracks for $artist - $track",
      )
    val similarTracks = parseSimilarTracks(payload, normalizedLimit)
    similarTracksCache.put(cacheKey, similarTracks)
    return similarTracks
  }

  fun artistSimilar(artist: String, limit: Int = 20): List<LastFmSimilarArtist> {
    require(artist.isNotBlank()) { "artist is required" }
    val normalizedLimit = limit.coerceIn(1, 100)
    val cacheKey = sha256("artist.getSimilar|${artist.trim()}|$normalizedLimit")
    similarArtistsCache.getIfPresent(cacheKey)?.let { cached ->
      logger.debug("Last.fm similar artist cache hit {}", cacheKey)
      return cached
    }

    val payload =
      fetchPayload(
        buildUri(
          "artist.getSimilar",
          mapOf("artist" to artist.trim(), "limit" to normalizedLimit, "autocorrect" to 1),
          null,
        ),
        "similar artists for $artist",
      )
    val similarArtists = parseSimilarArtists(payload, normalizedLimit)
    similarArtistsCache.put(cacheKey, similarArtists)
    return similarArtists
  }

  fun libraryArtists(
    user: String,
    page: Int = 1,
    limit: Int = LIBRARY_ARTISTS_MAX_PAGE_SIZE,
  ): LastFmLibraryPage {
    val normalizedUser = user.trim()
    require(normalizedUser.isNotBlank()) { "user is required" }
    require(page >= 1) { "page must be >= 1" }
    require(limit in 1..LIBRARY_ARTISTS_MAX_PAGE_SIZE) {
      "limit must be between 1 and $LIBRARY_ARTISTS_MAX_PAGE_SIZE"
    }

    val payload =
      fetchPayload(
        buildUri(
          "library.getArtists",
          mapOf("user" to normalizedUser, "page" to page, "limit" to limit),
          null,
        ),
        "library artists page $page",
      )
    return parseLibraryArtists(payload, page, limit)
  }

  fun libraryExport(user: String): LastFmLibraryExport {
    val normalizedUser = user.trim()
    require(normalizedUser.isNotBlank()) { "user is required" }
    val cacheKey = normalizedUser.lowercase()
    libraryExportCache.getIfPresent(cacheKey)?.let {
      return it
    }
    val pending = CompletableFuture<LastFmLibraryExport>()
    val existing = libraryExportLoads.putIfAbsent(cacheKey, pending)
    if (existing != null) {
      return try {
        existing.get(LIBRARY_EXPORT_WAIT_MS, TimeUnit.MILLISECONDS)
      } catch (ex: TimeoutException) {
        throw LastFmLibraryBusyException(ex)
      } catch (ex: InterruptedException) {
        Thread.currentThread().interrupt()
        throw LastFmLibraryBusyException(ex)
      } catch (ex: ExecutionException) {
        throw ex.cause ?: ex
      }
    }
    try {
      val export =
        libraryExportCache.getIfPresent(cacheKey)
          ?: loadLibraryExport(normalizedUser).also { libraryExportCache.put(cacheKey, it) }
      pending.complete(export)
      return export
    } catch (ex: Throwable) {
      pending.completeExceptionally(ex)
      throw ex
    } finally {
      libraryExportLoads.remove(cacheKey, pending)
    }
  }

  private fun loadLibraryExport(normalizedUser: String): LastFmLibraryExport {
    val firstPage = libraryArtists(normalizedUser)
    if (firstPage.totalPages > LIBRARY_EXPORT_MAX_PAGES) {
      throw LastFmException(
        500,
        "Last.fm library exceeds the maximum export size of $LIBRARY_EXPORT_MAX_PAGES pages",
      )
    }
    val allArtists = mutableListOf<LastFmLibraryArtist>()
    allArtists += firstPage.artists

    if (firstPage.totalPages > 1) {
      runBlocking(Dispatchers.IO) {
        (2..firstPage.totalPages)
          .toList()
          .chunked(recentTracksParallelism.coerceAtLeast(1))
          .forEach { pageBatch ->
            val pages = coroutineScope {
              pageBatch
                .map { page -> async(Dispatchers.IO) { libraryArtists(normalizedUser, page) } }
                .awaitAll()
                .sortedBy { it.page }
            }
            pages.forEach { allArtists += it.artists }
          }
      }
    }

    return LastFmLibraryExport(
      user = normalizedUser,
      artists = allArtists,
      totalArtists = firstPage.total,
      totalScrobbles = allArtists.sumOf { it.playcount },
    )
  }

  private fun parseLibraryArtists(
    payload: Map<String, Any?>,
    requestedPage: Int,
    requestedLimit: Int,
  ): LastFmLibraryPage {
    val artistsPayload =
      payload["artists"] as? Map<*, *>
        ?: return LastFmLibraryPage(
          artists = emptyList(),
          page = requestedPage,
          perPage = requestedLimit,
          totalPages = requestedPage,
          total = 0,
        )
    val attributes = artistsPayload["@attr"] as? Map<*, *>
    val artistItems =
      when (val artists = artistsPayload["artist"]) {
        is List<*> -> artists
        is Map<*, *> -> listOf(artists)
        else -> emptyList()
      }

    val artists = artistItems.mapNotNull { artist ->
      val map = artist as? Map<*, *> ?: return@mapNotNull null
      val name = map["name"] as? String ?: return@mapNotNull null
      if (name.isBlank()) return@mapNotNull null
      LastFmLibraryArtist(
        name = name,
        playcount = parseLongValue(map["playcount"]) ?: 0,
        mbid = (map["mbid"] as? String)?.takeIf { it.isNotBlank() },
        url = (map["url"] as? String)?.takeIf { it.isNotBlank() },
      )
    }

    val page = parseIntValue(attributes?.get("page")) ?: requestedPage
    return LastFmLibraryPage(
      artists = artists,
      page = page,
      perPage = parseIntValue(attributes?.get("perPage")) ?: requestedLimit,
      totalPages = parseIntValue(attributes?.get("totalPages")) ?: page,
      total = parseLongValue(attributes?.get("total")) ?: artists.size.toLong(),
    )
  }

  private fun parseIntValue(value: Any?): Int? {
    return when (value) {
      is Number -> value.toInt()
      is String -> value.toIntOrNull()
      else -> null
    }
  }

  private fun parseLongValue(value: Any?): Long? {
    return when (value) {
      is Number -> value.toLong()
      is String -> value.toLongOrNull()
      else -> null
    }
  }

  private fun parseRecentTracksPage(
    payload: String,
    currentPage: Int,
  ): CachedLastFmRecentTracksPage {
    try {
      mapper.createParser(payload).use { parser ->
        if (parser.nextToken() != JsonToken.START_OBJECT) invalidRecentPage()
        var result: CachedLastFmRecentTracksPage? = null
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
          val field = parser.currentName()
          parser.nextToken()
          when (field) {
            "error" -> {
              val code = parser.valueAsString?.toIntOrNull() ?: invalidRecentPage()
              if (code == AUTHENTICATION_REQUIRED_CODE)
                throw AuthenticationRequiredException("LASTFM")
              throw LastFmException(code, "Last.fm request failed (code $code)")
            }
            "recenttracks" -> {
              if (result != null) invalidRecentPage()
              result = parseRecentTracksObject(parser, currentPage)
            }
            else -> parser.skipChildren()
          }
        }
        if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null)
          invalidRecentPage()
        return result ?: invalidRecentPage()
      }
    } catch (_: JacksonException) {
      invalidRecentPage()
    }
  }

  private fun parseRecentTracksObject(
    parser: tools.jackson.core.JsonParser,
    currentPage: Int,
  ): CachedLastFmRecentTracksPage {
    if (parser.currentToken() != JsonToken.START_OBJECT) invalidRecentPage()
    var attributes: RecentTrackCounts? = null
    var tracks: List<Song>? = null
    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
      val field = parser.currentName()
      parser.nextToken()
      when (field) {
        "@attr" -> {
          if (attributes != null || parser.currentToken() != JsonToken.START_OBJECT)
            invalidRecentPage()
          attributes = parseRecentTracksAttributes(parser, currentPage)
        }
        "track" -> {
          if (tracks != null) invalidRecentPage()
          tracks = buildList { parseRecentTrackItems(parser, this) }
        }
        else -> parser.skipChildren()
      }
    }

    val (pages, total, perPage) = attributes ?: invalidRecentPage()
    val songs = tracks ?: if (pages == 0 || total == 0L) emptyList() else invalidRecentPage()
    val result = CachedLastFmRecentTracksPage(pages, songs, currentPage, total, perPage)
    if (!result.isComplete(currentPage)) invalidRecentPage()
    return result
  }

  private data class RecentTrackCounts(val pages: Int, val total: Long?, val perPage: Int?)

  private fun parseRecentTracksAttributes(
    parser: tools.jackson.core.JsonParser,
    currentPage: Int,
  ): RecentTrackCounts {
    var pages: Int? = null
    var total: Long? = null
    var perPage: Int? = null
    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
      val field = parser.currentName()
      parser.nextToken()
      when (field) {
        "page" -> if (parser.valueAsString?.toIntOrNull() != currentPage) invalidRecentPage()
        "totalPages" -> pages = parser.valueAsString?.toIntOrNull() ?: invalidRecentPage()
        "total" ->
          total = parser.valueAsString?.toLongOrNull()?.takeIf { it >= 0 } ?: invalidRecentPage()
        "perPage" ->
          perPage =
            parser.valueAsString?.toIntOrNull()?.takeIf { it in 1..RECENT_TRACKS_PAGE_SIZE }
              ?: invalidRecentPage()
        else -> parser.skipChildren()
      }
    }
    return RecentTrackCounts(pages ?: invalidRecentPage(), total, perPage)
  }

  private fun invalidRecentPage(): Nothing =
    throw LastFmException(502, "Last.fm returned an incomplete or unexpected recent tracks page.")

  private fun parseRecentTrackItems(
    parser: tools.jackson.core.JsonParser,
    songs: MutableList<Song>,
  ) {
    when (parser.currentToken()) {
      JsonToken.START_ARRAY -> {
        while (parser.nextToken() != JsonToken.END_ARRAY) {
          parseRecentTrackItem(parser)?.let(songs::add)
        }
      }
      JsonToken.START_OBJECT -> {
        parseRecentTrackItem(parser)?.let(songs::add)
      }
      else -> invalidRecentPage()
    }
  }

  private fun parseRecentTrackItem(parser: tools.jackson.core.JsonParser): Song? {
    if (parser.currentToken() != JsonToken.START_OBJECT) invalidRecentPage()

    var artist: String? = null
    var title: String? = null
    var playedAtEpochSecond: Long? = null
    var nowPlaying = false

    while (parser.nextToken() != JsonToken.END_OBJECT) {
      if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
        continue
      }

      val fieldName = parser.currentName()
      parser.nextToken()
      when (fieldName) {
        "artist" -> artist = parseRecentTrackArtist(parser)
        "name" -> title = parser.valueAsString
        "date" -> playedAtEpochSecond = parseRecentTrackPlayedAt(parser)
        "@attr" -> nowPlaying = parseRecentTrackNowPlaying(parser)
        else -> parser.skipChildren()
      }
    }

    // Last.fm prepends the currently-playing track to page 1 regardless of the requested
    // from/to window, and it carries no date. Dropping it keeps it out of the wrong year/window.
    if (nowPlaying) {
      return null
    }

    if (artist.isNullOrBlank() || title.isNullOrBlank()) invalidRecentPage()

    return Song(artist = artist, title = title, playedAtEpochSecond = playedAtEpochSecond)
  }

  private fun parseRecentTrackNowPlaying(parser: tools.jackson.core.JsonParser): Boolean {
    if (parser.currentToken() != JsonToken.START_OBJECT) {
      parser.skipChildren()
      return false
    }

    var nowPlaying = false
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
        continue
      }

      val fieldName = parser.currentName()
      parser.nextToken()
      when (fieldName) {
        "nowplaying" -> nowPlaying = parser.valueAsString.equals("true", ignoreCase = true)
        else -> parser.skipChildren()
      }
    }

    return nowPlaying
  }

  private fun parseRecentTrackArtist(parser: tools.jackson.core.JsonParser): String? {
    return when (parser.currentToken()) {
      JsonToken.START_OBJECT -> {
        var artist: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
          if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
            continue
          }

          val fieldName = parser.currentName()
          parser.nextToken()
          when (fieldName) {
            "#text",
            "name" -> artist = parser.valueAsString
            else -> parser.skipChildren()
          }
        }
        artist
      }
      JsonToken.VALUE_STRING -> parser.valueAsString
      else -> {
        parser.skipChildren()
        null
      }
    }
  }

  private fun parseRecentTrackPlayedAt(parser: tools.jackson.core.JsonParser): Long? {
    if (parser.currentToken() != JsonToken.START_OBJECT) {
      parser.skipChildren()
      return null
    }

    var playedAtEpochSecond: Long? = null
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
        continue
      }

      val fieldName = parser.currentName()
      parser.nextToken()
      when (fieldName) {
        "uts" -> playedAtEpochSecond = parser.valueAsString?.toLongOrNull()
        else -> parser.skipChildren()
      }
    }

    return playedAtEpochSecond
  }

  private fun parseSimilarTracks(payload: Map<String, Any?>, limit: Int): List<LastFmSimilarTrack> {
    val similarTracks = payload["similartracks"] as? Map<*, *> ?: return emptyList()
    val trackItems =
      when (val tracks = similarTracks["track"]) {
        is List<*> -> tracks
        is Map<*, *> -> listOf(tracks)
        else -> emptyList()
      }

    return trackItems
      .mapNotNull { track ->
        val map = track as? Map<*, *> ?: return@mapNotNull null
        val artist =
          when (val artistValue = map["artist"]) {
            is Map<*, *> -> artistValue["name"] as? String
            is String -> artistValue
            else -> null
          } ?: return@mapNotNull null
        val title = map["name"] as? String ?: return@mapNotNull null
        val match = parseMatchValue(map["match"])
        LastFmSimilarTrack(song = Song(artist = artist, title = title), match = match)
      }
      .filter { it.song.artist.isNotBlank() && it.song.title.isNotBlank() }
      .distinctBy { it.song.artist.trim().lowercase() to it.song.title.trim().lowercase() }
      .take(limit)
  }

  private fun parseSimilarArtists(
    payload: Map<String, Any?>,
    limit: Int,
  ): List<LastFmSimilarArtist> {
    val similarArtists = payload["similarartists"] as? Map<*, *> ?: return emptyList()
    val artistItems =
      when (val artists = similarArtists["artist"]) {
        is List<*> -> artists
        is Map<*, *> -> listOf(artists)
        else -> emptyList()
      }

    return artistItems
      .mapNotNull { artist ->
        val map = artist as? Map<*, *> ?: return@mapNotNull null
        val name = map["name"] as? String ?: return@mapNotNull null
        LastFmSimilarArtist(name = name, match = parseMatchValue(map["match"]))
      }
      .filter { it.name.isNotBlank() }
      .distinctBy { it.name.trim().lowercase() }
      .take(limit)
  }

  private fun parseMatchValue(value: Any?): Double {
    return when (value) {
      is Number -> value.toDouble()
      is String -> value.toDoubleOrNull()
      else -> null
    } ?: 0.0
  }

  private fun pagesToFetch(totalPages: Int, startPage: Int, limit: Int, pageSize: Int): List<Int> {
    val availableLastPage = totalPages.coerceAtLeast(startPage)
    val maxPagesForLimit =
      if (limit == Int.MAX_VALUE) {
        Int.MAX_VALUE
      } else {
        ((limit - 1) / pageSize) + 1
      }
    val lastPage =
      if (maxPagesForLimit == Int.MAX_VALUE) {
        availableLastPage
      } else {
        minOf(availableLastPage, startPage + maxPagesForLimit - 1)
      }
    if (lastPage <= startPage) {
      return emptyList()
    }
    return (startPage + 1..lastPage).toList()
  }

  private fun appendSongsWithinLimit(
    accumulatedSongs: MutableList<Song>,
    songs: List<Song>,
    limit: Int,
  ): Boolean {
    if (songs.isEmpty()) {
      return limit != Int.MAX_VALUE && accumulatedSongs.size >= limit
    }
    if (limit == Int.MAX_VALUE) {
      accumulatedSongs += songs
      return false
    }

    val remaining = (limit - accumulatedSongs.size).coerceAtLeast(0)
    if (remaining == 0) {
      return true
    }

    accumulatedSongs += songs.take(remaining)
    return accumulatedSongs.size >= limit
  }

  private fun saveRecentTracksPage(
    cacheKey: String,
    user: String,
    from: Long,
    to: Long,
    page: Int,
    sessionKey: String?,
    recentTracksPage: CachedLastFmRecentTracksPage,
    now: Instant,
  ) {
    if (cacheTtl.isZero) return
    val entry =
      StoredLastFmRecentTracksPage(
        cacheKey = cacheKey,
        login = user,
        from = from,
        to = to,
        page = page,
        sessionKey = sessionKey,
        payloadJson = mapper.writeValueAsString(recentTracksPage),
        updatedAt = now,
        expiresAt = now.plus(cacheTtl),
      )
    recentTracksCache.put(cacheKey, entry)
    if (!persistentRecentTracksCacheEnabled) {
      return
    }

    try {
      lastFmRecentTracksCacheStore.save(entry)
    } catch (ex: Exception) {
      logger.warn("Failed to persist Last.fm recent-tracks cache {}", cacheKey, ex)
    }
  }

  private fun findFreshRecentTracksPage(
    cacheKey: String,
    now: Instant,
  ): StoredLastFmRecentTracksPage? {
    if (cacheTtl.isZero) return null
    val memoryEntry = recentTracksCache.getIfPresent(cacheKey)
    if (memoryEntry != null) {
      return memoryEntry.takeIf { it.isFresh(now) }
        ?: run {
          recentTracksCache.invalidate(cacheKey)
          null
        }
    }

    if (!persistentRecentTracksCacheEnabled) {
      return null
    }

    val storedEntry =
      try {
        lastFmRecentTracksCacheStore.findByKey(cacheKey)
      } catch (ex: Exception) {
        logger.warn("Failed to load cached Last.fm recent-tracks page {}", cacheKey, ex)
        null
      } ?: return null
    if (!storedEntry.isFresh(now)) {
      return null
    }
    recentTracksCache.put(cacheKey, storedEntry)
    return storedEntry
  }

  private fun readCachedRecentTracksPage(
    cacheKey: String,
    entry: StoredLastFmRecentTracksPage,
  ): CachedLastFmRecentTracksPage? {
    return runCatching {
      mapper.readValue(entry.payloadJson, CachedLastFmRecentTracksPage::class.java)
    }
      .map { page ->
        // Only legacy records need the historical fallback for missing play times.
        val fallbackPlayedAtEpochSecond = entry.to.takeIf { page.page == null && it > 0 }
        if (fallbackPlayedAtEpochSecond == null) {
          page
        } else {
          page.copy(
            songs =
              page.songs.map { song ->
                if (song.playedAtEpochSecond != null) {
                  song
                } else {
                  song.copy(playedAtEpochSecond = fallbackPlayedAtEpochSecond)
                }
              },
          )
        }
      }
      .onFailure {
        logger.warn("Failed to deserialize cached Last.fm recent-tracks page {}", cacheKey, it)
        recentTracksCache.invalidate(cacheKey)
      }
      .getOrNull()
  }

  private fun cacheKey(user: String, from: Long, to: Long, page: Int, sessionKey: String?): String {
    return sha256("$user|$from|$to|$page|${sessionKey.orEmpty()}")
  }

  private fun sha256(value: String): String {
    val digest =
      MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
  }

  private fun shouldRetry(error: LastFmException, statusCode: Int, attempt: Int): Boolean {
    if (attempt >= LASTFM_FETCH_ATTEMPTS) {
      return false
    }
    return statusCode >= 500 || error.code == TRANSIENT_BACKEND_ERROR_CODE
  }

  private fun retryDelayMs(attempt: Int): Long = LASTFM_RETRY_DELAY_MS * attempt

  companion object {
    internal const val LASTFM_FETCH_ATTEMPTS = 3
    internal const val LASTFM_RETRY_DELAY_MS = 250L
    internal const val DEFAULT_RECENT_TRACKS_MAX_PARALLELISM = 4
    internal val DEFAULT_CACHE_TTL: Duration = Duration.ofDays(7)
    internal const val DEFAULT_PERSISTENT_RECENT_TRACKS_CACHE_ENABLED = false
    private const val AUTHENTICATION_REQUIRED_CODE = 17
    private const val TRANSIENT_BACKEND_ERROR_CODE = 8
    private const val RECENT_TRACKS_PAGE_SIZE = 200
    private const val GLOBAL_CHART_PAGE_SIZE = 50
    private const val GLOBAL_CHART_MAX_PAGES = 7
    internal const val LIBRARY_ARTISTS_MAX_PAGE_SIZE = 200
    internal const val LIBRARY_EXPORT_MAX_PAGES = 50
    private const val LIBRARY_EXPORT_WAIT_MS = 250L
  }
}

fun interface LastFmSleeper {
  fun sleep(millis: Long)
}

class LastFmLibraryBusyException(cause: Throwable? = null) :
  RuntimeException("Last.fm library export is busy; retry later", cause)

class LastFmException(val code: Int, override val message: String) : RuntimeException(message)

data class LastFmSimilarTrack(val song: Song, val match: Double)

data class LastFmSimilarArtist(val name: String, val match: Double)

data class LastFmLibraryArtist(
  val name: String,
  val playcount: Long,
  val mbid: String?,
  val url: String?,
)

data class LastFmLibraryPage(
  val artists: List<LastFmLibraryArtist>,
  val page: Int,
  val perPage: Int,
  val totalPages: Int,
  val total: Long,
)

data class LastFmLibraryExport(
  val user: String,
  val artists: List<LastFmLibraryArtist>,
  val totalArtists: Long,
  val totalScrobbles: Long,
)
