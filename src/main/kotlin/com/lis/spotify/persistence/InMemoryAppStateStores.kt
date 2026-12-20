package com.lis.spotify.persistence

import com.google.common.cache.CacheBuilder
import com.lis.spotify.MAX_RECENT_TRACKS_PAGES
import com.lis.spotify.MAX_SPOTIFY_SEARCHES
import com.lis.spotify.logging.asSafeClientIdForLogs
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory

class InMemoryJobStatusStore : JobStatusStore {
  private val logger = LoggerFactory.getLogger(InMemoryJobStatusStore::class.java)
  private val jobs = ConcurrentHashMap<String, StoredJobStatus>()

  override fun save(job: StoredJobStatus): StoredJobStatus {
    jobs[job.jobId] = job
    logger.debug("Saved in-memory job {}", job.jobId)
    return job
  }

  override fun findById(jobId: String): StoredJobStatus? {
    return jobs[jobId]
  }

  override fun deleteExpired(now: Instant): Int {
    var removed = 0
    for (entry in jobs.entries) {
      if (!entry.value.expiresAt.isAfter(now)) {
        // Remove only if the value is still the same expired snapshot; a concurrent save() that
        // refreshed this job to a later expiry must not be deleted.
        if (jobs.remove(entry.key, entry.value)) {
          removed++
        }
      }
    }
    return removed
  }

  fun clear() {
    jobs.clear()
  }
}

class InMemorySpotifyTokenStore : SpotifyTokenStore {
  private val logger = LoggerFactory.getLogger(InMemorySpotifyTokenStore::class.java)
  private val tokens = ConcurrentHashMap<String, StoredSpotifyAuthToken>()

  override fun save(token: StoredSpotifyAuthToken): StoredSpotifyAuthToken {
    tokens[token.clientId] = token
    logger.debug("Saved in-memory Spotify token {}", token.clientId.asSafeClientIdForLogs())
    return token
  }

  override fun findByClientId(clientId: String): StoredSpotifyAuthToken? {
    return tokens[clientId]
  }

  override fun deleteByClientId(clientId: String) {
    tokens.remove(clientId)
  }

  fun clear() {
    tokens.clear()
  }
}

class InMemoryLastFmSessionStore : LastFmSessionStore {
  private val logger = LoggerFactory.getLogger(InMemoryLastFmSessionStore::class.java)
  private val sessions = ConcurrentHashMap<String, StoredLastFmSession>()

  override fun save(session: StoredLastFmSession): StoredLastFmSession {
    sessions[session.login] = session
    logger.debug("Saved in-memory Last.fm session {}", session.login)
    return session
  }

  override fun findByLogin(login: String): StoredLastFmSession? {
    return sessions[login]
  }

  override fun findBySessionKey(sessionKey: String): StoredLastFmSession? {
    return sessions.values.firstOrNull {
      com.lis.spotify.config.WebSecurity.secretsEqual(it.sessionKey, sessionKey)
    }
  }

  fun clear() {
    sessions.clear()
  }
}

class InMemoryRefreshStateStore : RefreshStateStore {
  private val logger = LoggerFactory.getLogger(InMemoryRefreshStateStore::class.java)
  private val state = AtomicReference<StoredRefreshState?>()

  override fun saveTopPlaylists(state: StoredRefreshState): StoredRefreshState {
    this.state.set(state)
    logger.debug("Saved in-memory top playlists refresh state")
    return state
  }

  override fun getTopPlaylists(): StoredRefreshState? {
    return state.get()
  }

  fun clear() {
    state.set(null)
  }
}

class InMemorySpotifySearchCacheStore : SpotifySearchCacheStore {
  private val logger = LoggerFactory.getLogger(InMemorySpotifySearchCacheStore::class.java)
  private val entries =
    CacheBuilder.newBuilder()
      .maximumSize(MAX_SPOTIFY_SEARCHES)
      .build<String, StoredSpotifySearchCacheEntry>()
      .asMap()

  override fun save(entry: StoredSpotifySearchCacheEntry): StoredSpotifySearchCacheEntry {
    entries[entry.cacheKey] = entry
    logger.debug("Saved in-memory Spotify search cache {}", entry.cacheKey)
    return entry
  }

  override fun findByKey(cacheKey: String): StoredSpotifySearchCacheEntry? {
    return entries[cacheKey]
  }

  fun clear() {
    entries.clear()
  }
}

class InMemoryLastFmRecentTracksCacheStore : LastFmRecentTracksCacheStore {
  private val logger = LoggerFactory.getLogger(InMemoryLastFmRecentTracksCacheStore::class.java)
  private val pages =
    CacheBuilder.newBuilder()
      .maximumSize(MAX_RECENT_TRACKS_PAGES)
      .build<String, StoredLastFmRecentTracksPage>()
      .asMap()

  override fun save(page: StoredLastFmRecentTracksPage): StoredLastFmRecentTracksPage {
    pages[page.cacheKey] = page
    logger.debug("Saved in-memory Last.fm recent-tracks cache {}", page.cacheKey)
    return page
  }

  override fun findByKey(cacheKey: String): StoredLastFmRecentTracksPage? {
    return pages[cacheKey]
  }

  fun clear() {
    pages.clear()
  }
}
