package com.lis.spotify.integration

import com.lis.spotify.domain.JobState
import com.lis.spotify.service.JobService
import com.lis.spotify.service.SpotifyTopPlaylistsService
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.scheduling.TaskScheduler
import org.springframework.test.annotation.DirtiesContext

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = ["jobs.worker-count=4"])
@Import(PlaylistSchedulingIT.Config::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PlaylistSchedulingIT
@Autowired
constructor(
  private val jobs: JobService,
  private val playlists: SpotifyTopPlaylistsService,
  private val scheduler: TaskScheduler,
) {
  @Test
  fun maintenanceCanRunWhileAllPlaylistWorkersAreBusy() {
    val started = CountDownLatch(4)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(5)
    val maintenance = CountDownLatch(1)
    every { playlists.updateYearlyPlaylists(any(), any(), any(), any(), any()) } answers
      {
        started.countDown()
        try {
          check(release.await(30, TimeUnit.SECONDS))
          emptyList()
        } finally {
          finished.countDown()
        }
      }

    try {
      repeat(4) { jobs.startYearlyJob("client-$it", "listener") }
      assertTrue(started.await(10, TimeUnit.SECONDS), "Expected all four playlist workers to start")
      val queued = jobs.startYearlyJob("next-client", "listener")
      assertEquals(JobState.QUEUED, jobs.getJobStatus(queued, "next-client")?.state)
      scheduler.schedule({ maintenance.countDown() }, Instant.now())
      assertTrue(
        maintenance.await(3, TimeUnit.SECONDS),
        "Playlist jobs blocked scheduled maintenance",
      )
    } finally {
      release.countDown()
    }
    assertTrue(
      finished.await(10, TimeUnit.SECONDS),
      "Queued work must resume after a worker is free",
    )
  }

  class Config {
    @Bean @Primary fun playlists(): SpotifyTopPlaylistsService = mockk()
  }
}
