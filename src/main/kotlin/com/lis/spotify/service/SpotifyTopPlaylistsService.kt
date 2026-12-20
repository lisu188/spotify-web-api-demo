/*
 * MIT License
 *
 * Copyright (c) 2019 Andrzej Lis
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package com.lis.spotify.service

import com.lis.spotify.domain.Playlist
import com.lis.spotify.domain.Song
import com.lis.spotify.logging.asSafeClientIdForLogs
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

data class ForgottenObsessionsPlaylistResult(
  val playlistId: String?,
  val playlistTrackCount: Int,
  val spotifyMatchCount: Int,
  val candidateCount: Int,
)

@Service
class SpotifyTopPlaylistsService(
  var spotifyPlaylistService: SpotifyPlaylistService,
  var spotifyTopTrackService: SpotifyTopTrackService,
  var lastFmService: LastFmService,
  var spotifySearchService: SpotifySearchService,
  @Value("\${lastfm.jobs.max-parallelism:4}")
  configuredYearlyParallelism: Int = DEFAULT_YEARLY_PARALLELISM,
) {

  private val yearlyLimit = 250
  internal var yearlyParallelism = configuredYearlyParallelism.coerceAtLeast(1)
  internal var firstSupportedYear = FIRST_SUPPORTED_YEAR
  internal var currentYearProvider: () -> Int = { Calendar.getInstance().get(Calendar.YEAR) }

  private val playlistProvisioner = PlaylistProvisioner(spotifyPlaylistService)

  private val logger = LoggerFactory.getLogger(SpotifyTopPlaylistsService::class.java)

  fun updateTopPlaylists(clientId: String): List<String> {
    logger.debug("updateTopPlaylists {}", clientId.asSafeClientIdForLogs())
    logger.info("updateTopPlaylists: {}", clientId.asSafeClientIdForLogs())

    return runBlocking(Dispatchers.IO) {
      val shortTerm =
        spotifyTopTrackService
          .getTopTracksShortTerm(clientId)
          .map { it.id }
          .toCollection(arrayListOf())

      val midTerm =
        spotifyTopTrackService
          .getTopTracksMidTerm(clientId)
          .map { it.id }
          .toCollection(arrayListOf())

      val longTerm =
        spotifyTopTrackService
          .getTopTracksLongTerm(clientId)
          .map { it.id }
          .toCollection(arrayListOf())

      val ids = mutableListOf<String>()

      if (shortTerm.isNotEmpty()) {
        val shortTermId = spotifyPlaylistService.getOrCreatePlaylist("Short Term", clientId).id
        spotifyPlaylistService.modifyPlaylist(shortTermId, shortTerm, clientId)
        ids += shortTermId
      }

      if (midTerm.isNotEmpty()) {
        val midTermId = spotifyPlaylistService.getOrCreatePlaylist("Mid Term", clientId).id
        spotifyPlaylistService.modifyPlaylist(midTermId, midTerm, clientId)
        ids += midTermId
      }

      if (longTerm.isNotEmpty()) {
        val longTermId = spotifyPlaylistService.getOrCreatePlaylist("Long Term", clientId).id
        spotifyPlaylistService.modifyPlaylist(longTermId, longTerm, clientId)
        ids += longTermId
      }

      val mixedTrackIds: List<String> =
        (shortTerm.asIterable() + midTerm.asIterable() + longTerm.asIterable())
          .toCollection(arrayListOf())
          .distinct()

      if (mixedTrackIds.isNotEmpty()) {
        val mixedTermId = spotifyPlaylistService.getOrCreatePlaylist("Mixed Term", clientId).id
        spotifyPlaylistService.modifyPlaylist(mixedTermId, mixedTrackIds, clientId)
        ids += mixedTermId
      }

      val result = ids.toList()
      logger.debug("updateTopPlaylists {} -> {}", clientId.asSafeClientIdForLogs(), result)
      logger.info("Updated top playlists for {} -> {}", clientId.asSafeClientIdForLogs(), result)
      result
    }
  }

  fun updateYearlyPlaylists(
    clientId: String,
    lastFmLogin: String,
    lastFmSessionKey: String? = null,
    mostPlayed: Boolean = false,
    progress: (Int, String) -> Unit = { _, _ -> },
  ): List<Playlist> {
    val startedAt = System.nanoTime()
    var succeeded = false
    try {
      val updated =
        runBlocking(Dispatchers.IO) {
          updateYearlyPlaylistsSuspending(
            clientId,
            lastFmLogin,
            lastFmSessionKey,
            mostPlayed,
            progress,
          )
        }
      succeeded = true
      return updated
    } finally {
      logger.info(
        "Yearly playlist generation finished: success={} durationMs={}",
        succeeded,
        (System.nanoTime() - startedAt) / 1_000_000,
      )
    }
  }

  internal suspend fun updateYearlyPlaylistsSuspending(
    clientId: String,
    lastFmLogin: String,
    lastFmSessionKey: String? = null,
    mostPlayed: Boolean = false,
    progress: (Int, String) -> Unit = { _, _ -> },
  ): List<Playlist> = coroutineScope {
    val years = (firstSupportedYear..getYear()).toList().sortedDescending()
    val total = years.size + 1
    val updated = arrayOfNulls<Playlist>(total)
    val nextYear = AtomicInteger()
    val completedYears = AtomicInteger()
    val progressLock = Any()
    val existingPlaylists by
      lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConcurrentHashMap(
          spotifyPlaylistService.getCurrentUserPlaylists(clientId).associateBy { it.name },
        )
      }
    suspend fun refreshPlaylist(name: String, songs: List<Song>): Playlist? {
      val context = currentCoroutineContext()
      context.ensureActive()
      if (songs.isEmpty()) return null
      val trackIds = spotifySearchService.searchTrackIds(songs, clientId)
      context.ensureActive()
      if (trackIds.isEmpty()) return null
      val playlists = existingPlaylists
      context.ensureActive()
      val playlist =
        playlistProvisioner.getOrCreate(
          name,
          clientId,
          playlists,
          beforeCreate = { context.ensureActive() },
        )
      context.ensureActive()
      spotifyPlaylistService.modifyPlaylist(playlist.id, trackIds, clientId) {
        context.ensureActive()
      }
      context.ensureActive()
      spotifyPlaylistService.deduplicatePlaylist(playlist.id, clientId) { context.ensureActive() }
      context.ensureActive()
      return playlist
    }

    progress(0, "Starting yearly playlist refresh")

    List(minOf(yearlyParallelism.coerceAtLeast(1), years.size)) {
        async(Dispatchers.IO) {
          val context = currentCoroutineContext()
          while (true) {
            context.ensureActive()
            val index = nextYear.getAndIncrement()
            if (index >= years.size) break
            val year = years[index]
            val songs =
              if (mostPlayed) {
                lastFmService.yearlyTopTracks(lastFmLogin, year, lastFmSessionKey)
              } else {
                lastFmService
                  .yearlyChartlist(
                    clientId,
                    year,
                    lastFmLogin,
                    yearlyLimit,
                    sessionKey = lastFmSessionKey,
                  )
                  .take(yearlyLimit)
              }
            updated[index + 1] = refreshPlaylist("LAST.FM $year", songs)
            context.ensureActive()
            synchronized(progressLock) {
              val completed = completedYears.incrementAndGet()
              progress((completed * 100) / total, "Finished $year ($completed/${years.size})")
            }
          }
        }
      }
      .awaitAll()
    currentCoroutineContext().ensureActive()
    progress((years.size * 100) / total, "Matching all-time favorites")
    val favorites = lastFmService.globalChartlist(lastFmLogin, lastFmSessionKey)
    updated[0] = refreshPlaylist("LAST.FM", favorites)
    progress(100, "Yearly playlists refreshed")
    updated.filterNotNull()
  }

  fun updateForgottenObsessionsPlaylist(
    clientId: String,
    lastFmLogin: String,
    lastFmSessionKey: String? = null,
    progress: (Int, String) -> Unit = { _, _ -> },
  ): ForgottenObsessionsPlaylistResult {
    val normalizedLastFmLogin = lastFmLogin.trim()
    require(normalizedLastFmLogin.isNotBlank()) { "lastFmLogin must not be blank" }

    logger.debug(
      "updateForgottenObsessionsPlaylist {} {}",
      clientId.asSafeClientIdForLogs(),
      normalizedLastFmLogin,
    )
    logger.info("updateForgottenObsessionsPlaylist: {}", clientId.asSafeClientIdForLogs())

    val years = (firstSupportedYear..getYear()).toList().sortedDescending()
    val totalSteps = (years.size + 2).coerceAtLeast(1)
    val completedSteps = AtomicInteger(0)
    val progressLock = Any()
    val yearSemaphore = Semaphore(yearlyParallelism.coerceAtLeast(1))
    val forgottenObsessionStats =
      ConcurrentHashMap<Pair<String, String>, ForgottenObsessionAggregate>()
    val existingPlaylists by
      lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConcurrentHashMap(
          spotifyPlaylistService.getCurrentUserPlaylists(clientId).associateBy { it.name },
        )
      }
    progress(0, "Scanning Last.fm history")

    runBlocking(Dispatchers.IO) {
      years
        .map { year ->
          async(Dispatchers.IO) {
            yearSemaphore.withPermit {
              logger.info("Scanning forgotten obsessions candidates for year {}", year)
              val yearScrobbles =
                lastFmService.yearlyChartlist(
                  clientId,
                  year,
                  normalizedLastFmLogin,
                  FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
                  sessionKey = lastFmSessionKey,
                )
              accumulateForgottenObsessionStats(yearScrobbles, forgottenObsessionStats)
              val completedPercent: Int
              synchronized(progressLock) {
                val completed = completedSteps.incrementAndGet()
                completedPercent = (completed * 100) / totalSteps
                progress(completedPercent, "Scanned $year ($completed/${years.size})")
              }
              logger.info(
                "Forgotten obsessions scan for year {} completed: {}%",
                year,
                completedPercent,
              )
            }
          }
        }
        .awaitAll()
    }

    val candidates =
      selectForgottenObsessions(
        forgottenObsessionStats.values,
        limit = FORGOTTEN_OBSESSIONS_CANDIDATE_LIMIT,
      )
    if (candidates.isEmpty()) {
      progress(100, "No forgotten obsessions found yet")
      logger.info("No forgotten obsessions found for {}", clientId.asSafeClientIdForLogs())
      return ForgottenObsessionsPlaylistResult(
        playlistId = null,
        playlistTrackCount = 0,
        spotifyMatchCount = 0,
        candidateCount = 0,
      )
    }

    val matchingProgressStart = ((years.size + 1) * 100) / totalSteps
    val totalMatchingBatches =
      ((candidates.size + FORGOTTEN_OBSESSIONS_SEARCH_BATCH_SIZE - 1) /
          FORGOTTEN_OBSESSIONS_SEARCH_BATCH_SIZE)
        .coerceAtLeast(1)
    progress(matchingProgressStart, "Matching forgotten obsessions on Spotify")
    logger.info(
      "Matching {} forgotten obsessions candidates on Spotify across {} batches",
      candidates.size,
      totalMatchingBatches,
    )
    val trackIds = mutableListOf<String>()
    val matchedTrackIds = mutableSetOf<String>()
    var candidateOffset = 0
    var batchIndex = 0
    while (
      candidateOffset < candidates.size && trackIds.size < FORGOTTEN_OBSESSIONS_TARGET_TRACK_COUNT
    ) {
      val batch = candidates.drop(candidateOffset).take(FORGOTTEN_OBSESSIONS_SEARCH_BATCH_SIZE)
      val matchedBatch =
        runBlocking(Dispatchers.IO) { spotifySearchService.searchTrackIds(batch, clientId) }
      matchedTrackIds += matchedBatch
      val remainingCapacity = FORGOTTEN_OBSESSIONS_TARGET_TRACK_COUNT - trackIds.size
      trackIds += matchedBatch.filterNot { it in trackIds }.take(remainingCapacity)
      candidateOffset += batch.size
      batchIndex++
      val matchingProgress =
        if (
          candidateOffset >= candidates.size ||
            trackIds.size >= FORGOTTEN_OBSESSIONS_TARGET_TRACK_COUNT
        ) {
          99
        } else {
          val matchingRange = (99 - matchingProgressStart).coerceAtLeast(1)
          matchingProgressStart + ((batchIndex * matchingRange) / totalMatchingBatches)
        }
      progress(
        matchingProgress.coerceIn(matchingProgressStart, 99),
        "Matching forgotten obsessions on Spotify ($batchIndex/$totalMatchingBatches)",
      )
      logger.info(
        "Forgotten obsessions matching batch {}/{} complete: {} playlist tracks collected from {} Spotify matches",
        batchIndex,
        totalMatchingBatches,
        trackIds.size,
        matchedTrackIds.size,
      )
    }

    if (trackIds.isEmpty()) {
      progress(100, "No Spotify matches found for forgotten obsessions")
      logger.info(
        "Forgotten obsessions candidates found but no Spotify matches for {}",
        clientId.asSafeClientIdForLogs(),
      )
      return ForgottenObsessionsPlaylistResult(
        playlistId = null,
        playlistTrackCount = 0,
        spotifyMatchCount = 0,
        candidateCount = candidates.size,
      )
    }

    val playlistId =
      playlistProvisioner
        .getOrCreate(FORGOTTEN_OBSESSIONS_PLAYLIST_NAME, clientId, existingPlaylists)
        .id
    try {
      spotifyPlaylistService.modifyPlaylist(playlistId, trackIds, clientId)
    } catch (ex: Exception) {
      throw PlaylistUpdateException(listOf(playlistId), ex)
    }
    progress(100, "Forgotten obsessions playlist refreshed")
    logger.info(
      "Forgotten obsessions playlist {} refreshed with {} playlist tracks from {} Spotify matches",
      playlistId,
      trackIds.size,
      matchedTrackIds.size,
    )
    return ForgottenObsessionsPlaylistResult(
      playlistId = playlistId,
      playlistTrackCount = trackIds.size,
      spotifyMatchCount = matchedTrackIds.size,
      candidateCount = candidates.size,
    )
  }

  internal fun selectForgottenObsessions(
    scrobbles: List<Song>,
    nowEpochSecond: Long = System.currentTimeMillis() / 1000,
    minimumPlayCount: Int = FORGOTTEN_OBSESSIONS_MIN_PLAY_COUNT,
    minimumDormantDays: Long = FORGOTTEN_OBSESSIONS_MIN_DORMANT_DAYS,
    limit: Int = Int.MAX_VALUE,
  ): List<Song> {
    return selectForgottenObsessions(
      buildForgottenObsessionStats(scrobbles).values,
      nowEpochSecond,
      minimumPlayCount,
      minimumDormantDays,
      limit,
    )
  }

  private fun selectForgottenObsessions(
    stats: Collection<ForgottenObsessionAggregate>,
    nowEpochSecond: Long = System.currentTimeMillis() / 1000,
    minimumPlayCount: Int = FORGOTTEN_OBSESSIONS_MIN_PLAY_COUNT,
    minimumDormantDays: Long = FORGOTTEN_OBSESSIONS_MIN_DORMANT_DAYS,
    limit: Int = Int.MAX_VALUE,
  ): List<Song> {
    return stats
      .asSequence()
      .mapNotNull { stat ->
        val dormantDays = ((nowEpochSecond - stat.lastPlayedAtEpochSecond) / SECONDS_PER_DAY)
        if (stat.playCount < minimumPlayCount || dormantDays < minimumDormantDays) {
          return@mapNotNull null
        }

        ForgottenObsessionCandidate(
          song = stat.song,
          playCount = stat.playCount,
          lastPlayedAtEpochSecond = stat.lastPlayedAtEpochSecond,
          score = stat.playCount.toLong() * dormantDays.coerceAtLeast(1),
        )
      }
      .sortedWith(
        compareByDescending<ForgottenObsessionCandidate> { it.score }
          .thenByDescending { it.playCount }
          .thenBy { it.lastPlayedAtEpochSecond }
          .thenBy { it.song.artist.lowercase() }
          .thenBy { it.song.title.lowercase() },
      )
      .take(limit)
      .map { it.song }
      .toList()
  }

  private fun buildForgottenObsessionStats(
    scrobbles: List<Song>,
  ): ConcurrentHashMap<Pair<String, String>, ForgottenObsessionAggregate> {
    val stats = ConcurrentHashMap<Pair<String, String>, ForgottenObsessionAggregate>()
    accumulateForgottenObsessionStats(scrobbles, stats)
    return stats
  }

  private fun accumulateForgottenObsessionStats(
    scrobbles: List<Song>,
    stats: ConcurrentHashMap<Pair<String, String>, ForgottenObsessionAggregate>,
  ) {
    scrobbles.forEach { song ->
      val playedAtEpochSecond = song.playedAtEpochSecond ?: return@forEach
      val key = song.normalizedKey()
      stats.compute(key) { _, existing ->
        if (existing == null) {
          ForgottenObsessionAggregate(
            song = Song(song.artist, song.title),
            playCount = 1,
            lastPlayedAtEpochSecond = playedAtEpochSecond,
          )
        } else {
          existing.copy(
            playCount = existing.playCount + 1,
            lastPlayedAtEpochSecond = maxOf(existing.lastPlayedAtEpochSecond, playedAtEpochSecond),
          )
        }
      }
    }
  }

  private fun getYear() = currentYearProvider()

  companion object {
    internal const val DEFAULT_YEARLY_PARALLELISM = 4
    private const val FIRST_SUPPORTED_YEAR = 2005
    private const val FORGOTTEN_OBSESSIONS_PLAYLIST_NAME = "Forgotten Obsessions"
    private const val FORGOTTEN_OBSESSIONS_MIN_PLAY_COUNT = 5
    private const val FORGOTTEN_OBSESSIONS_MIN_DORMANT_DAYS = 180L
    private const val FORGOTTEN_OBSESSIONS_SEARCH_BATCH_SIZE = 100
    internal const val FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT = 1_000
    internal const val FORGOTTEN_OBSESSIONS_CANDIDATE_LIMIT = 500
    private const val FORGOTTEN_OBSESSIONS_TARGET_TRACK_COUNT = 50
  }

  private data class ForgottenObsessionCandidate(
    val song: Song,
    val playCount: Int,
    val lastPlayedAtEpochSecond: Long,
    val score: Long,
  )

  private data class ForgottenObsessionAggregate(
    val song: Song,
    val playCount: Int,
    val lastPlayedAtEpochSecond: Long,
  )
}

class PlaylistUpdateException(val playlistIds: List<String>, cause: Throwable) :
  RuntimeException(cause)
