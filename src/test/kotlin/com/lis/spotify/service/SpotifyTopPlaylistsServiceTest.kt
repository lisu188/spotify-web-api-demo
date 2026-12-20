package com.lis.spotify.service

import com.lis.spotify.domain.Album
import com.lis.spotify.domain.Playlist
import com.lis.spotify.domain.Song
import com.lis.spotify.domain.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpotifyTopPlaylistsServiceTest {
  @Test
  fun serviceInstantiates() {
    val service =
      SpotifyTopPlaylistsService(
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
      )
    assertNotNull(service)
  }

  @Test
  fun updateTopPlaylistsReturnsIds() {
    val playlistService = mockk<SpotifyPlaylistService>()
    val trackService = mockk<SpotifyTopTrackService>()
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()

    every { trackService.getTopTracksShortTerm(any()) } returns
      listOf(Track("1", "t", emptyList(), Album("a", "n", emptyList())))
    every { trackService.getTopTracksMidTerm(any()) } returns
      listOf(Track("2", "t", emptyList(), Album("a", "n", emptyList())))
    every { trackService.getTopTracksLongTerm(any()) } returns
      listOf(Track("3", "t", emptyList(), Album("a", "n", emptyList())))
    every { playlistService.getOrCreatePlaylist(any(), any()) } returns Playlist("id", "n")
    every { playlistService.modifyPlaylist(any(), any(), any()) } returns emptyMap()

    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)
    val ids = service.updateTopPlaylists("cid")
    assertEquals(4, ids.size)
    verify(exactly = 4) { playlistService.modifyPlaylist(any(), any(), any()) }
  }

  @Test
  fun noTracksSkipsPlaylistCreation() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>()
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()

    every { trackService.getTopTracksShortTerm(any()) } returns emptyList()
    every { trackService.getTopTracksMidTerm(any()) } returns emptyList()
    every { trackService.getTopTracksLongTerm(any()) } returns emptyList()

    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)
    val ids = service.updateTopPlaylists("cid")
    assertEquals(emptyList<String>(), ids)
    verify(exactly = 0) { playlistService.getOrCreatePlaylist(any(), any()) }
    verify(exactly = 0) { playlistService.modifyPlaylist(any(), any(), any()) }
  }

  @Test
  fun yearlyBuildReturnsAllTimeAndMatchedYearsInOrderAndReusesPlaylists() {
    val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
    val lastFm = mockk<LastFmService>()
    val search = mockk<SpotifySearchService>()
    val allTime = listOf(Song("A", "Favorite"))
    val yearly = listOf(Song("B", "Recent"))
    val existing = mutableListOf(Playlist("all", "LAST.FM"), Playlist("recent", "LAST.FM 2024"))
    every { playlists.getCurrentUserPlaylists("cid") } returns existing
    every { lastFm.yearlyChartlist("cid", any(), "login", 250, sessionKey = "session") } answers
      {
        if (secondArg<Int>() == 2024) yearly else emptyList()
      }
    coEvery { lastFm.globalChartlist("login", "session") } returns allTime
    coEvery { search.searchTrackIds(yearly, "cid", any()) } returns listOf("new")
    coEvery { search.searchTrackIds(allTime, "cid", any()) } returns listOf("favorite")
    val service =
      SpotifyTopPlaylistsService(playlists, mockk(), lastFm, search).apply {
        firstSupportedYear = 2023
        currentYearProvider = { 2025 }
      }
    val updates = mutableListOf<Int>()
    val result =
      service.updateYearlyPlaylists("cid", "login", "session") { percent, _ -> updates += percent }
    assertEquals(listOf("all", "recent"), result.map { it.id })
    assertEquals(listOf("LAST.FM", "LAST.FM 2024"), result.map { it.name })
    assertEquals(100, updates.last())
    assertTrue(updates.dropLast(1).all { it < 100 })
    verify(exactly = 1) {
      playlists.getCurrentUserPlaylists("cid")
      playlists.modifyPlaylist("all", listOf("favorite"), "cid", any())
      playlists.modifyPlaylist("recent", listOf("new"), "cid", any())
      playlists.deduplicatePlaylist("all", "cid", any())
    }
    verify(exactly = 0) { playlists.createPlaylist(any(), any(), any(), any()) }
  }

  @Test
  fun mostPlayedModeUsesTheYearChartAndSkipsUnmatchedPeriods() {
    val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
    val lastFm = mockk<LastFmService>()
    val search = mockk<SpotifySearchService>()
    val songs = listOf(Song("A", "Most played"), Song("B", "Runner up"))
    every { lastFm.yearlyTopTracks("login", 2024, "session") } returns songs
    coEvery { lastFm.globalChartlist("login", "session") } returns emptyList()
    coEvery { search.searchTrackIds(songs, "cid", any()) } returns listOf("favorite", "next")
    every { playlists.getCurrentUserPlaylists("cid") } returns mutableListOf()
    every { playlists.createPlaylist("LAST.FM 2024", "cid", true, any()) } returns
      Playlist("year", "LAST.FM 2024")
    val service =
      SpotifyTopPlaylistsService(playlists, mockk(), lastFm, search).apply {
        firstSupportedYear = 2024
        currentYearProvider = { 2024 }
      }
    val created = service.updateYearlyPlaylists("cid", "login", "session", mostPlayed = true)
    assertEquals("year", created.single().id)
    verify(exactly = 1) {
      playlists.modifyPlaylist("year", listOf("favorite", "next"), "cid", any())
    }
    verify(exactly = 0) { lastFm.yearlyChartlist(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun emptySpotifyMatchesLeaveAllTimePlaylistUntouched() {
    val playlists = mockk<SpotifyPlaylistService>()
    val lastFm = mockk<LastFmService>()
    val search = mockk<SpotifySearchService>()
    every { lastFm.yearlyChartlist("cid", 2024, "login", 250) } returns emptyList()
    coEvery { lastFm.globalChartlist("login", null) } returns listOf(Song("Artist", "Missing"))
    coEvery { search.searchTrackIds(any(), "cid", any()) } returns emptyList()
    val service =
      SpotifyTopPlaylistsService(playlists, mockk(), lastFm, search).apply {
        firstSupportedYear = 2024
        currentYearProvider = { 2024 }
      }
    assertTrue(service.updateYearlyPlaylists("cid", "login").isEmpty())
    verify(exactly = 0) {
      playlists.getCurrentUserPlaylists(any())
      playlists.modifyPlaylist(any(), any(), any(), any())
      playlists.createPlaylist(any(), any(), any(), any())
    }
  }

  @Test
  fun updateYearlyPlaylistsReportsProgress() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>(relaxed = true)
    val progressUpdates = Collections.synchronizedList(mutableListOf<Int>())

    coEvery { lastFmService.globalChartlist("login", null) } returns emptyList()
    every { lastFmService.yearlyChartlist(any(), any(), any(), any()) } returns emptyList()

    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)

    service.updateYearlyPlaylists("cid", "login") { progressPercent, _ ->
      progressUpdates += progressPercent
    }

    assertTrue(progressUpdates.isNotEmpty())
    assertEquals(0, progressUpdates.first())
    assertEquals(100, progressUpdates.last())
  }

  @Test
  fun updateYearlyPlaylistsMatchesOnlyFirst250ScrobblesAndPreservesMatchOrder() {
    val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
    val lastFm = mockk<LastFmService>()
    val search = mockk<SpotifySearchService>()
    val songs = (1..300).map { Song("Artist $it", "Title $it") }
    coEvery { lastFm.globalChartlist("login", null) } returns emptyList()
    every { lastFm.yearlyChartlist("cid", 2024, "login", 250) } returns songs
    coEvery { search.searchTrackIds(songs.take(250), "cid", any()) } returns
      listOf("track-2", "track-1")
    every { playlists.getCurrentUserPlaylists("cid") } returns
      mutableListOf(Playlist("playlist-2024", "LAST.FM 2024"))
    val service =
      SpotifyTopPlaylistsService(playlists, mockk(relaxed = true), lastFm, search).apply {
        firstSupportedYear = 2024
        currentYearProvider = { 2024 }
      }

    service.updateYearlyPlaylists("cid", "login")

    coVerify(exactly = 1) { search.searchTrackIds(songs.take(250), "cid", any()) }
    verify(exactly = 1) {
      playlists.modifyPlaylist("playlist-2024", listOf("track-2", "track-1"), "cid", any())
      playlists.deduplicatePlaylist("playlist-2024", "cid", any())
    }
    verify(exactly = 0) { playlists.createPlaylist(any(), any(), any(), any()) }
  }

  @Test
  fun cancellationDuringLastFmReadStopsMatchingAndPlaylistWrites() =
    kotlinx.coroutines.runBlocking {
      val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
      val lastFm = mockk<LastFmService>()
      val search = mockk<SpotifySearchService>(relaxed = true)
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val progress = Collections.synchronizedList(mutableListOf<Int>())
      every { lastFm.yearlyChartlist("cid", 2024, "login", 250) } answers
        {
          entered.countDown()
          check(release.await(5, TimeUnit.SECONDS))
          listOf(Song("Artist", "Title"))
        }
      val service =
        SpotifyTopPlaylistsService(playlists, mockk(relaxed = true), lastFm, search).apply {
          firstSupportedYear = 2024
          currentYearProvider = { 2024 }
        }
      val job =
        launch(kotlinx.coroutines.Dispatchers.IO) {
          service.updateYearlyPlaylistsSuspending("cid", "login") { percent, _ ->
            progress += percent
          }
        }
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
      } finally {
        release.countDown()
      }
      job.join()

      coVerify(exactly = 0) { search.searchTrackIds(any(), any(), any()) }
      verify(exactly = 0) {
        playlists.getCurrentUserPlaylists(any())
        playlists.createPlaylist(any(), any(), any(), any())
        playlists.modifyPlaylist(any(), any(), any(), any())
      }
      assertEquals(listOf(0), progress)
    }

  @Test
  fun cancellationDuringPlaylistDiscoveryStopsCreationAndWrites() =
    kotlinx.coroutines.runBlocking {
      val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
      val lastFm = mockk<LastFmService>()
      val search = mockk<SpotifySearchService>()
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      every { lastFm.yearlyChartlist("cid", 2024, "login", 250) } returns listOf(Song("A", "T"))
      coEvery { search.searchTrackIds(any(), "cid", any()) } returns listOf("track")
      val discoveryCalls = AtomicInteger()
      every { playlists.getCurrentUserPlaylists("cid") } answers
        {
          if (discoveryCalls.incrementAndGet() == 2) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
          }
          mutableListOf()
        }
      val service =
        SpotifyTopPlaylistsService(playlists, mockk(relaxed = true), lastFm, search).apply {
          firstSupportedYear = 2024
          currentYearProvider = { 2024 }
        }
      val job =
        launch(kotlinx.coroutines.Dispatchers.IO) {
          service.updateYearlyPlaylistsSuspending("cid", "login")
        }
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
      } finally {
        release.countDown()
      }
      job.join()

      verify(exactly = 0) {
        playlists.createPlaylist(any(), any(), any(), any())
        playlists.modifyPlaylist(any(), any(), any(), any())
        playlists.deduplicatePlaylist(any(), any(), any())
      }
    }

  @Test
  fun updateYearlyPlaylistsRunsYearsInParallelWithoutStartingEveryYearAtOnce() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>(relaxed = true)
    val progressUpdates = Collections.synchronizedList(mutableListOf<Int>())
    val activeYears = AtomicInteger()
    val maxActiveYears = AtomicInteger()
    val startedYears = CountDownLatch(2)
    val releaseYears = CountDownLatch(1)

    coEvery { lastFmService.globalChartlist("login", null) } returns emptyList()
    every { lastFmService.yearlyChartlist(any(), any(), any(), any()) } answers
      {
        val active = activeYears.incrementAndGet()
        maxActiveYears.accumulateAndGet(active, ::maxOf)
        startedYears.countDown()
        startedYears.await(2, TimeUnit.SECONDS)
        releaseYears.await(2, TimeUnit.SECONDS)
        activeYears.decrementAndGet()
        emptyList()
      }

    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)
    service.firstSupportedYear = 2005
    service.currentYearProvider = { 2008 }
    service.yearlyParallelism = 2

    val executor = Executors.newSingleThreadExecutor()
    try {
      val future =
        executor.submit<Unit> {
          service.updateYearlyPlaylists("cid", "login") { progressPercent, _ ->
            progressUpdates += progressPercent
          }
        }

      assertTrue(startedYears.await(2, TimeUnit.SECONDS))
      releaseYears.countDown()
      future.get(5, TimeUnit.SECONDS)
    } finally {
      releaseYears.countDown()
      executor.shutdownNow()
    }

    assertTrue(progressUpdates.isNotEmpty())
    assertEquals(0, progressUpdates.first())
    assertEquals(100, progressUpdates.last())
    assertTrue(
      progressUpdates.zipWithNext().all { (before, after) -> before <= after },
      "Expected progress updates to remain monotonic",
    )
    assertEquals(service.yearlyParallelism, maxActiveYears.get())
    verify(exactly = 4) { lastFmService.yearlyChartlist("cid", any(), "login", any()) }
    verify(exactly = 0) { playlistService.getCurrentUserPlaylists(any()) }
  }

  @Test
  fun selectForgottenObsessionsFiltersRecentSongsAndRanksDormantFavorites() {
    val service =
      SpotifyTopPlaylistsService(
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
      )

    val selected =
      service.selectForgottenObsessions(
        scrobbles =
          listOf(
            Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_680_000_000),
            Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_681_000_000),
            Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_682_000_000),
            Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_683_000_000),
            Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_684_000_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_000_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_100_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_200_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_300_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_400_000),
            Song("Artist B", "Dormant Anthem", playedAtEpochSecond = 1_500_500_000),
            Song("Artist C", "Still In Rotation", playedAtEpochSecond = 1_720_000_000),
            Song("Artist C", "Still In Rotation", playedAtEpochSecond = 1_720_010_000),
            Song("Artist C", "Still In Rotation", playedAtEpochSecond = 1_720_020_000),
            Song("Artist C", "Still In Rotation", playedAtEpochSecond = 1_720_030_000),
            Song("Artist C", "Still In Rotation", playedAtEpochSecond = 1_720_040_000),
          ),
        nowEpochSecond = 1_730_000_000,
      )

    assertEquals(
      listOf(Song("Artist B", "Dormant Anthem"), Song("Artist A", "Old Favorite")),
      selected,
    )
  }

  @Test
  fun updateForgottenObsessionsPlaylistCreatesPlaylistFromDormantFavorites() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()
    val playlist = Playlist("forgotten-id", "Forgotten Obsessions")
    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)

    service.firstSupportedYear = 2024
    service.currentYearProvider = { 2025 }
    every {
      lastFmService.yearlyChartlist(
        "cid",
        any(),
        "login",
        SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
      )
    } answers
      {
        when (secondArg<Int>()) {
          2025 ->
            listOf(
              Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_680_000_000),
              Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_681_000_000),
              Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_682_000_000),
            )
          else ->
            listOf(
              Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_600_000_000),
              Song("Artist A", "Old Favorite", playedAtEpochSecond = 1_601_000_000),
            )
        }
      }
    coEvery {
      searchService.searchTrackIds(listOf(Song("Artist A", "Old Favorite")), "cid")
    } returns listOf("track-1")
    every { playlistService.getCurrentUserPlaylists("cid") } returns mutableListOf()
    every { playlistService.createPlaylist("Forgotten Obsessions", "cid") } returns playlist
    every { playlistService.modifyPlaylist("forgotten-id", listOf("track-1"), "cid") } returns
      emptyMap()

    val result = service.updateForgottenObsessionsPlaylist("cid", "login")

    assertEquals("forgotten-id", result.playlistId)
    assertEquals(1, result.playlistTrackCount)
    assertEquals(1, result.spotifyMatchCount)
    assertEquals(1, result.candidateCount)
  }

  @Test
  fun updateForgottenObsessionsPlaylistStopsSearchingAfterPlaylistIsFull() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()
    val playlist = Playlist("forgotten-id", "Forgotten Obsessions")
    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)
    val progressMessages = mutableListOf<String>()

    service.firstSupportedYear = 2024
    service.currentYearProvider = { 2024 }

    every {
      lastFmService.yearlyChartlist(
        "cid",
        2024,
        "login",
        SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
      )
    } returns
      (1..110).flatMap { index ->
        (1..5).map { play ->
          Song(
            artist = "Artist $index",
            title = "Song $index",
            playedAtEpochSecond = 1_500_000_000L + play,
          )
        }
      }
    coEvery { searchService.searchTrackIds(any(), "cid") } returns (1..50).map { "track-$it" }
    every { playlistService.getCurrentUserPlaylists("cid") } returns mutableListOf()
    every { playlistService.createPlaylist("Forgotten Obsessions", "cid") } returns playlist
    every {
      playlistService.modifyPlaylist("forgotten-id", (1..50).map { "track-$it" }, "cid")
    } returns emptyMap()

    val result =
      service.updateForgottenObsessionsPlaylist("cid", "login") { _, message ->
        progressMessages += message
      }

    assertEquals("forgotten-id", result.playlistId)
    assertEquals(50, result.playlistTrackCount)
    assertEquals(50, result.spotifyMatchCount)
    assertEquals(110, result.candidateCount)
    assertTrue(progressMessages.contains("Matching forgotten obsessions on Spotify (1/2)"))
    coVerify(exactly = 1) { searchService.searchTrackIds(match { it.size == 100 }, "cid") }
  }

  @Test
  fun updateForgottenObsessionsPlaylistCapsHistoryAndSpotifyCandidateWork() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()
    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)

    service.firstSupportedYear = 2024
    service.currentYearProvider = { 2024 }

    every {
      lastFmService.yearlyChartlist(
        "cid",
        2024,
        "login",
        SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
      )
    } returns
      (1..600).flatMap { index ->
        (1..5).map { play ->
          Song(
            artist = "Artist $index",
            title = "Song $index",
            playedAtEpochSecond = 1_500_000_000L + play,
          )
        }
      }
    coEvery { searchService.searchTrackIds(any(), "cid") } returns emptyList()

    val result = service.updateForgottenObsessionsPlaylist("cid", "login")

    assertEquals(null, result.playlistId)
    assertEquals(0, result.playlistTrackCount)
    assertEquals(0, result.spotifyMatchCount)
    assertEquals(
      SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_CANDIDATE_LIMIT,
      result.candidateCount,
    )
    verify(exactly = 1) {
      lastFmService.yearlyChartlist(
        "cid",
        2024,
        "login",
        SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
      )
    }
    coVerify(exactly = 5) { searchService.searchTrackIds(match { it.size == 100 }, "cid") }
    verify(exactly = 0) { playlistService.getCurrentUserPlaylists(any()) }
    verify(exactly = 0) { playlistService.modifyPlaylist(any(), any(), any()) }
  }

  @Test
  fun updateForgottenObsessionsPlaylistCountsUniqueSpotifyMatchesAcrossBatches() {
    val playlistService = mockk<SpotifyPlaylistService>(relaxed = true)
    val trackService = mockk<SpotifyTopTrackService>(relaxed = true)
    val lastFmService = mockk<LastFmService>()
    val searchService = mockk<SpotifySearchService>()
    val playlist = Playlist("forgotten-id", "Forgotten Obsessions")
    val service =
      SpotifyTopPlaylistsService(playlistService, trackService, lastFmService, searchService)

    service.firstSupportedYear = 2024
    service.currentYearProvider = { 2024 }

    every {
      lastFmService.yearlyChartlist(
        "cid",
        2024,
        "login",
        SpotifyTopPlaylistsService.FORGOTTEN_OBSESSIONS_YEARLY_SCROBBLE_LIMIT,
      )
    } returns
      (1..150).flatMap { index ->
        (1..5).map { play ->
          Song(
            artist = "Artist $index",
            title = "Song $index",
            playedAtEpochSecond = 1_500_000_000L + play,
          )
        }
      }
    // Two search batches that overlap on track-21..30, so 30 + 30 raw matches are only 50 unique.
    coEvery { searchService.searchTrackIds(any(), "cid") } returnsMany
      listOf((1..30).map { "track-$it" }, (21..50).map { "track-$it" })
    every { playlistService.getCurrentUserPlaylists("cid") } returns mutableListOf()
    every { playlistService.createPlaylist("Forgotten Obsessions", "cid") } returns playlist
    every { playlistService.modifyPlaylist(any(), any(), "cid") } returns emptyMap()

    val result = service.updateForgottenObsessionsPlaylist("cid", "login")

    assertEquals("forgotten-id", result.playlistId)
    assertEquals(50, result.playlistTrackCount)
    assertEquals(50, result.spotifyMatchCount)
  }

  private fun fixedClock(instant: String = "2026-04-08T10:00:00Z"): Clock {
    return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)
  }
}
