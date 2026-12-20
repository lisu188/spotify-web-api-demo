package com.lis.spotify

import com.google.common.base.Ticker
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.time.Duration

// Keep the in-memory backing stores bounded too. A recent-tracks page holds up to 200 songs.
internal const val MAX_RECENT_TRACKS_PAGES = 512L
internal const val MAX_SPOTIFY_SEARCHES = 6_000L

internal fun <K : Any, V : Any> boundedCache(
  maxEntries: Long,
  ttl: Duration,
  ticker: Ticker = Ticker.systemTicker(),
): Cache<K, V> =
  CacheBuilder.newBuilder().maximumSize(maxEntries).expireAfterWrite(ttl).ticker(ticker).build()
