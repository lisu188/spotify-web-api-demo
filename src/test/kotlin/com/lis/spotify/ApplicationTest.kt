package com.lis.spotify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

class ApplicationTest {
  @Test
  fun taskSchedulerReturnsThreadPoolScheduler() {
    val scheduler = Application().taskScheduler()
    assertTrue(scheduler is ThreadPoolTaskScheduler)
  }

  @Test
  fun playlistWorkerCountIsBoundedByJobAdmission() {
    val application = Application()
    val workers = application.playlistJobExecutor(3)
    assertEquals(3, workers.corePoolSize)
    assertEquals(3, workers.maxPoolSize)
    assertEquals(25, workers.queueCapacity)
    assertThrows(IllegalArgumentException::class.java) { application.playlistJobExecutor(0) }
    assertThrows(IllegalArgumentException::class.java) { application.playlistJobExecutor(26) }
  }
}
