package com.lis.spotify.service

import com.lis.spotify.persistence.InMemoryRefreshStateStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.scheduling.TaskScheduler

class SpotifyTopPlaylistsRefreshServiceTest {
  private val scheduler = mockk<TaskScheduler>()
  private val interval = Duration.ofMinutes(30)
  private val clock = Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneOffset.UTC)
  private val state = InMemoryRefreshStateStore()

  private fun createService(
    authService: SpotifyAuthenticationService = mockk(relaxed = true),
    playlists: SpotifyTopPlaylistsService = mockk(relaxed = true),
    refreshStateStore: InMemoryRefreshStateStore = state,
    clientId: String = "cid",
    token: String = "refresh-token",
    enabled: Boolean = true,
    onStartup: Boolean = true,
    delay: Duration = interval,
  ) =
    SpotifyTopPlaylistsRefreshService(
      spotifyAuthenticationService = authService,
      spotifyTopPlaylistsService = playlists,
      refreshStateStore = refreshStateStore,
      refreshEnabled = enabled,
      refreshClientId = clientId,
      refreshToken = token,
      refreshOnStartupEnabled = onStartup,
      refreshTriggerToken = "secret",
      scheduler = scheduler,
      refreshInterval = delay,
      clock = clock,
    )

  @Test
  fun startupRegistersOneImmediateTaskWithoutRunningOnTheReadyThread() {
    val task = slot<Runnable>()
    every { scheduler.scheduleWithFixedDelay(capture(task), clock.instant(), interval) } returns
      mockk()

    val auth = mockk<SpotifyAuthenticationService>(relaxed = true)
    every { auth.refreshToken(any()) } returns true
    createService(authService = auth).scheduleRefreshes()

    verify(exactly = 1) { scheduler.scheduleWithFixedDelay(any(), any<Instant>(), any<Duration>()) }
    assertNull(state.getTopPlaylists())
    task.captured.run()
    assertEquals("COMPLETED", state.getTopPlaylists()?.lastStatus)
    assertEquals(clock.instant(), state.getTopPlaylists()?.lastCompletedAt)
  }

  @Test
  fun disablingStartupDelaysTheFirstRefreshByOneFullInterval() {
    val firstRun = clock.instant().plus(interval)
    every { scheduler.scheduleWithFixedDelay(any(), firstRun, interval) } returns mockk()

    createService(onStartup = false).scheduleRefreshes()

    verify(exactly = 1) { scheduler.scheduleWithFixedDelay(any(), firstRun, interval) }
    assertNull(state.getTopPlaylists())
  }

  @Test
  fun disabledRefreshDoesNotScheduleWork() {
    createService(enabled = false).scheduleRefreshes()
    verify(exactly = 0) { scheduler.scheduleWithFixedDelay(any(), any<Instant>(), any<Duration>()) }
    assertNull(state.getTopPlaylists())
  }

  @Test
  fun schedulerRejectionDoesNotFailStartupOrRecordAPhantomRun() {
    every { scheduler.scheduleWithFixedDelay(any(), any<Instant>(), any<Duration>()) } throws
      RejectedExecutionException()
    createService().scheduleRefreshes()
    assertNull(state.getTopPlaylists())
  }

  @Test
  fun invalidRefreshIntervalCannotStartATightLoop() {
    assertThrows<IllegalArgumentException> {
      createService(delay = Duration.ZERO).scheduleRefreshes()
    }
  }

  @Test
  fun refreshConfiguredPlaylistsUsesConfiguredRefreshToken() {
    val authService = mockk<SpotifyAuthenticationService>(relaxed = true)
    val topPlaylistsService = mockk<SpotifyTopPlaylistsService>()
    val refreshStateStore = InMemoryRefreshStateStore()
    val cacheClientId = slot<String>()
    every { authService.refreshToken(capture(cacheClientId)) } returns true
    every { topPlaylistsService.updateTopPlaylists(any()) } returns listOf("playlist-1")

    val service = createService(authService, topPlaylistsService, refreshStateStore)

    service.refreshConfiguredPlaylists("test")

    assertTrue(cacheClientId.captured.startsWith("configured-top-playlists-refresh-"))
    assertFalse(cacheClientId.captured == "cid")
    verify { authService.seedRefreshToken(cacheClientId.captured, "refresh-token") }
    verify(exactly = 0) { authService.seedRefreshToken("cid", any()) }
    verify { authService.refreshToken(cacheClientId.captured) }
    verify { topPlaylistsService.updateTopPlaylists(cacheClientId.captured) }
    val savedState = refreshStateStore.getTopPlaylists()
    assertNotNull(savedState)
    assertEquals("COMPLETED", savedState?.lastStatus)
    assertEquals(listOf("playlist-1"), savedState?.lastPlaylistIds)
    assertEquals("cid", savedState?.clientId)
    assertNotNull(savedState?.lastStartedAt)
    assertNotNull(savedState?.lastCompletedAt)
  }

  @Test
  fun refreshConfiguredPlaylistsSkipsWhenRefreshFails() {
    val authService = mockk<SpotifyAuthenticationService>(relaxed = true)
    val topPlaylistsService = mockk<SpotifyTopPlaylistsService>(relaxed = true)
    val refreshStateStore = InMemoryRefreshStateStore()
    val cacheClientId = slot<String>()
    every { authService.refreshToken(capture(cacheClientId)) } returns false

    val service = createService(authService, topPlaylistsService, refreshStateStore)

    service.refreshConfiguredPlaylists("test")

    assertTrue(cacheClientId.captured.startsWith("configured-top-playlists-refresh-"))
    assertFalse(cacheClientId.captured == "cid")
    verify { authService.seedRefreshToken(cacheClientId.captured, "refresh-token") }
    verify(exactly = 0) { authService.seedRefreshToken("cid", any()) }
    verify { authService.refreshToken(cacheClientId.captured) }
    verify(exactly = 0) { topPlaylistsService.updateTopPlaylists(any()) }
    assertEquals("FAILED_SPOTIFY_REFRESH", refreshStateStore.getTopPlaylists()?.lastStatus)
  }

  @Test
  fun refreshConfiguredPlaylistsSkipsWhenAlreadyRunning() {
    val authService = mockk<SpotifyAuthenticationService>(relaxed = true)
    val topPlaylistsService = mockk<SpotifyTopPlaylistsService>()
    val refreshStateStore = InMemoryRefreshStateStore()
    every { authService.refreshToken(any()) } returns true

    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    every { topPlaylistsService.updateTopPlaylists(any()) } answers
      {
        started.countDown()
        release.await(2, TimeUnit.SECONDS)
        listOf("playlist-1")
      }

    val service = createService(authService, topPlaylistsService, refreshStateStore)

    val executor = Executors.newSingleThreadExecutor()
    try {
      val first = executor.submit<List<String>?> { service.refreshConfiguredPlaylists("first") }
      assertTrue(started.await(2, TimeUnit.SECONDS))

      // A second trigger while the first run is in flight must be skipped, not run concurrently.
      val second = service.refreshConfiguredPlaylists("second")
      assertNull(second)

      release.countDown()
      assertEquals(listOf("playlist-1"), first.get(2, TimeUnit.SECONDS))
    } finally {
      release.countDown()
      executor.shutdownNow()
    }

    verify(exactly = 1) { topPlaylistsService.updateTopPlaylists(any()) }
  }

  @Test
  fun isTriggerAuthorizedMatchesConfiguredToken() {
    val service = createService()

    assertTrue(service.isTriggerAuthorized("secret"))
    assertFalse(service.isTriggerAuthorized("wrong"))
  }

  @Test
  fun refreshConfiguredPlaylistsSkipsWhenCredentialsMissing() {
    val refreshStateStore = InMemoryRefreshStateStore()
    val service = createService(refreshStateStore = refreshStateStore, clientId = "", token = "")

    val result = service.refreshConfiguredPlaylists("test")

    assertEquals(null, result)
    assertEquals("SKIPPED_MISSING_CREDENTIALS", refreshStateStore.getTopPlaylists()?.lastStatus)
  }

  @Test
  fun refreshConfiguredPlaylistsLeavesClientIdEmptyWhenCredentialsMissing() {
    val refreshStateStore = InMemoryRefreshStateStore()
    val service = createService(refreshStateStore = refreshStateStore, clientId = "", token = "")

    service.refreshConfiguredPlaylists("test")

    assertNull(refreshStateStore.getTopPlaylists()?.clientId)
  }

  @Test
  fun aTokenStoreFailureDoesNotLeaveARefreshStartedOrBlockTheNextRun() {
    val auth = mockk<SpotifyAuthenticationService>(relaxed = true)
    every { auth.seedRefreshToken(any(), any()) } throws
      IllegalStateException("store unavailable") andThen
      Unit
    every { auth.refreshToken(any()) } returns true
    val service = createService(authService = auth)

    assertNull(service.refreshConfiguredPlaylists("schedule"))
    assertEquals("FAILED", state.getTopPlaylists()?.lastStatus)
    assertNotNull(service.refreshConfiguredPlaylists("http"))
    assertEquals("COMPLETED", state.getTopPlaylists()?.lastStatus)
  }

  @Test
  fun refreshConfiguredPlaylistsMarksFailureWhenPlaylistUpdateThrows() {
    val authService = mockk<SpotifyAuthenticationService>(relaxed = true)
    val topPlaylistsService = mockk<SpotifyTopPlaylistsService>()
    val refreshStateStore = InMemoryRefreshStateStore()
    every { authService.refreshToken(any()) } returns true
    every { topPlaylistsService.updateTopPlaylists(any()) } throws IllegalStateException("boom")
    val service = createService(authService, topPlaylistsService, refreshStateStore)

    val result = service.refreshConfiguredPlaylists("test")

    assertNull(result)
    assertEquals("FAILED", refreshStateStore.getTopPlaylists()?.lastStatus)
  }
}
