/*
 * MIT License
 *
 * Copyright (c) 2019 Andrzej Lis
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package com.lis.spotify.service

import com.google.common.cache.Cache
import com.lis.spotify.MAX_SPOTIFY_SEARCHES
import com.lis.spotify.boundedCache
import com.lis.spotify.domain.SearchResult
import com.lis.spotify.domain.Song
import com.lis.spotify.domain.Track
import com.lis.spotify.persistence.SpotifySearchCacheStore
import com.lis.spotify.persistence.StoredSpotifySearchCacheEntry
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpStatusCodeException
import org.springframework.web.client.ResourceAccessException
import tools.jackson.module.kotlin.jacksonObjectMapper

@Service
class SpotifySearchService(
  val spotifyRestService: SpotifyRestService,
  private val spotifySearchCacheStore: SpotifySearchCacheStore,
  private val clock: Clock,
  @Value("\${spotify.search.max-parallelism:8}")
  configuredMaxParallelism: Int = DEFAULT_SEARCH_MAX_PARALLELISM,
  @Value("\${spotify.search.cache-ttl:PT168H}") configuredCacheTtl: Duration = DEFAULT_CACHE_TTL,
) {
  companion object {
    val SEARCH_URL = "https://api.spotify.com/v1/search?q={q}&type={type}&limit=10"
    internal const val DEFAULT_SEARCH_MAX_PARALLELISM = 8
    internal val DEFAULT_CACHE_TTL: Duration = Duration.ofDays(7)
    internal const val SPOTIFY_SEARCH_ATTEMPTS = 3
    internal const val SPOTIFY_SEARCH_RETRY_DELAY_MS = 250L
    private val WHITESPACE_REGEX = "\\s+".toRegex()
    private val DIACRITICS_REGEX = "\\p{M}+".toRegex()
    private val NON_ALPHANUMERIC_REGEX = "[^a-z0-9 ]+".toRegex()
    private val BRACKETED_SUFFIX_REGEX = "\\s*[\\[(].*?[\\])]\\s*".toRegex()
    private val VERSION_SUFFIX_REGEX =
      "\\s+-\\s+((\\d{2,4}\\s+)?)?(remaster(ed)?|live|mono|stereo|acoustic|demo|radio edit|edit|mix|version).*$"
        .toRegex()
  }

  internal val maxParallelism = configuredMaxParallelism.coerceAtLeast(1)
  private val requestPermits = Semaphore(maxParallelism)
  private val pendingSearches = ConcurrentHashMap<String, CompletableDeferred<SearchResult?>>()
  private val cacheHits = AtomicLong()
  private val combinedLookups = AtomicLong()
  private val lookupAttempts = AtomicLong()
  private val cacheTtl = configuredCacheTtl
  internal var sleeper: SpotifySearchSleeper = SpotifySearchSleeper { millis ->
    Thread.sleep(millis)
  }

  private val logger = LoggerFactory.getLogger(SpotifySearchService::class.java)
  private val mapper = jacksonObjectMapper()
  private val searchCache: Cache<String, StoredSpotifySearchCacheEntry> =
    boundedCache(MAX_SPOTIFY_SEARCHES, cacheTtl)

  fun doSearch(song: Song, clientId: String): SearchResult? =
    runBlocking(Dispatchers.IO) { search(song, clientId) }

  private suspend fun search(song: Song, clientId: String): SearchResult? {
    currentCoroutineContext().ensureActive()
    val query = buildQuery(song)
    val cacheKey = cacheKey(clientId, query)
    val now = clock.instant()
    if (!cacheTtl.isZero) {
      findMemoryCacheResult(cacheKey, now)?.let {
        cacheHits.incrementAndGet()
        return it
      }
    }

    val pending = CompletableDeferred<SearchResult?>()
    val existing = pendingSearches.putIfAbsent(cacheKey, pending)
    if (existing != null) {
      combinedLookups.incrementAndGet()
      try {
        return existing.await()
      } catch (ex: CancellationException) {
        // A cancelled owner must not cancel an independent caller of the same lookup.
        currentCoroutineContext().ensureActive()
        return search(song, clientId)
      }
    }

    try {
      // Recheck after becoming the owner: another owner may have just published its result.
      val cached = runInterruptible(Dispatchers.IO) { findFreshCacheEntry(cacheKey, now) }
      val cachedResult = cached?.let { readCachedResult(cacheKey, it) }
      if (cachedResult != null) {
        cacheHits.incrementAndGet()
        pending.complete(cachedResult)
        return cachedResult
      }
      val result = fetchSearchResult(query, clientId, cacheKey)
      if (result != null && !cacheTtl.isZero) {
        val entry = createCacheEntry(cacheKey, clientId, query, result, clock.instant())
        searchCache.put(cacheKey, entry)
        // Followers can proceed immediately, even if the optional persistent store is slow.
        pending.complete(result)
        runInterruptible(Dispatchers.IO) { persistCacheEntry(entry) }
      } else {
        pending.complete(result)
      }
      return result
    } catch (ex: Throwable) {
      // Remove before waking followers so cancellation recovery cannot rejoin a stale owner.
      pendingSearches.remove(cacheKey, pending)
      pending.completeExceptionally(ex)
      throw ex
    } finally {
      pendingSearches.remove(cacheKey, pending)
    }
  }

  fun doSearch(values: List<Song>, clientId: String, progress: () -> Unit = {}): List<String> =
    runBlocking(Dispatchers.IO) { matchTrackIds(values, clientId, progress, allowPartial = true) }

  /** A failed lookup must not remove songs from a playlist that is being refreshed. */
  internal suspend fun searchTrackIds(
    values: List<Song>,
    clientId: String,
    progress: () -> Unit = {},
  ): List<String> = matchTrackIds(values, clientId, progress, allowPartial = false)

  private suspend fun matchTrackIds(
    values: List<Song>,
    clientId: String,
    progress: () -> Unit,
    allowPartial: Boolean,
  ): List<String> {
    val startedAt = System.nanoTime()
    return try {
      coroutineScope {
        val nextIndex = AtomicInteger()
        val results = arrayOfNulls<String>(values.size)
        List(minOf(maxParallelism, values.size)) {
            async(Dispatchers.IO) {
              while (true) {
                currentCoroutineContext().ensureActive()
                val index = nextIndex.getAndIncrement()
                if (index >= values.size) break
                val song = values[index]
                val result = search(song, clientId)
                currentCoroutineContext().ensureActive()
                // An empty successful search is a real miss. Null means the retries ran out.
                check(allowPartial || result != null) {
                  "Spotify track lookup failed after retries"
                }
                results[index] = selectClosestTrackId(song, result)
                progress()
              }
            }
          }
          .awaitAll()
        results.filterNotNull().distinct()
      }
    } finally {
      val metrics = metrics()
      val requests = spotifyRestService.requestMetrics()
      logger.info(
        "Spotify search batch candidates={} durationMs={} instanceCacheHits={} instanceCombinedLookups={} instanceLookupAttempts={} upstreamRequests={} rateLimitWaits={} rateLimitWaitMs={}",
        values.size,
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt),
        metrics.cacheHits,
        metrics.combinedLookups,
        metrics.lookupAttempts,
        requests.requestCount,
        requests.cooldownWaitCount,
        requests.cooldownWaitMillis,
      )
    }
  }

  internal fun metrics(): SpotifySearchMetrics =
    SpotifySearchMetrics(cacheHits.get(), combinedLookups.get(), lookupAttempts.get())

  private fun findMemoryCacheResult(cacheKey: String, now: Instant): SearchResult? {
    val entry = searchCache.getIfPresent(cacheKey) ?: return null
    if (!entry.isFresh(now)) {
      searchCache.invalidate(cacheKey)
      return null
    }
    return readCachedResult(cacheKey, entry)
  }

  private fun findFreshCacheEntry(cacheKey: String, now: Instant): StoredSpotifySearchCacheEntry? {
    if (cacheTtl.isZero) return null
    val memoryEntry = searchCache.getIfPresent(cacheKey)
    if (memoryEntry != null) {
      return memoryEntry.takeIf { it.isFresh(now) }
        ?: run {
          searchCache.invalidate(cacheKey)
          null
        }
    }

    val storedEntry =
      try {
        spotifySearchCacheStore.findByKey(cacheKey)
      } catch (ex: CancellationException) {
        throw ex
      } catch (ex: InterruptedException) {
        throw ex
      } catch (ex: Exception) {
        // The persistent cache is best-effort; a store failure must not abort the search batch.
        logger.warn("Failed to read persistent Spotify search cache {}, ignoring", cacheKey, ex)
        null
      } ?: return null
    if (!storedEntry.isFresh(now)) {
      return null
    }
    searchCache.put(cacheKey, storedEntry)
    return storedEntry
  }

  private fun createCacheEntry(
    cacheKey: String,
    clientId: String,
    query: String,
    result: SearchResult,
    now: Instant,
  ): StoredSpotifySearchCacheEntry =
    StoredSpotifySearchCacheEntry(
      cacheKey = cacheKey,
      clientId = clientId,
      query = query,
      payloadJson = mapper.writeValueAsString(result),
      updatedAt = now,
      expiresAt = now.plus(cacheTtl),
    )

  private fun persistCacheEntry(entry: StoredSpotifySearchCacheEntry) {
    try {
      spotifySearchCacheStore.save(entry)
    } catch (ex: CancellationException) {
      throw ex
    } catch (ex: InterruptedException) {
      throw ex
    } catch (ex: Exception) {
      // Publishing to memory first lets followers continue while persistence is unavailable.
      logger.warn("Failed to persist Spotify search cache, keeping in-memory only", ex)
    }
  }

  private suspend fun fetchSearchResult(
    query: String,
    clientId: String,
    cacheKey: String,
  ): SearchResult? {
    var attempt = 1
    while (true) {
      currentCoroutineContext().ensureActive()
      try {
        lookupAttempts.incrementAndGet()
        return spotifyRestService.doGetSuspending<SearchResult>(
          SEARCH_URL,
          params = mapOf("q" to query, "type" to "track"),
          clientId = clientId,
          semaphore = requestPermits,
        )
      } catch (ex: HttpStatusCodeException) {
        val statusCode = ex.statusCode.value()
        if (statusCode >= 500 && attempt < SPOTIFY_SEARCH_ATTEMPTS) {
          val delayMs = retryDelayMs(attempt)
          logger.warn(
            "Spotify search transient error {} on attempt {}/{} for cache key {}, retrying in {}ms",
            statusCode,
            attempt,
            SPOTIFY_SEARCH_ATTEMPTS,
            cacheKey,
            delayMs,
          )
          runInterruptible(Dispatchers.IO) { sleeper.sleep(delayMs) }
          attempt++
          continue
        }
        if (statusCode >= 500) {
          logger.warn(
            "Spotify search failed with status {} after {}/{} attempts for cache key {}",
            statusCode,
            attempt,
            SPOTIFY_SEARCH_ATTEMPTS,
            cacheKey,
          )
          return null
        }
        throw ex
      } catch (ex: ResourceAccessException) {
        if (attempt < SPOTIFY_SEARCH_ATTEMPTS) {
          val delayMs = retryDelayMs(attempt)
          logger.warn(
            "Spotify search network error on attempt {}/{} for cache key {}, retrying in {}ms",
            attempt,
            SPOTIFY_SEARCH_ATTEMPTS,
            cacheKey,
            delayMs,
          )
          runInterruptible(Dispatchers.IO) { sleeper.sleep(delayMs) }
          attempt++
          continue
        }
        logger.warn(
          "Spotify search network error after {}/{} attempts for cache key {}",
          attempt,
          SPOTIFY_SEARCH_ATTEMPTS,
          cacheKey,
        )
        return null
      }
    }
  }

  private fun readCachedResult(
    cacheKey: String,
    entry: StoredSpotifySearchCacheEntry,
  ): SearchResult? {
    return runCatching { mapper.readValue(entry.payloadJson, SearchResult::class.java) }
      .onFailure {
        logger.warn("Failed to deserialize cached Spotify search result {}", cacheKey, it)
        searchCache.invalidate(cacheKey)
      }
      .getOrNull()
  }

  private fun buildQuery(song: Song): String {
    return "track:${song.title.normalizeForQuery()} artist:${song.artist.normalizeForQuery()}"
  }

  internal fun selectClosestTrackId(song: Song, result: SearchResult?): String? {
    val bestMatch =
      result
        ?.tracks
        ?.items
        ?.map { track -> track to matchScore(song, track) }
        ?.filter { (_, score) -> score > 0 }
        ?.maxByOrNull { it.second } ?: return null
    return bestMatch.first.id
  }

  private fun matchScore(song: Song, track: Track): Int {
    val normalizedSongTitle = song.title.normalizeForMatch()
    val normalizedTrackTitle = track.name.normalizeForMatch()
    val simplifiedSongTitle = song.title.normalizeTitleForMatch()
    val simplifiedTrackTitle = track.name.normalizeTitleForMatch()

    val titleScore =
      when {
        normalizedSongTitle == normalizedTrackTitle -> 1000
        simplifiedSongTitle.isNotBlank() && simplifiedSongTitle == simplifiedTrackTitle -> 900
        else -> (tokenSimilarity(normalizedSongTitle, normalizedTrackTitle) * 600).toInt()
      }

    val normalizedSongArtist = song.artist.normalizeForMatch()
    val artistScores =
      track.artists.map { artist ->
        val normalizedTrackArtist = artist.name.normalizeForMatch()
        when {
          normalizedSongArtist == normalizedTrackArtist -> 1000
          else -> (tokenSimilarity(normalizedSongArtist, normalizedTrackArtist) * 700).toInt()
        }
      }
    val artistScore = artistScores.maxOrNull() ?: 0

    if (titleScore < 250 || artistScore < 250) {
      return 0
    }

    return titleScore + artistScore
  }

  private fun cacheKey(clientId: String, query: String): String {
    return sha256("$clientId|$query")
  }

  private fun sha256(value: String): String {
    val digest =
      MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
  }

  private fun String.normalizeForQuery(): String {
    return trim().replace(WHITESPACE_REGEX, " ")
  }

  private fun String.normalizeForMatch(): String {
    val decomposed = Normalizer.normalize(trim().lowercase(), Normalizer.Form.NFD)
    return decomposed
      .replace(DIACRITICS_REGEX, "")
      .replace('&', ' ')
      .replace(NON_ALPHANUMERIC_REGEX, " ")
      .replace(WHITESPACE_REGEX, " ")
      .trim()
  }

  private fun String.normalizeTitleForMatch(): String {
    val simplified =
      trim().lowercase().replace(BRACKETED_SUFFIX_REGEX, " ").replace(VERSION_SUFFIX_REGEX, " ")
    return simplified.normalizeForMatch()
  }

  private fun tokenSimilarity(left: String, right: String): Double {
    if (left.isBlank() || right.isBlank()) {
      return 0.0
    }

    val leftTokens = left.split(' ').filter { it.isNotBlank() }.toSet()
    val rightTokens = right.split(' ').filter { it.isNotBlank() }.toSet()
    if (leftTokens.isEmpty() || rightTokens.isEmpty()) {
      return 0.0
    }

    val intersectionSize = leftTokens.intersect(rightTokens).size
    val unionSize = leftTokens.union(rightTokens).size.coerceAtLeast(1)
    return intersectionSize.toDouble() / unionSize.toDouble()
  }

  internal fun clearCache() {
    searchCache.invalidateAll()
  }

  private fun retryDelayMs(attempt: Int): Long = SPOTIFY_SEARCH_RETRY_DELAY_MS * attempt
}

internal data class SpotifySearchMetrics(
  val cacheHits: Long,
  val combinedLookups: Long,
  val lookupAttempts: Long,
)

fun interface SpotifySearchSleeper {
  fun sleep(millis: Long)
}
