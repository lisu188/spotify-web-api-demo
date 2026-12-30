package com.lis.spotify.service

import com.lis.spotify.domain.Playlist
import com.lis.spotify.domain.Song
import com.lis.spotify.persistence.InMemoryLastFmRecentTracksCacheStore
import com.lis.spotify.persistence.LastFmRecentTracksCacheStore
import com.lis.spotify.persistence.StoredLastFmRecentTracksPage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.net.URI
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.web.client.RestTemplate

class LastFmRecentHistoryTest {
  private val rest = mockk<RestTemplate>()
  private val cache = InMemoryLastFmRecentTracksCacheStore()

  private fun history(store: LastFmRecentTracksCacheStore = cache) =
    LastFmService(
        mockk(),
        store,
        Clock.systemUTC(),
        configuredPersistentRecentTracksCacheEnabled = true,
      )
      .also { it.rest = rest }

  private val firstPage =
    """{"recenttracks":{"@attr":{"page":"1","totalPages":"2","perPage":"200","total":"201"},
      "track":[${(1..200).joinToString(",") { """{"artist":"A","name":"Track $it"}""" }}]}}"""
  private val lastPage =
    """{"recenttracks":{"@attr":{"page":"2","totalPages":"2","perPage":"200","total":"201"},
      "track":[{"artist":"A","name":"Last track"}]}}"""

