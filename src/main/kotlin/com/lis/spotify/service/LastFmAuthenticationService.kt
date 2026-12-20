package com.lis.spotify.service

import com.lis.spotify.AppEnvironment.LastFm
import com.lis.spotify.config.WebSecurity
import com.lis.spotify.persistence.LastFmSessionStore
import com.lis.spotify.persistence.StoredLastFmSession
import java.math.BigInteger
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.util.UriComponentsBuilder

/**
 * LastFmAuthenticationService handles building the Last.fm authorization URL and exchanging an
 * authentication token for a session key using the auth.getSession API.
 *
 * It computes the required MD5 API signature by concatenating parameters in order, appending the
 * secret, and then generating an MD5 hash.
 */
@Service
class LastFmAuthenticationService(
  private val lastFmSessionStore: LastFmSessionStore,
  restTemplateBuilder: RestTemplateBuilder = RestTemplateBuilder(),
) {

  private val restTemplate = restTemplateBuilder.withDefaultTimeouts().build()
  private val logger = LoggerFactory.getLogger(LastFmAuthenticationService::class.java)
  private val clock: Clock = Clock.systemUTC()
  private val sessionCache = ConcurrentHashMap<String, String>()

  fun setSession(login: String, sessionKey: String) {
    val now = Instant.now(clock)
    sessionCache[login] = sessionKey
    lastFmSessionStore.save(
      StoredLastFmSession(login = login, sessionKey = sessionKey, updatedAt = now),
    )
    logger.info("Stored session for {}", login)
  }

  fun getSessionKey(login: String): String? {
    val cached = sessionCache[login]
    if (cached != null) {
      return cached
    }

    val storedSession = lastFmSessionStore.findByLogin(login)?.sessionKey
    if (storedSession != null) {
      sessionCache[login] = storedSession
    }
    return storedSession
  }

  fun isAuthorized(sessionKey: String): Boolean {
    if (sessionKey.isEmpty()) {
      return false
    }
    if (sessionCache.values.any { WebSecurity.secretsEqual(it, sessionKey) }) {
      return true
    }
    val storedSession = lastFmSessionStore.findBySessionKey(sessionKey) ?: return false
    sessionCache[storedSession.login] = storedSession.sessionKey
    return true
  }

  fun isAuthorized(login: String, sessionKey: String): Boolean {
    if (login.isEmpty() || sessionKey.isEmpty()) {
      return false
    }
    return WebSecurity.secretsEqual(getSessionKey(login), sessionKey)
  }

  /**
   * Constructs the URL that the user will be redirected to in order to grant access.
   *
   * Format: https://www.last.fm/api/auth/?api_key=xxx&cb=<redirectUri>
   */
  fun getAuthorizationUrl(state: String? = null): String {
    logger.debug("getAuthorizationUrl() called")
    val callbackUrl =
      UriComponentsBuilder.fromUriString(LastFm.CALLBACK_URL)
        .apply { state?.takeIf { it.isNotBlank() }?.let { queryParam("state", it) } }
        .build()
        .toUriString()
    return UriComponentsBuilder.fromUriString(LastFm.AUTHORIZE_URL)
      .queryParam("api_key", LastFm.API_KEY)
      .queryParam("cb", "{cb}")
      .encode()
      .buildAndExpand(callbackUrl)
      .toUriString()
  }

  /**
   * Exchanges the provided authentication token for a session by invoking Last.fm's auth.getSession
   * API.
   *
   * The request includes:
   * - api_key: Your API key.
   * - token: The authentication token.
   * - api_sig: An MD5 hash computed from the sorted parameters and the shared secret.
   * - format: json
   *
   * @param token The authentication token received at your callback.
   * @return A map containing session data if successful; otherwise, null.
   */
  fun getSession(token: String): Map<String, Any>? {
    logger.debug("getSession called with tokenPresent={}", token.isNotBlank())
    val method = "auth.getSession"
    // Create signature string:
    // "api_keyYOUR_API_KEYmethodauth.getSessiontokenYOUR_TOKENYOUR_API_SECRET"
    val signatureString =
      "api_key${LastFm.API_KEY}" + "method$method" + "token$token" + LastFm.API_SECRET
    val apiSig = md5(signatureString)

    val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_FORM_URLENCODED }

    val body: MultiValueMap<String, String> =
      LinkedMultiValueMap<String, String>().apply {
        add("method", method)
        add("api_key", LastFm.API_KEY)
        add("token", token)
        add("api_sig", apiSig)
        add("format", "json")
      }

    val request = HttpEntity<MultiValueMap<String, String>>(body, headers)

    return try {
      val response = restTemplate.postForEntity(LastFm.API_URL, request, Map::class.java)
      logger.debug("getSession received status {}", response.statusCode)
      val body = response.body as? Map<String, Any>
      val session = body?.get("session") as? Map<*, *>
      val name = session?.get("name") as? String
      val key = session?.get("key") as? String
      if (!name.isNullOrEmpty() && !key.isNullOrEmpty()) {
        setSession(name, key)
        logger.info("Retrieved session for {}", name)
      }
      body
    } catch (ex: Exception) {
      logger.error("Error getting Last.fm session", ex)
      null
    }
  }

  /**
   * Computes the MD5 hash of the input string.
   *
   * @param input The string to hash.
   * @return A 32-character hexadecimal MD5 hash.
   */
  private fun md5(input: String): String {
    val md = MessageDigest.getInstance("MD5")
    val digest = md.digest(input.toByteArray(Charsets.UTF_8))
    val bigInt = BigInteger(1, digest)
    return bigInt.toString(16).padStart(32, '0')
  }
}
