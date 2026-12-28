/*
 * MIT License
 *
 * Copyright (c) 2019 Andrzej Lis
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package com.lis.spotify

import com.lis.spotify.service.JobService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

@SpringBootApplication
@EnableScheduling
class Application {
  @Bean
  fun taskScheduler(): TaskScheduler =
    ThreadPoolTaskScheduler().apply {
      poolSize = 2
      setThreadNamePrefix("playlist-maintenance-")
      setRemoveOnCancelPolicy(true)
    }

  // Keep long-running jobs off the scheduler used by cleanup and automatic refresh.
  @Bean(defaultCandidate = false)
  fun playlistJobExecutor(
    @Value("\${jobs.worker-count:4}") workers: Int,
  ): ThreadPoolTaskExecutor {
    require(workers in 1..JobService.MAX_ACTIVE_JOBS) {
      "jobs.worker-count must be between 1 and ${JobService.MAX_ACTIVE_JOBS}"
    }
    return ThreadPoolTaskExecutor().apply {
      corePoolSize = workers
      maxPoolSize = workers
      // JobService counts both queued and running jobs against the same limit.
      setQueueCapacity(JobService.MAX_ACTIVE_JOBS)
      setThreadNamePrefix("playlist-job-")
    }
  }
}

fun main(args: Array<String>) {
  LoggerFactory.getLogger(Application::class.java).info("Starting application")
  runApplication<Application>(*args)
}
