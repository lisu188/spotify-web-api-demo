package com.lis.spotify.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.lis.spotify.config.ExceptionLoggingAdvice
import com.lis.spotify.controller.LastFmController
import com.lis.spotify.domain.Song
import com.lis.spotify.persistence.InMemoryLastFmRecentTracksCacheStore
import com.lis.spotify.persistence.LastFmRecentTracksCacheStore
import com.lis.spotify.persistence.StoredLastFmRecentTracksPage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import tools.jackson.module.kotlin.jacksonObjectMapper

class LastFmServiceTest {
  @Test
  fun yearlyChartlistParsesSongs() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T"))

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T")), songs)
  }

  @Test
  fun profileAndChartLogsOmitAccountDetailsEvenWhenRequestsFail() {
    val logger = LoggerFactory.getLogger(LastFmService::class.java) as Logger
    val originalLevel = logger.level
    val events = ListAppender<ILoggingEvent>().apply { start() }
    val rest = mockk<RestTemplate>()
    val service =
      service().also {
        it.rest = rest
        it.sleeper = LastFmSleeper {}
      }
    val client = "session_test_only"
    val login = "profile_test_only"
    val detail = "upstream_test_only"
    val response =
      HttpClientErrorException.create(
        HttpStatus.BAD_REQUEST,
        "Bad request",
        HttpHeaders(),
        """{"error":10,"message":"$detail $login"}""".toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), Map::class.java) } throws response
    every { rest.getForObject(any<URI>(), String::class.java) } throws
      ResourceAccessException("$detail $login") andThen
      recentTracksPayload(1, Song("A", "B"))

    logger.addAppender(events)
    logger.level = Level.DEBUG
    try {
      val error = assertThrows(LastFmException::class.java) { service.userExists(login) }
      assertEquals(10, error.code)
      assertTrue(!error.message.contains(detail) && !error.message.contains(login))
      assertEquals(listOf(Song("A", "B")), service.yearlyChartlist(client, 2024, login))
      assertTrue(events.list.any { it.level == Level.WARN })
      assertTrue(events.list.any { it.level == Level.DEBUG })
      for (event in events.list) {
        assertTrue(listOf(client, login, detail).none { it in event.formattedMessage })
        assertEquals(null, event.throwableProxy)
      }
    } finally {
      logger.detachAppender(events)
      logger.level = originalLevel
      events.stop()
    }
  }

  @Test
  fun yearlyChartlistParsesPlayedAtEpochSecond() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T", playedAtEpochSecond = 1_700_000_000))

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T", playedAtEpochSecond = 1_700_000_000)), songs)
  }

  @Test
  fun yearlyChartlistExcludesNowPlayingTrack() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    // Last.fm prepends the currently-playing track (nowplaying=true, no date) on page 1 regardless
    // of the requested window; it must not leak into the queried year.
    val payload =
      """
      {"recenttracks":{"@attr":{"totalPages":"1"},"track":[
        {"artist":{"#text":"Now Artist"},"name":"Now Playing","@attr":{"nowplaying":"true"}},
        {"artist":{"#text":"A"},"name":"T","date":{"uts":"1700000000"}}
      ]}}
      """
        .trimIndent()
    every { rest.getForObject(any<URI>(), String::class.java) } returns payload

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T", playedAtEpochSecond = 1_700_000_000)), songs)
  }

  @Test
  fun pagingReturnsAllSongs() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } answers
      {
        when (page(firstArg())) {
          1 -> recentTracksPayload(3, Song("A", "T1"))
          2 -> recentTracksPayload(3, Song("B", "T2"))
          else -> recentTracksPayload(3)
        }
      }

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T1"), Song("B", "T2")), songs)
  }

  @Test
  fun limitStopsPaging() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(3, Song("A", "T1"))

    val songs = service.yearlyChartlist("cid", 2020, "login", limit = 1)

    assertEquals(listOf(Song("A", "T1")), songs)
    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun zeroTtlBypassesBothRecentTracksCaches() {
    val store = mockk<LastFmRecentTracksCacheStore>()
    val rest = mockk<RestTemplate>()
    val service =
      service(store = store, cacheTtl = Duration.ZERO, persistentRecentTracksCacheEnabled = true)
    service.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))

    repeat(2) { assertEquals("T1", service.yearlyChartlist("cid", 2020, "login").single().title) }

    verify(exactly = 2) { rest.getForObject(any<URI>(), String::class.java) }
    verify(exactly = 0) { store.findByKey(any()) }
    verify(exactly = 0) { store.save(any()) }
  }

  @Test
  fun yearlyChartlistUsesPersistentCacheAcrossServiceInstances() {
    val store = InMemoryLastFmRecentTracksCacheStore()
    val rest = mockk<RestTemplate>()
    val firstService = service(store = store, persistentRecentTracksCacheEnabled = true)
    firstService.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))

    val firstSongs = firstService.yearlyChartlist("cid", 2020, "login")

    val secondRest = mockk<RestTemplate>(relaxed = true)
    val secondService = service(store = store, persistentRecentTracksCacheEnabled = true)
    secondService.rest = secondRest
    val cachedSongs = secondService.yearlyChartlist("cid", 2020, "login")

    assertEquals(
      firstSongs.map { it.copy(playedAtEpochSecond = null) },
      cachedSongs.map { it.copy(playedAtEpochSecond = null) },
    )
    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
    verify(exactly = 0) { secondRest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun yearlyChartlistSkipsPersistentCacheAcrossServiceInstancesWhenDisabled() {
    val store = InMemoryLastFmRecentTracksCacheStore()
    val firstRest = mockk<RestTemplate>()
    val secondRest = mockk<RestTemplate>()
    val firstService = service(store = store)
    val secondService = service(store = store)
    firstService.rest = firstRest
    secondService.rest = secondRest
    every { firstRest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))
    every { secondRest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))

    val firstSongs = firstService.yearlyChartlist("cid", 2020, "login")
    val secondSongs = secondService.yearlyChartlist("cid", 2020, "login")

    assertEquals(firstSongs, secondSongs)
    verify(exactly = 1) { firstRest.getForObject(any<URI>(), String::class.java) }
    verify(exactly = 1) { secondRest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun yearlyChartlistBackfillsPlayedAtFromLegacyCacheEntries() {
    val store = InMemoryLastFmRecentTracksCacheStore()
    store.save(
      StoredLastFmRecentTracksPage(
        cacheKey = legacyCacheKey("login", 2020),
        login = "login",
        from = 1_577_836_800,
        to = 1_609_459_199,
        page = 1,
        sessionKey = "",
        payloadJson = """{"totalPages":1,"songs":[{"artist":"A","title":"T1"}]}""",
        updatedAt = Instant.parse("2026-04-08T10:00:00Z"),
        expiresAt = Instant.parse("2026-04-15T10:00:00Z"),
      ),
    )
    val service =
      service(
        store = store,
        clock = fixedClock("2026-04-08T10:00:00Z"),
        persistentRecentTracksCacheEnabled = true,
      )

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T1", playedAtEpochSecond = 1_609_459_199)), songs)
  }

  @Test
  fun yearlyChartlistRefreshesExpiredPersistentCache() {
    val store = InMemoryLastFmRecentTracksCacheStore()
    val rest = mockk<RestTemplate>()
    val firstService =
      service(
        store = store,
        clock = fixedClock("2026-04-08T10:00:00Z"),
        persistentRecentTracksCacheEnabled = true,
      )
    firstService.rest = rest
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))

    firstService.yearlyChartlist("cid", 2020, "login")

    val expiredRest = mockk<RestTemplate>()
    every { expiredRest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))
    val secondService =
      service(
        store = store,
        clock = fixedClock("2026-04-16T10:00:01Z"),
        persistentRecentTracksCacheEnabled = true,
      )
    secondService.rest = expiredRest

    secondService.yearlyChartlist("cid", 2020, "login")

    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
    verify(exactly = 1) { expiredRest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun yearlyChartlistFetchesRemainingPagesInParallelUpToConfiguredLimit() {
    val rest = mockk<RestTemplate>()
    val service = service(recentTracksParallelism = 2)
    val activeRequests = AtomicInteger()
    val maxActiveRequests = AtomicInteger()
    val startedRequests = CountDownLatch(2)
    val releaseRequests = CountDownLatch(1)
    service.rest = rest

    every { rest.getForObject(any<URI>(), String::class.java) } answers
      {
        when (page(firstArg())) {
          1 -> recentTracksPayload(3, Song("A", "T1"))
          else -> {
            val active = activeRequests.incrementAndGet()
            maxActiveRequests.accumulateAndGet(active, ::maxOf)
            startedRequests.countDown()
            startedRequests.await(2, TimeUnit.SECONDS)
            releaseRequests.await(2, TimeUnit.SECONDS)
            activeRequests.decrementAndGet()
            recentTracksPayload(3, Song("B${page(firstArg())}", "T${page(firstArg())}"))
          }
        }
      }

    val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
    try {
      val future = executor.submit<List<Song>> { service.yearlyChartlist("cid", 2020, "login") }

      assertTrue(startedRequests.await(2, TimeUnit.SECONDS))
      releaseRequests.countDown()
      val songs = future.get(5, TimeUnit.SECONDS)

      assertEquals(3, songs.size)
    } finally {
      releaseRequests.countDown()
      executor.shutdownNow()
    }

    assertEquals(2, maxActiveRequests.get())
  }

  @Test
  fun yearlyChartlistPreservesPageOrderAcrossMultipleParallelBatches() {
    val rest = mockk<RestTemplate>()
    val service = service(recentTracksParallelism = 2)
    service.rest = rest

    every { rest.getForObject(any<URI>(), String::class.java) } answers
      {
        when (page(firstArg())) {
          1 -> recentTracksPayload(5, Song("Artist 1", "Track 1"))
          2 -> recentTracksPayload(5, Song("Artist 2", "Track 2"))
          3 -> recentTracksPayload(5, Song("Artist 3", "Track 3"))
          4 -> recentTracksPayload(5, Song("Artist 4", "Track 4"))
          else -> recentTracksPayload(5, Song("Artist 5", "Track 5"))
        }
      }

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(
      listOf(
        Song("Artist 1", "Track 1"),
        Song("Artist 2", "Track 2"),
        Song("Artist 3", "Track 3"),
        Song("Artist 4", "Track 4"),
        Song("Artist 5", "Track 5"),
      ),
      songs,
    )
    verify(exactly = 5) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun yearlyChartlistFallsBackToNetworkWhenPersistentCacheReadFails() {
    val store = mockk<LastFmRecentTracksCacheStore>()
    val rest = mockk<RestTemplate>()
    val service = service(store = store, persistentRecentTracksCacheEnabled = true)
    service.rest = rest
    every { store.findByKey(any()) } throws IllegalStateException("boom")
    every { store.save(any()) } answers { firstArg() }
    every { rest.getForObject(any<URI>(), String::class.java) } returns
      recentTracksPayload(1, Song("A", "T1"))

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T1")), songs)
    verify(exactly = 1) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun missingUserThrows400() {
    val service = service()
    assertThrows(LastFmException::class.java) { service.yearlyChartlist("c", 2020, "") }
  }

  @Test
  fun rateLimitExceptionParsed() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val ex =
      HttpClientErrorException.create(
        HttpStatus.TOO_MANY_REQUESTS,
        "",
        HttpHeaders(),
        "{\"error\":29,\"message\":\"Rate limit\"}".toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), String::class.java) } throws ex

    val thrown =
      assertThrows(LastFmException::class.java) { service.yearlyChartlist("c", 2020, "u").first() }

    assertEquals(29, thrown.code)
  }

  @Test
  fun invalidApiKeyExceptionParsed() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val ex =
      HttpClientErrorException.create(
        HttpStatus.FORBIDDEN,
        "",
        HttpHeaders(),
        "{\"error\":10,\"message\":\"Invalid API key\"}".toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), String::class.java) } throws ex

    val thrown =
      assertThrows(LastFmException::class.java) { service.yearlyChartlist("c", 2020, "u").first() }

    assertEquals(10, thrown.code)
  }

  @Test
  fun transientBackendFailuresAreRetried() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val sleepCalls = mutableListOf<Long>()
    service.sleeper = LastFmSleeper { millis -> sleepCalls += millis }
    val ex =
      HttpServerErrorException.create(
        HttpStatus.INTERNAL_SERVER_ERROR,
        "",
        HttpHeaders(),
        "{\"error\":8,\"message\":\"Operation failed - Most likely the backend service failed. Please try again.\"}"
          .toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), String::class.java) } throws
      ex andThen
      recentTracksPayload(1, Song("A", "T"))

    val songs = service.yearlyChartlist("cid", 2020, "login")

    assertEquals(listOf(Song("A", "T")), songs)
    assertEquals(listOf(LastFmService.LASTFM_RETRY_DELAY_MS), sleepCalls)
    verify(exactly = 2) { rest.getForObject(any<URI>(), String::class.java) }
  }

  @Test
  fun transientBackendFailuresStopAfterRetryBudget() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val sleepCalls = mutableListOf<Long>()
    service.sleeper = LastFmSleeper { millis -> sleepCalls += millis }
    val ex =
      HttpServerErrorException.create(
        HttpStatus.INTERNAL_SERVER_ERROR,
        "",
        HttpHeaders(),
        "{\"error\":8,\"message\":\"Operation failed - Most likely the backend service failed. Please try again.\"}"
          .toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), String::class.java) } throws ex

    val thrown =
      assertThrows(LastFmException::class.java) { service.yearlyChartlist("cid", 2020, "login") }

    assertEquals(8, thrown.code)
    assertEquals(
      listOf(LastFmService.LASTFM_RETRY_DELAY_MS, LastFmService.LASTFM_RETRY_DELAY_MS * 2),
      sleepCalls,
    )
    verify(exactly = LastFmService.LASTFM_FETCH_ATTEMPTS) {
      rest.getForObject(any<URI>(), String::class.java)
    }
  }

  @Test
  fun sessionKeyAddedToRequestOnlyWhenProvidedByCaller() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val uriSlot = io.mockk.slot<URI>()
    every { rest.getForObject(capture(uriSlot), String::class.java) } returns recentTracksPayload(1)

    service.yearlyChartlist("c", 2020, "login", sessionKey = "sess")

    assertTrue(uriSlot.captured.query!!.contains("sk=sess"))
  }

  @Test
  fun yearlyChartlistDoesNotReuseStoredSessionByLogin() {
    val rest = mockk<RestTemplate>()
    val auth = mockk<LastFmAuthenticationService>()
    every { auth.getSessionKey(any()) } returns "victim-session"
    val service = service(auth = auth)
    service.rest = rest
    val uriSlot = io.mockk.slot<URI>()
    every { rest.getForObject(capture(uriSlot), String::class.java) } returns recentTracksPayload(1)

    service.yearlyChartlist("attacker-client", 2020, "victim-login")

    assertTrue(!uriSlot.captured.query!!.contains("sk="))
    io.mockk.verify(exactly = 0) { auth.getSessionKey(any()) }
  }

  @Test
  fun yearlyChartUsesUtcCalendarBoundariesAndRanksTracksByPlayCount() {
    val rest = mockk<RestTemplate>()
    val service = service().also { it.rest = rest }
    val url = io.mockk.slot<URI>()
    val first = mapOf("name" to "First", "artist" to mapOf("#text" to "A"), "playcount" to "50")
    val second = mapOf("name" to "Second", "artist" to mapOf("name" to "B"), "playcount" to 4)
    every { rest.getForObject(capture(url), Map::class.java) } returns
      mapOf(
        "weeklytrackchart" to
          mapOf(
            "@attr" to mapOf("from" to "1704067200", "to" to "1735689600"),
            "track" to listOf(second, first, first),
          ),
      )
    assertEquals(
      listOf(Song("A", "First"), Song("B", "Second")),
      service.yearlyTopTracks("listener", 2024, "test-session"),
    )
    val query = url.captured.query.split("&").toSet()
    assertTrue(
      query.containsAll(
        listOf(
          "method=user.getWeeklyTrackChart",
          "user=listener",
          "from=1704067200",
          "to=1735689600",
          "sk=test-session",
        ),
      ),
    )
  }

  @Test
  fun currentYearChartsStopAtNowAndRejectUnexpectedDateRanges() {
    val rest = mockk<RestTemplate>()
    val now = Instant.parse("2024-06-01T00:00:00Z")
    val service = service(clock = Clock.fixed(now, ZoneOffset.UTC)).also { it.rest = rest }
    val url = io.mockk.slot<URI>()
    every { rest.getForObject(capture(url), Map::class.java) } returns
      mapOf(
        "weeklytrackchart" to
          mapOf(
            "@attr" to mapOf("from" to 1704067200, "to" to now.epochSecond),
            "track" to emptyList<String>(),
          ),
      )
    assertTrue(service.yearlyTopTracks("listener", 2024).isEmpty())
    assertTrue(url.captured.query.split("&").contains("to=${now.epochSecond}"))
    assertTrue(service.yearlyTopTracks("listener", 2025).isEmpty())
    assertEquals(
      502,
      assertThrows(LastFmException::class.java) { service.yearlyTopTracks("listener", 2023) }.code,
    )
    verify(exactly = 2) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun globalChartlistFetchesRankedPagesAndSkipsDuplicateSongs() {
    val rest = mockk<RestTemplate>()
    val service = service().also { it.rest = rest }
    val calls = mutableListOf<URI>()
    every { rest.getForObject(capture(calls), Map::class.java) } answers
      {
        val page = calls.size
        val first = mapOf("name" to "One", "artist" to mapOf("name" to "A"))
        val second = mapOf("name" to " Two ", "artist" to mapOf("name" to "B"))
        mapOf(
          "toptracks" to
            mapOf(
              "track" to if (page == 1) List(50) { first } else listOf(first, second),
              "@attr" to mapOf("page" to page, "totalPages" to "2", "total" to "52"),
            ),
        )
      }
    val songs =
      kotlinx.coroutines.runBlocking { service.globalChartlist(" login ", "test-session") }
    assertEquals(listOf(Song("A", "One"), Song("B", "Two")), songs)
    assertEquals(2, calls.size)
    calls.forEachIndexed { index, uri ->
      val query = uri.query.split("&").toSet()
      assertTrue(
        query.containsAll(
          listOf(
            "method=user.getTopTracks",
            "period=overall",
            "user=login",
            "limit=50",
            "page=${index + 1}",
            "sk=test-session",
          ),
        ),
      )
      assertTrue(query.none { it.startsWith("from=") || it.startsWith("to=") })
    }
  }

  @Test
  fun globalChartlistStopsAfterSevenPagesAndDoesNotLookUpOtherSessions() {
    val service = service()
    val rest = mockk<RestTemplate>()
    service.rest = rest
    val calls = mutableListOf<URI>()
    every { rest.getForObject(capture(calls), Map::class.java) } answers
      {
        mapOf(
          "toptracks" to
            mapOf(
              "track" to
                List(50) { index ->
                  mapOf(
                    "name" to "Track ${(calls.size - 1) * 50 + index + 1}",
                    "artist" to mapOf("name" to "A"),
                  )
                },
              "@attr" to mapOf("page" to calls.size, "totalPages" to 999),
            ),
        )
      }
    val songs = kotlinx.coroutines.runBlocking { service.globalChartlist("listener") }
    assertEquals((1..350).map { "Track $it" }, songs.map { it.title })
    assertEquals(7, calls.size)
    assertTrue(calls.none { it.query.contains("sk=") })
  }

  @Test
  fun emptyChartsAreSafeAndPartialChartsCannotReplaceExistingFavorites() {
    val rest = mockk<RestTemplate>()
    val service = service().also { it.rest = rest }
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf("toptracks" to mapOf("@attr" to mapOf("totalPages" to "0")))
    assertTrue(kotlinx.coroutines.runBlocking { service.globalChartlist("listener") }.isEmpty())
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf(
        "toptracks" to
          mapOf(
            "track" to List(50) { mapOf("name" to "One", "artist" to mapOf("name" to "A")) },
            "@attr" to mapOf("page" to 1, "totalPages" to "2"),
          ),
      ) andThen
      mapOf(
        "toptracks" to
          mapOf(
            "track" to listOf(mapOf("name" to "Missing artist")),
            "@attr" to mapOf("page" to 2, "totalPages" to "2"),
          ),
      )
    assertEquals(
      502,
      assertThrows(LastFmException::class.java) {
          kotlinx.coroutines.runBlocking { service.globalChartlist("listener") }
        }
        .code,
    )
  }

  @Test
  fun globalChartlistRejectsTruncatedPagesBeforeReturningAnyMatches() {
    val rest = mockk<RestTemplate>()
    val service = service().also { it.rest = rest }
    val row = mapOf("name" to "One", "artist" to mapOf("name" to "A"))
    val attributes =
      listOf(
        mapOf("page" to 1, "totalPages" to 2, "total" to 51),
        mapOf("page" to 1, "totalPages" to 1, "total" to 2),
        mapOf("page" to 1, "totalPages" to 0),
        mapOf("page" to 2, "totalPages" to 1),
      )
    for (attrs in attributes) {
      every { rest.getForObject(any<URI>(), Map::class.java) } returns
        mapOf("toptracks" to mapOf("track" to row, "@attr" to attrs))
      val failure =
        assertThrows(LastFmException::class.java) {
          kotlinx.coroutines.runBlocking { service.globalChartlist("listener") }
        }
      assertEquals(502, failure.code)
    }
    verify(exactly = attributes.size) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun libraryArtistsParsesPageAndBuildsExpectedRequest() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val uriSlot = io.mockk.slot<URI>()
    every { rest.getForObject(capture(uriSlot), Map::class.java) } returns
      mapOf(
        "artists" to
          mapOf(
            "@attr" to
              mapOf("page" to "2", "perPage" to "100", "totalPages" to "79", "total" to "7803"),
            "artist" to
              listOf(
                mapOf(
                  "name" to "Linkin Park",
                  "playcount" to "10900",
                  "mbid" to "f59c5520-5f46-4d2c-b2c4-822eabf53419",
                  "url" to "https://www.last.fm/music/Linkin+Park",
                ),
                mapOf(
                  "name" to "Slayer",
                  "playcount" to 6600,
                  "mbid" to "",
                  "url" to "https://www.last.fm/music/Slayer",
                ),
              ),
          ),
      )

    val result = service.libraryArtists(" lisek188 ", page = 2, limit = 100)

    assertEquals(
      LastFmLibraryPage(
        artists =
          listOf(
            LastFmLibraryArtist(
              name = "Linkin Park",
              playcount = 10900,
              mbid = "f59c5520-5f46-4d2c-b2c4-822eabf53419",
              url = "https://www.last.fm/music/Linkin+Park",
            ),
            LastFmLibraryArtist(
              name = "Slayer",
              playcount = 6600,
              mbid = null,
              url = "https://www.last.fm/music/Slayer",
            ),
          ),
        page = 2,
        perPage = 100,
        totalPages = 79,
        total = 7803,
      ),
      result,
    )
    assertTrue(uriSlot.captured.query!!.contains("method=library.getArtists"))
    assertTrue(uriSlot.captured.query!!.contains("user=lisek188"))
    assertTrue(uriSlot.captured.query!!.contains("page=2"))
    assertTrue(uriSlot.captured.query!!.contains("limit=100"))
    assertTrue(uriSlot.captured.query!!.contains("api_key="))
  }

  @Test
  fun libraryArtistsRejectsInvalidPaging() {
    val service = service()

    assertThrows(IllegalArgumentException::class.java) {
      service.libraryArtists("lisek188", page = 0, limit = 100)
    }
    assertThrows(IllegalArgumentException::class.java) {
      service.libraryArtists("lisek188", page = 1, limit = 201)
    }
  }

  @Test
  fun libraryExportFetchesAllPagesAndCachesResult() {
    val rest = mockk<RestTemplate>()
    val service = service(recentTracksParallelism = 2)
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } answers
      {
        val currentPage = page(firstArg())
        mapOf(
          "artists" to
            mapOf(
              "@attr" to
                mapOf(
                  "page" to currentPage.toString(),
                  "perPage" to "200",
                  "totalPages" to "3",
                  "total" to "3",
                ),
              "artist" to
                listOf(
                  mapOf(
                    "name" to "Artist $currentPage",
                    "playcount" to (currentPage * 10).toString(),
                    "mbid" to "",
                    "url" to "https://www.last.fm/music/Artist+$currentPage",
                  ),
                ),
            ),
        )
      }

    val first = service.libraryExport(" lisek188 ")
    val second = service.libraryExport("lisek188")

    assertEquals(listOf("Artist 1", "Artist 2", "Artist 3"), first.artists.map { it.name })
    assertEquals(3L, first.totalArtists)
    assertEquals(60L, first.totalScrobbles)
    assertEquals(first, second)
    verify(exactly = 3) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun libraryExportSharesConcurrentColdLoads() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val firstRequestStarted = CountDownLatch(1)
    val releaseFirstRequest = CountDownLatch(1)
    val secondCallerStarted = CountDownLatch(1)
    every { rest.getForObject(any<URI>(), Map::class.java) } answers
      {
        val currentPage = page(firstArg())
        if (currentPage == 1) {
          firstRequestStarted.countDown()
          check(releaseFirstRequest.await(5, TimeUnit.SECONDS))
        }
        mapOf(
          "artists" to
            mapOf(
              "@attr" to mapOf("page" to "$currentPage", "totalPages" to "3", "total" to "3"),
              "artist" to mapOf("name" to "Artist $currentPage", "playcount" to "10"),
            ),
        )
      }
    val executor = Executors.newFixedThreadPool(2)
    try {
      val first = executor.submit<LastFmLibraryExport> { service.libraryExport(" lisek188 ") }
      assertTrue(firstRequestStarted.await(2, TimeUnit.SECONDS))
      val second =
        executor.submit<LastFmLibraryExport> {
          secondCallerStarted.countDown()
          service.libraryExport("LISEK188")
        }
      assertTrue(secondCallerStarted.await(2, TimeUnit.SECONDS))
      assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }
      releaseFirstRequest.countDown()

      val export = first.get(5, TimeUnit.SECONDS)
      assertEquals(export, second.get(5, TimeUnit.SECONDS))
      assertEquals(listOf("Artist 1", "Artist 2", "Artist 3"), export.artists.map { it.name })
      verify(exactly = 3) { rest.getForObject(any<URI>(), Map::class.java) }
    } finally {
      releaseFirstRequest.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun libraryExportFollowersReturn503WithoutCancellingOrDuplicatingOwner() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val requestCount = AtomicInteger()
    val ownerStarted = CountDownLatch(1)
    val releaseOwner = CountDownLatch(1)
    every { rest.getForObject(any<URI>(), Map::class.java) } answers
      {
        requestCount.incrementAndGet()
        val currentPage = page(firstArg())
        if (currentPage == 1) {
          ownerStarted.countDown()
          check(releaseOwner.await(10, TimeUnit.SECONDS))
        }
        mapOf(
          "artists" to
            mapOf(
              "@attr" to mapOf("page" to "$currentPage", "totalPages" to "3", "total" to "3"),
              "artist" to mapOf("name" to "Artist $currentPage", "playcount" to "10"),
            ),
        )
      }
    val spotify = mockk<SpotifyAuthenticationService>()
    every { spotify.isAuthorizedSession("session_test") } returns true
    val mvc =
      MockMvcBuilders.standaloneSetup(LastFmController(service, spotify, "login"))
        .setControllerAdvice(ExceptionLoggingAdvice())
        .build()
    val executor = Executors.newFixedThreadPool(2)
    try {
      val owner = executor.submit<LastFmLibraryExport> { service.libraryExport("login") }
      assertTrue(ownerStarted.await(2, TimeUnit.SECONDS))
      executor
        .submit {
          mvc
            .perform(
              get("/api/lastfm/users/LOGIN/library").cookie(Cookie("clientId", "session_test")),
            )
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "1"))
        }
        .get(2, TimeUnit.SECONDS)
      assertEquals(1, requestCount.get())
      releaseOwner.countDown()
      assertEquals(3, owner.get(5, TimeUnit.SECONDS).artists.size)

      mvc
        .perform(get("/api/lastfm/users/login/library").cookie(Cookie("clientId", "session_test")))
        .andExpect(status().isOk())
      assertEquals(3, requestCount.get())
    } finally {
      releaseOwner.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun interruptedLibraryFollowerPreservesInterruptWithoutDuplicatingOwner() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val ownerStarted = CountDownLatch(1)
    val releaseOwner = CountDownLatch(1)
    every { rest.getForObject(any<URI>(), Map::class.java) } answers
      {
        ownerStarted.countDown()
        check(releaseOwner.await(10, TimeUnit.SECONDS))
        mapOf("artists" to mapOf("@attr" to mapOf("page" to "1", "totalPages" to "1")))
      }
    val executor = Executors.newFixedThreadPool(2)
    try {
      val owner = executor.submit<LastFmLibraryExport> { service.libraryExport("login") }
      assertTrue(ownerStarted.await(2, TimeUnit.SECONDS))
      executor
        .submit {
          Thread.currentThread().interrupt()
          try {
            val error =
              assertThrows(LastFmLibraryBusyException::class.java) {
                service.libraryExport("LOGIN")
              }
            assertTrue(error.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
          } finally {
            Thread.interrupted()
          }
        }
        .get(2, TimeUnit.SECONDS)
      releaseOwner.countDown()
      owner.get(5, TimeUnit.SECONDS)
      verify(exactly = 1) { rest.getForObject(any<URI>(), Map::class.java) }
    } finally {
      releaseOwner.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun libraryExportRetriesAfterFailedLoad() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } throws
      HttpClientErrorException(HttpStatus.BAD_REQUEST)

    assertThrows(LastFmException::class.java) { service.libraryExport("lisek188") }
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf(
        "artists" to
          mapOf(
            "@attr" to mapOf("page" to "1", "totalPages" to "1", "total" to "1"),
            "artist" to mapOf("name" to "Recovered Artist", "playcount" to "10"),
          ),
      )

    assertEquals("Recovered Artist", service.libraryExport("lisek188").artists.single().name)
    verify(exactly = 2) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun libraryExportAllowsExactlyFiftyPages() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } answers
      {
        val currentPage = page(firstArg())
        mapOf(
          "artists" to
            mapOf(
              "@attr" to mapOf("page" to "$currentPage", "totalPages" to "50", "total" to "50"),
              "artist" to mapOf("name" to "Artist $currentPage", "playcount" to "10"),
            ),
        )
      }

    val export = service.libraryExport("lisek188")

    assertEquals((1..50).map { "Artist $it" }, export.artists.map { it.name })
    verify(exactly = 50) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun libraryExportRejectsLibrariesAbovePageLimit() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf(
        "artists" to
          mapOf(
            "@attr" to
              mapOf(
                "page" to "1",
                "perPage" to "200",
                "totalPages" to (LastFmService.LIBRARY_EXPORT_MAX_PAGES + 1).toString(),
                "total" to "10200",
              ),
            "artist" to emptyList<Map<String, String>>(),
          ),
      )

    val error = assertThrows(LastFmException::class.java) { service.libraryExport("lisek188") }

    assertTrue(error.message.contains("maximum export size"))
    verify(exactly = 1) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun trackSimilarParsesSongsAndUsesCache() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf(
        "similartracks" to
          mapOf(
            "track" to
              listOf(
                mapOf(
                  "name" to "Signal",
                  "match" to "0.81",
                  "artist" to mapOf("name" to "Artist B"),
                ),
              ),
          ),
      )

    val first = service.trackSimilar("Artist A", "Seed Song", 5)
    val second = service.trackSimilar("Artist A", "Seed Song", 5)

    assertEquals(listOf(LastFmSimilarTrack(Song("Artist B", "Signal"), 0.81)), first)
    assertEquals(first, second)
    verify(exactly = 1) { rest.getForObject(any<URI>(), Map::class.java) }
  }

  @Test
  fun artistSimilarParsesArtists() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } returns
      mapOf(
        "similarartists" to
          mapOf(
            "artist" to
              listOf(
                mapOf("name" to "Night Swim", "match" to "0.55"),
                mapOf("name" to "Afterglow", "match" to 0.42),
              ),
          ),
      )

    val result = service.artistSimilar("Artist A", 5)

    assertEquals(
      listOf(LastFmSimilarArtist("Night Swim", 0.55), LastFmSimilarArtist("Afterglow", 0.42)),
      result,
    )
  }

  @Test
  fun userExistsReturnsTrue() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } returns emptyMap<String, Any>()

    val result = service.userExists("login")

    assertEquals(true, result)
  }

  @Test
  fun userExistsReturnsFalseOnNotFound() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val ex =
      HttpClientErrorException.create(
        HttpStatus.NOT_FOUND,
        "",
        HttpHeaders(),
        "{\"error\":6,\"message\":\"Not found\"}".toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), Map::class.java) } throws ex

    val result = service.userExists("login")

    assertEquals(false, result)
  }

  @Test
  fun userExistsThrowsOtherErrors() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    val ex =
      HttpClientErrorException.create(
        HttpStatus.UNAUTHORIZED,
        "",
        HttpHeaders(),
        "{\"error\":17,\"message\":\"Login\"}".toByteArray(),
        null,
      )
    every { rest.getForObject(any<URI>(), Map::class.java) } throws ex

    assertThrows(LastFmException::class.java) { service.userExists("login") }
  }

  @Test
  fun networkErrorsAreWrapped() {
    val rest = mockk<RestTemplate>()
    val service = service()
    service.rest = rest
    every { rest.getForObject(any<URI>(), Map::class.java) } throws ResourceAccessException("boom")

    val ex = assertThrows(LastFmException::class.java) { service.userExists("u") }

    assertEquals(503, ex.code)
  }

  private fun service(
    auth: LastFmAuthenticationService = mockk(relaxed = true),
    store: LastFmRecentTracksCacheStore = InMemoryLastFmRecentTracksCacheStore(),
    clock: Clock = fixedClock(),
    recentTracksParallelism: Int = LastFmService.DEFAULT_RECENT_TRACKS_MAX_PARALLELISM,
    cacheTtl: Duration = LastFmService.DEFAULT_CACHE_TTL,
    persistentRecentTracksCacheEnabled: Boolean =
      LastFmService.DEFAULT_PERSISTENT_RECENT_TRACKS_CACHE_ENABLED,
  ): LastFmService {
    return LastFmService(
      lastFmAuthService = auth,
      lastFmRecentTracksCacheStore = store,
      clock = clock,
      configuredRecentTracksParallelism = recentTracksParallelism,
      configuredCacheTtl = cacheTtl,
      configuredPersistentRecentTracksCacheEnabled = persistentRecentTracksCacheEnabled,
    )
  }

  private fun recentTracksPage(totalPages: Int, vararg songs: Song): Map<String, Any> {
    return mapOf(
      "recenttracks" to
        mapOf(
          "@attr" to mapOf("totalPages" to totalPages.toString()),
          "track" to
            songs.map { song ->
              buildMap<String, Any> {
                put("artist", mapOf("#text" to song.artist))
                put("name", song.title)
                song.playedAtEpochSecond?.let { put("date", mapOf("uts" to it.toString())) }
              }
            },
        ),
    )
  }

  private fun recentTracksPayload(totalPages: Int, vararg songs: Song): String {
    return jacksonObjectMapper().writeValueAsString(recentTracksPage(totalPages, *songs))
  }

  private fun page(uri: URI): Int {
    return uri.query
      ?.split("&")
      ?.firstOrNull { it.startsWith("page=") }
      ?.substringAfter("=")
      ?.toInt() ?: 1
  }

  private fun fixedClock(instant: String = "2026-04-08T10:00:00Z"): Clock {
    return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)
  }

  private fun legacyCacheKey(user: String, year: Int): String {
    val from = LocalDate.of(year, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
    val to = LocalDate.of(year, 12, 31).atTime(23, 59, 59).toEpochSecond(ZoneOffset.UTC)
    val digest =
      MessageDigest.getInstance("SHA-256")
        .digest("$user|$from|$to|1|".toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
  }
}
