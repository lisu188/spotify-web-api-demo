package com.lis.spotify

import com.google.common.base.Ticker
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LookupCachesTest {
  @Test
  fun readsDoNotExtendTheConfiguredLifetime() {
    var elapsed = Duration.ZERO
    val ticker =
      object : Ticker() {
        override fun read(): Long = elapsed.toNanos()
      }
    val cache = boundedCache<String, String>(2, Duration.ofHours(3), ticker)
    cache.put("song", "cached")

    elapsed = Duration.ofHours(2)
    assertEquals("cached", cache.getIfPresent("song"))
    elapsed = Duration.ofHours(3)
    assertNull(cache.getIfPresent("song"))
  }

  @Test
  fun entriesAreEvictedEvenBeforeExpiryWhenTheCacheIsFull() {
    val cache = boundedCache<String, String>(2, Duration.ofDays(7))
    cache.put("first", "a")
    cache.put("second", "b")
    cache.put("third", "c")

    assertEquals(2L, cache.size())
    assertNull(cache.getIfPresent("first"))
    assertEquals("c", cache.getIfPresent("third"))
  }
}
