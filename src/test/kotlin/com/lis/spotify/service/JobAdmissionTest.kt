package com.lis.spotify.service

import com.lis.spotify.domain.JobState
import com.lis.spotify.persistence.InMemoryJobStatusStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils

class JobAdmissionTest {
  private val start = Instant.parse("2026-04-08T10:00:00Z")
  private var now = start
  private val clock = mockk<Clock>().also { every { it.instant() } answers { now } }
  private val store = spyk(InMemoryJobStatusStore())
  private val playlists =
    mockk<SpotifyTopPlaylistsService>().also {
      every { it.updateYearlyPlaylists(any(), any(), any(), any(), any()) } returns emptyList()
    }
  private val executor =
    mockk<Executor>().also { worker ->
      every { worker.execute(any()) } answers { firstArg<Runnable>().run() }
    }
  private val jobs = JobService(playlists, mockk(), store, executor, clock)

  private fun runJob(client: String = "client") {
    val id = jobs.startYearlyJob(client, "listener")
    assertEquals(JobState.COMPLETED, jobs.getJobStatus(id, client)?.state)
  }

  @Test
  fun exactlyOneStartExpiresAtTheOneHourBoundary() {
    runJob()
    now = start.plusSeconds(60)
    repeat(9) { runJob() }
    now = start.plusSeconds(3599)
    assertThrows(JobLimitExceededException::class.java) { runJob() }
    now = start.plusSeconds(3600)
    runJob()
    assertThrows(JobLimitExceededException::class.java) { runJob() }
  }

  @Test
  fun rejectedSubmissionKeepsTheLastStartAvailableForRetry() {
    repeat(9) { runJob() }
    every { executor.execute(any()) } throws RejectedExecutionException("Workers stopping")
    assertThrows(RejectedExecutionException::class.java) { runJob() }
    every { executor.execute(any()) } answers { firstArg<Runnable>().run() }
    runJob()
    assertThrows(JobLimitExceededException::class.java) { runJob() }
  }

  @Test
  fun failedQueueWriteDoesNotConsumeAStart() {
    repeat(9) { runJob() }
    every { store.save(any()) } throws IllegalStateException("Status store unavailable")
    assertThrows(IllegalStateException::class.java) { runJob() }
    every { store.save(any()) } answers { callOriginal() }
    runJob()
    assertThrows(JobLimitExceededException::class.java) { runJob() }
  }

  @Test
  fun workThatFailsAfterStartingStillCounts() {
    repeat(9) { runJob() }
    every { playlists.updateYearlyPlaylists(any(), any(), any(), any(), any()) } throws
      IllegalStateException("Refresh failed")
    val id = jobs.startYearlyJob("client", "listener")
    assertEquals(JobState.FAILED, jobs.getJobStatus(id, "client")?.state)
    assertThrows(JobLimitExceededException::class.java) { runJob() }
  }

  @Test
  fun expiringTheStartOfALongJobDoesNotReleaseItsActiveSlot() {
    lateinit var pending: Runnable
    every { executor.execute(any()) } answers { pending = firstArg() }
    val id = jobs.startYearlyJob("client", "listener")
    now = start.plusSeconds(3601)
    jobs.cleanupExpiredJobs()
    assertThrows(JobLimitExceededException::class.java) { runJob() }
    pending.run()
    assertEquals(JobState.COMPLETED, jobs.getJobStatus(id, "client")?.state)
    every { executor.execute(any()) } answers { firstArg<Runnable>().run() }
    runJob()
  }

  @Test
  fun cleanupForgetsInactiveClientsAndPreservesCurrentStarts() {
    runJob("inactive")
    now = start.plusSeconds(60)
    repeat(10) { runJob("current") }
    now = start.plusSeconds(3601)
    jobs.cleanupExpiredJobs()
    val tracked = ReflectionTestUtils.getField(jobs, "clientStartTimes") as Map<*, *>
    assertEquals(setOf("current"), tracked.keys)
    assertThrows(JobLimitExceededException::class.java) { runJob("current") }
  }
}
