package com.lis.spotify.controller

import com.lis.spotify.AppEnvironment.Spotify
import com.lis.spotify.config.WebSecurity
import com.lis.spotify.domain.AuthToken
import com.lis.spotify.domain.User
import com.lis.spotify.logging.asSafeClientIdForLogs
import com.lis.spotify.service.SpotifyAuthenticationService
import com.lis.spotify.service.withDefaultTimeouts
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.security.SecureRandom
import java.util.Base64
import org.slf4j.LoggerFactory
import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Controller
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.client.exchange
import org.springframework.web.client.postForObject
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import org.springframework.web.util.UriComponentsBuilder

@Controller
class SpotifyAuthenticationController(
  private val spotifyAuthenticationService: SpotifyAuthenticationService,
  private val restTemplateBuilder: RestTemplateBuilder,
) {

  private fun callbackUrl(): String = Spotify.CALLBACK_URL

  fun getCurrentUserId(token: AuthToken): String? {
    logger.debug("Attempting to retrieve current user ID using provided AuthToken.")
    return try {
      val response =
        restTemplateBuilder
          .withDefaultTimeouts()
          .build()
          .exchange<User>(
            Spotify.USER_INFO_URL,
            HttpMethod.GET,
            HttpEntity(null, spotifyAuthenticationService.getHeaders(token)),
          )
      logger.info("Successfully retrieved user info from Spotify.")
      response.body?.id
    } catch (ex: Exception) {
      logger.error("Failed to retrieve current user ID from Spotify API.", ex)
      null
    }
  }

  private fun isSecureRequest(request: HttpServletRequest): Boolean {
    return WebSecurity.secureCookies(request)
  }

  private fun createCookie(
    name: String,
    value: String,
    request: HttpServletRequest,
    maxAgeSeconds: Int? = null,
  ): Cookie {
    return Cookie(name, value).apply {
      path = "/"
      isHttpOnly = true
      secure = isSecureRequest(request)
      setAttribute("SameSite", "Lax")
      maxAgeSeconds?.let { maxAge = it }
    }
  }

  private fun clearCookie(name: String, request: HttpServletRequest): Cookie {
    return createCookie(name, "", request).apply { maxAge = 0 }
  }

  private fun getCookieValue(request: HttpServletRequest, name: String): String? {
    return request.cookies
      .orEmpty()
      .firstOrNull { it.name == name }
      ?.value
      ?.takeIf { it.isNotBlank() }
  }

  private fun createState(): String {
    val bytes = ByteArray(24)
    stateRandom.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  @GetMapping(Spotify.CALLBACK_PATH)
  fun callback(
    request: HttpServletRequest,
    @RequestParam(required = false) code: String?,
    @RequestParam(required = false) state: String?,
    response: HttpServletResponse,
    @RequestParam(required = false) error: String? = null,
  ): String {
    logger.debug("callback with codePresent={}", !code.isNullOrBlank())
    logger.info("Received callback from Spotify")

    val expectedState = getCookieValue(request, SPOTIFY_AUTH_STATE_COOKIE)
    if (
      expectedState.isNullOrBlank() ||
        state.isNullOrBlank() ||
        !WebSecurity.secretsEqual(expectedState, state)
    ) {
      logger.warn(
        "Rejecting Spotify callback because OAuth state validation failed. expectedPresent={} actualPresent={}",
        !expectedState.isNullOrBlank(),
        !state.isNullOrBlank(),
      )
      response.addCookie(clearCookie(SPOTIFY_AUTH_STATE_COOKIE, request))
      return "redirect:/?auth=invalid-state"
    }
    response.addCookie(clearCookie(SPOTIFY_AUTH_STATE_COOKIE, request))

    if (!error.isNullOrBlank()) return "redirect:/?auth=denied"
    if (code.isNullOrBlank()) return "redirect:/?auth=failed"

    val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_FORM_URLENCODED }
    val body =
      LinkedMultiValueMap<String, String>().apply {
        add("grant_type", "authorization_code")
        add("code", code)
        add("redirect_uri", callbackUrl())
      }
    val entity = HttpEntity(body, headers)

    return try {
      val authToken =
        restTemplateBuilder
          .withDefaultTimeouts()
          .basicAuthentication(Spotify.CLIENT_ID, Spotify.CLIENT_SECRET)
          .build()
          .postForObject<AuthToken>(Spotify.TOKEN_URL, entity) ?: return "redirect:/?auth=failed"
      logger.debug("Received AuthToken from Spotify (access token redacted).")
      val spotifyUserId = getCurrentUserId(authToken)
      if (spotifyUserId != null) {
        val sessionId = spotifyAuthenticationService.createSessionId()
        authToken.clientId = sessionId
        spotifyAuthenticationService.setAuthToken(authToken)
        response.addCookie(createCookie("clientId", sessionId, request))
        logger.info("Successfully set auth token for Spotify user: {}", spotifyUserId)
        "redirect:/"
      } else {
        // No session was established (e.g. the /v1/me lookup failed), so surface an error instead
        // of redirecting to the app as if the user were authenticated.
        logger.warn("Could not retrieve client ID. Auth token not stored.")
        "redirect:/?auth=failed"
      }
    } catch (ex: Exception) {
      logger.error("Error occurred while handling Spotify callback.", ex)
      "redirect:/?auth=failed"
    }
  }

  @GetMapping("/auth/spotify")
  fun authorize(
    request: HttpServletRequest,
    attributes: RedirectAttributes,
    response: HttpServletResponse,
    @CookieValue("clientId", defaultValue = "") clientId: String,
  ): String {
    logger.debug("authorize with clientId {}", clientId.asSafeClientIdForLogs())
    logger.info(
      "Authorize endpoint called. Current clientId from cookie: {}",
      clientId.asSafeClientIdForLogs(),
    )
    val configured = runCatching {
      Spotify.CLIENT_ID.isNotBlank() &&
        Spotify.CLIENT_SECRET.isNotBlank() &&
        callbackUrl().isNotBlank()
    }
      .getOrDefault(false)
    if (!configured) return "redirect:/?auth=configuration"
    val state = createState()
    response.addCookie(
      createCookie(SPOTIFY_AUTH_STATE_COOKIE, state, request, AUTH_STATE_COOKIE_MAX_AGE_SECONDS),
    )
    val builder =
      UriComponentsBuilder.fromUriString(Spotify.AUTH_URL)
        .queryParam("response_type", "code")
        .queryParam("client_id", Spotify.CLIENT_ID)
        .queryParam("scope", Spotify.SCOPES)
        .queryParam("redirect_uri", callbackUrl())
        .queryParam("state", state)
    logger.debug("Redirecting user to Spotify authorization URL.")
    return "redirect:" + builder.toUriString()
  }

  companion object {
    private const val SPOTIFY_AUTH_STATE_COOKIE = "spotifyAuthState"
    private const val AUTH_STATE_COOKIE_MAX_AGE_SECONDS = 300
    private val stateRandom = SecureRandom()
    private val logger = LoggerFactory.getLogger(SpotifyAuthenticationController::class.java)
  }
}
