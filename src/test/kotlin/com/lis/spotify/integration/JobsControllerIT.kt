package com.lis.spotify.integration

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.configureFor
import com.github.tomakehurst.wiremock.client.WireMock.reset as wireMockReset
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.lis.spotify.domain.AuthToken
import com.lis.spotify.domain.Playlist
import com.lis.spotify.service.AuthenticationRequiredException
import com.lis.spotify.service.ForgottenObsessionsPlaylistResult
import com.lis.spotify.service.LastFmAuthenticationService
import com.lis.spotify.service.PrivateMoodPlaylistResult
import com.lis.spotify.service.PrivateMoodTaxonomyResult
import com.lis.spotify.service.PrivateMoodTaxonomyService
import com.lis.spotify.service.SpotifyAuthenticationService
import com.lis.spotify.service.SpotifyTopPlaylistsService
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.TestRestTemplate
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.*
import org.springframework.scheduling.TaskScheduler
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(JobsControllerIT.Config::class)
class JobsControllerIT
@Autowired
constructor(
  private val rest: TestRestTemplate,
  private val playlistService: SpotifyTopPlaylistsService,
  private val privateMoodTaxonomyService: PrivateMoodTaxonomyService,
  private val lastFmAuthenticationService: LastFmAuthenticationService,
  private val spotifyAuthenticationService: SpotifyAuthenticationService,
) {
  companion object {
    private const val TEST_SESSION_ID = "session_test"
    val wm = WireMockServer(WireMockConfiguration.options().dynamicPort())
    val baseUrl: String
      get() = "http://localhost:${wm.port()}"

    @JvmStatic
    @DynamicPropertySource
    fun props(registry: DynamicPropertyRegistry) {
      wm.start()
      configureFor("localhost", wm.port())
      val base = baseUrl
      registry.add("BASE_URL") { "http://localhost" }
      registry.add("SPOTIFY_CLIENT_ID") { "id" }
      registry.add("SPOTIFY_CLIENT_SECRET") { "secret" }
      registry.add("LASTFM_API_KEY") { "key" }
      registry.add("LASTFM_API_SECRET") { "secret" }
      registry.add("LASTFM_API_URL") { "$base/2.0/" }
      registry.add("LASTFM_AUTHORIZE_URL") { "$base/auth" }
      registry.add("SPOTIFY_AUTH_URL") { "$base/s-auth" }
      registry.add("SPOTIFY_TOKEN_URL") { "$base/s-token" }
    }

    @JvmStatic
    @AfterAll
    fun stop() {
      wm.stop()
    }
  }

  @BeforeEach
  fun reset() {
    wireMockReset()
    spotifyAuthenticationService.clearCache()
    spotifyAuthenticationService.setAuthToken(
      AuthToken("access", "Bearer", "scope", 3600, "refresh", TEST_SESSION_ID),
    )
    clearMocks(playlistService, privateMoodTaxonomyService, lastFmAuthenticationService)
    every { playlistService.updateYearlyPlaylists(any(), any(), any(), any(), any()) } returns
      listOf(Playlist("alltime", "LAST.FM"), Playlist("year", "LAST.FM 2024"))
    every { playlistService.updateForgottenObsessionsPlaylist(any(), any(), any(), any()) } returns
      ForgottenObsessionsPlaylistResult("playlist-1", 12, 12, 18)
    every {
      privateMoodTaxonomyService.updatePrivateMoodTaxonomyPlaylists(
        any(),
        any(),
        any(),
        any(),
        any(),
      )
    } returns
      PrivateMoodTaxonomyResult(
        listOf(
          PrivateMoodPlaylistResult("Anchor", "Private Mood - Anchor", "anchor-id", 12, 20),
          PrivateMoodPlaylistResult("Happy", "Private Mood - Happy", "happy-id", 10, 16),
          PrivateMoodPlaylistResult("Sad", "Private Mood - Sad", "sad-id", 9, 15),
          PrivateMoodPlaylistResult("Surge", "Private Mood - Surge", "surge-id", 8, 14),
          PrivateMoodPlaylistResult("Night Drift", "Private Mood - Night Drift", "night-id", 6, 9),
          PrivateMoodPlaylistResult("Frontier", "Private Mood - Frontier", "frontier-id", 15, 24),
        ),
      )
    every { playlistService.updateTopPlaylists(any()) } returns emptyList()
    every { lastFmAuthenticationService.isAuthorized("login", "lastfm-token") } returns true
  }

  @Test
  fun jobStartRejectsUnauthorizedClient() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=unknown")
    val req = HttpEntity(mapOf("lastFmLogin" to "login"), headers)

    val resp = rest.postForEntity("/jobs", req, String::class.java)

    assertEquals(HttpStatus.UNAUTHORIZED, resp.statusCode)
  }

  @Test
  fun jobLifecycle() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "login"), headers)
    val resp = rest.postForEntity("/jobs", req, Map::class.java)
    assertEquals(HttpStatus.ACCEPTED, resp.statusCode)
    val jobId = resp.body?.get("jobId") as String

    val status = getJobStatus(jobId)

    assertEquals(HttpStatus.OK, status.statusCode)
    assertEquals("COMPLETED", status.body?.get("state"))
    assertEquals(100, status.body?.get("progressPercent"))
    assertEquals(listOf("alltime", "year"), status.body?.get("playlistIds"))
    assertEquals(listOf("LAST.FM", "LAST.FM 2024"), status.body?.get("playlistNames"))
  }

  @Test
  fun mostPlayedBuildUsesTheSameAuthorizedAccountAndBackgroundJob() {
    val headers =
      HttpHeaders().apply {
        set("X-Requested-With", "XMLHttpRequest")
        add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
      }
    val req = HttpEntity(mapOf("lastFmLogin" to "login", "mostPlayed" to true), headers)
    val response = rest.postForEntity("/jobs", req, Map::class.java)
    assertEquals(HttpStatus.ACCEPTED, response.statusCode)
    val status = getJobStatus(response.body?.get("jobId") as String)
    assertEquals("COMPLETED", status.body?.get("state"))
    io.mockk.verify(exactly = 1) {
      playlistService.updateYearlyPlaylists(TEST_SESSION_ID, "login", "lastfm-token", true, any())
    }
  }

  @Test
  fun jobAuthFailurePreservesLastFmRedirect() {
    every { playlistService.updateYearlyPlaylists(any(), any(), any(), any(), any()) } throws
      AuthenticationRequiredException("LASTFM")
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "login"), headers)

    val resp = rest.postForEntity("/jobs", req, Map::class.java)
    val jobId = resp.body?.get("jobId") as String

    val status = getJobStatus(jobId)

    assertEquals(HttpStatus.OK, status.statusCode)
    assertEquals("FAILED", status.body?.get("state"))
    assertEquals("/auth/lastfm?lastFmLogin=login", status.body?.get("redirectUrl"))
  }

  @Test
  fun forgottenObsessionsJobReturnsPlaylistIds() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "login"), headers)

    val resp = rest.postForEntity("/jobs/forgotten-obsessions", req, Map::class.java)
    val jobId = resp.body?.get("jobId") as String
    val status = getJobStatus(jobId)

    assertEquals(HttpStatus.OK, status.statusCode)
    assertEquals("COMPLETED", status.body?.get("state"))
    assertEquals(listOf("playlist-1"), status.body?.get("playlistIds"))
  }

  @Test
  fun forgottenObsessionsJobRejectsBlankLogin() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "   "), headers)

    val resp = rest.postForEntity("/jobs/forgotten-obsessions", req, Map::class.java)

    assertEquals(HttpStatus.BAD_REQUEST, resp.statusCode)
  }

  @Test
  fun privateMoodTaxonomyJobReturnsPlaylistIds() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "login"), headers)

    val resp = rest.postForEntity("/jobs/private-mood-taxonomy", req, Map::class.java)
    val jobId = resp.body?.get("jobId") as String
    val status = getJobStatus(jobId)

    assertEquals(HttpStatus.OK, status.statusCode)
    assertEquals("COMPLETED", status.body?.get("state"))
    assertEquals(
      listOf("anchor-id", "happy-id", "sad-id", "surge-id", "night-id", "frontier-id"),
      status.body?.get("playlistIds"),
    )
  }

  @Test
  fun privateMoodTaxonomyJobRejectsBlankLogin() {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=lastfm-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "   "), headers)

    val resp = rest.postForEntity("/jobs/private-mood-taxonomy", req, Map::class.java)

    assertEquals(HttpStatus.BAD_REQUEST, resp.statusCode)
  }

  @Test
  fun privateMoodTaxonomyJobRejectsUnauthorizedLastFmLogin() {
    every { lastFmAuthenticationService.isAuthorized("victim", "attacker-token") } returns false
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID; lastFmToken=attacker-token")
    val req = HttpEntity(mapOf("lastFmLogin" to "victim"), headers)

    val resp = rest.postForEntity("/jobs/private-mood-taxonomy", req, Map::class.java)

    assertEquals(HttpStatus.UNAUTHORIZED, resp.statusCode)
    assertEquals("/auth/lastfm?lastFmLogin=victim", resp.headers.location.toString())
  }

  @Suppress("UNCHECKED_CAST")
  private fun getJobStatus(jobId: String): ResponseEntity<Map<String, Any>> {
    val headers = HttpHeaders().apply { set("X-Requested-With", "XMLHttpRequest") }
    headers.add(HttpHeaders.COOKIE, "clientId=$TEST_SESSION_ID")
    return rest.exchange(
      "/jobs/$jobId",
      HttpMethod.GET,
      HttpEntity<String>(headers),
      Map::class.java,
    ) as ResponseEntity<Map<String, Any>>
  }

  class Config {
    @Bean
    @Primary
    fun playlistService(taskScheduler: TaskScheduler): SpotifyTopPlaylistsService {
      val svc = mockk<SpotifyTopPlaylistsService>(relaxed = true)
      every { svc.updateYearlyPlaylists(any(), any(), any(), any(), any()) } returns emptyList()
      every { svc.updateForgottenObsessionsPlaylist(any(), any(), any(), any()) } returns
        ForgottenObsessionsPlaylistResult("playlist-1", 12, 12, 18)
      every { svc.updateTopPlaylists(any()) } returns emptyList()
      return svc
    }

    @Bean
    @Primary
    fun privateMoodTaxonomyService(): PrivateMoodTaxonomyService {
      val svc = mockk<PrivateMoodTaxonomyService>(relaxed = true)
      every { svc.updatePrivateMoodTaxonomyPlaylists(any(), any(), any(), any(), any()) } returns
        PrivateMoodTaxonomyResult(
          listOf(
            PrivateMoodPlaylistResult("Anchor", "Private Mood - Anchor", "anchor-id", 12, 20),
            PrivateMoodPlaylistResult("Happy", "Private Mood - Happy", "happy-id", 10, 16),
            PrivateMoodPlaylistResult("Sad", "Private Mood - Sad", "sad-id", 9, 15),
            PrivateMoodPlaylistResult("Surge", "Private Mood - Surge", "surge-id", 8, 14),
            PrivateMoodPlaylistResult(
              "Night Drift",
              "Private Mood - Night Drift",
              "night-id",
              6,
              9,
            ),
            PrivateMoodPlaylistResult("Frontier", "Private Mood - Frontier", "frontier-id", 15, 24),
          ),
        )
      return svc
    }

    @Bean
    @Primary
    fun lastFmAuthenticationService(): LastFmAuthenticationService {
      return mockk()
    }

    @Bean
    @Primary
    fun immediateTaskScheduler(): TaskScheduler {
      val scheduler = mockk<TaskScheduler>()
      every { scheduler.schedule(any<Runnable>(), any<Instant>()) } answers
        {
          firstArg<Runnable>().run()
          mockk(relaxed = true)
        }
      every {
        scheduler.scheduleWithFixedDelay(any<Runnable>(), any<Instant>(), any<Duration>())
      } returns mockk(relaxed = true)
      return scheduler
    }
  }
}