  @Test
  fun errorOnSecondPageCannotReplaceAnExistingYearWithPartialMatches() {
    every { rest.getForObject(any<URI>(), String::class.java) } returnsMany
      listOf(firstPage, """{"error":29,"message":"Rate limit exceeded"}""")
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf("toptracks" to mapOf("@attr" to mapOf("totalPages" to "0")))
    val playlists = mockk<SpotifyPlaylistService>(relaxed = true)
    val search = mockk<SpotifySearchService>()
    every { playlists.getCurrentUserPlaylists("cid") } returns
      mutableListOf(Playlist("existing", "LAST.FM 2024"))
    coEvery { search.searchTrackIds(any(), "cid", any()) } returns listOf("partial")
    val service =
      SpotifyTopPlaylistsService(playlists, mockk(), history(), search).apply {
        firstSupportedYear = 2024
        currentYearProvider = { 2024 }
      }

    val failure = runCatching { service.updateYearlyPlaylists("cid", "login") }.exceptionOrNull()

    verify(exactly = 0) {
      playlists.modifyPlaylist(any(), any(), any(), any())
      playlists.createPlaylist(any(), any(), any(), any())
      playlists.deduplicatePlaylist(any(), any(), any())
    }
    coVerify(exactly = 0) { search.searchTrackIds(any(), any(), any()) }
    assertEquals(29, assertInstanceOf(LastFmException::class.java, failure).code)
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "",
        "{}",
        """{"recenttracks":null}""",
        """{"recenttracks":""",
        """{"recenttracks":{"@attr":{"totalPages":"2"}}}""",
        """{"recenttracks":{"@attr":{"totalPages":"2"},"track":[{"artist":"A"}]}}""",
        """{"recenttracks":{"@attr":{"totalPages":"2","page":"2","total":"202","perPage":"200"},"track":[{"artist":"A","name":"One"},{"artist":"B","name":"Two"}]}}""",
        """{"recenttracks":{"track":[]}}""",
        """{"recenttracks":{"@attr":{"totalPages":"bad"},"track":[]}}""",
        """{"recenttracks":{"@attr":{"totalPages":"2","page":"1"},"track":[]}}""",
        """{"recenttracks":{"@attr":{"totalPages":"3","page":"2"},"track":[]}}""",
        """{"recenttracks":{"@attr":{"totalPages":"2","page":"2","total":"201","perPage":"200"},"track":[]}}""",
      ],
  )
  fun rejectedPageIsFetchedAgainInsteadOfCachingPartialHistory(badPage: String) {
    every { rest.getForObject(any<URI>(), String::class.java) } returnsMany
      listOf(firstPage, badPage, lastPage)
    val service = history()

    assertThrows(LastFmException::class.java) { service.yearlyChartlist("cid", 2024, "login", 250) }
    val recovered = service.yearlyChartlist("cid", 2024, "login", 250)
    assertEquals(201, recovered.size)
    assertEquals("Last track", recovered.last().title)
    assertEquals(recovered, history().yearlyChartlist("cid", 2024, "login", 250))
    verify(exactly = 3) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun validSmallerPagesPreserveOrderAndOmitNowPlayingFromTheCount() {
    every { rest.getForObject(any<URI>(), String::class.java) } returnsMany
      listOf(
        """{"recenttracks":{"track":[{"artist":"A","name":"Live","@attr":{"nowplaying":"true"}},
        {"artist":"A","name":"First"},{"artist":"B","name":"Second"}],
        "@attr":{"page":1,"totalPages":2,"perPage":2,"total":3}}}""",
        """{"recenttracks":{"@attr":{"page":2,"totalPages":2,"perPage":2,"total":3},
        "track":{"artist":"C","name":"Third"}}}""",
      )
    val songs = history().yearlyChartlist("cid", 2024, "login", limit = 3)
    assertEquals(listOf("First", "Second", "Third"), songs.map { it.title })
    verify(exactly = 2) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun aChangedTotalAfterACacheHitRestartsTheYearFromPageOne() {
    val older =
      """{"recenttracks":{"track":[{"artist":"A","name":"Earlier"}],
      "@attr":{"page":1,"totalPages":2,"perPage":1,"total":2}}}"""
    val newer =
      """{"recenttracks":{"track":[{"artist":"A","name":"Newest"}],
      "@attr":{"page":1,"totalPages":3,"perPage":1,"total":3}}}"""
    val second =
      """{"recenttracks":{"track":[{"artist":"A","name":"Earlier"}],
      "@attr":{"page":2,"totalPages":3,"perPage":1,"total":3}}}"""
    every { rest.getForObject(any<URI>(), String::class.java) } returnsMany
      listOf(older, second, newer, second)

    assertEquals(
      "Earlier",
      history().yearlyChartlist("cid", 2024, "login", limit = 1).single().title,
    )
    repeat(2) {
      val refreshed = history().yearlyChartlist("cid", 2024, "login", limit = 2)
      assertEquals(listOf("Newest", "Earlier"), refreshed.map { it.title })
    }
    verify(exactly = 4) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        """{"totalPages":2,"page":1,"totalTracks":201,"pageSize":200,"songs":[{"artist":"A","title":"Partial"}]}""",
        """{"totalPages":1,"page":1,"totalTracks":1,"pageSize":200,"songs":[{"artist":"A","title":""}]}""",
        """{"totalPages":1,"songs":[]}""",
        """{"totalPages":1,"page":2,"songs":[{"artist":"A","title":"Wrong page"}]}""",
      ],
  )
  fun incompleteStoredPageIsRefetchedBeforeMatching(payload: String) {
    val saved = slot<StoredLastFmRecentTracksPage>()
    val store = mockk<LastFmRecentTracksCacheStore>()
    every { store.findByKey(any()) } returns null
    every { store.save(capture(saved)) } answers { firstArg() }
    every { rest.getForObject(any<URI>(), String::class.java) } returns firstPage
    history(store).yearlyChartlist("cid", 2024, "login", limit = 1)
    cache.save(saved.captured.copy(payloadJson = payload))
    val result = history().yearlyChartlist("cid", 2024, "login", limit = 1)
    assertEquals("Track 1", result.single().title)
    verify(exactly = 2) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun privateHistoryErrorStillRequestsLastFmReconnection() {
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      """{"error":17,"message":"Access denied"}"""
    assertThrows(AuthenticationRequiredException::class.java) {
      history().yearlyChartlist("cid", 2024, "login")
    }
  }

  @Test
  fun confirmedEmptyYearIsCacheable() {
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      """{"recenttracks":{"@attr":{"page":"1","totalPages":"0","total":"0"}}}"""
    repeat(2) { assertEquals(emptyList<Song>(), history().yearlyChartlist("cid", 2024, "login")) }
    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun cachingDoesNotTurnUndatedSongsIntoNewYearsEvePlays() {
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      """{"recenttracks":{"@attr":{"totalPages":"1"},"track":[
        {"artist":"A","name":"Undated"},
        {"artist":"B","name":"Dated","date":{"uts":"1712345678"}}]}}"""
    val service = history()
    val songs = listOf(Song("A", "Undated"), Song("B", "Dated", playedAtEpochSecond = 1712345678L))

    assertEquals(songs, service.yearlyChartlist("cid", 2024, "login"))
    assertEquals(songs, service.yearlyChartlist("cid", 2024, "login"))
    assertEquals(songs, history().yearlyChartlist("cid", 2024, "login"))
    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
  }
}
