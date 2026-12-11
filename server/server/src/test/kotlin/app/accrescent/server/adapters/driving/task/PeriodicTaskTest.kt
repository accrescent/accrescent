// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.task

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class PeriodicTaskTest {
    @Test
    fun `start runs task immediately`() {
        val dispatcher = StandardTestDispatcher()
        var runs = 0
        PeriodicTask.start(dispatcher, PERIOD) { runs++ }

        dispatcher.scheduler.runCurrent()

        assertEquals(1, runs)
    }

    @Test
    fun `waits period after run finishes before starting next run`() {
        val dispatcher = StandardTestDispatcher()
        val start = dispatcher.scheduler.timeSource.markNow()
        val runStartTimes = mutableListOf<Duration>()
        PeriodicTask.start(dispatcher, PERIOD) {
            runStartTimes += start.elapsedNow()
            delay(RUN_DURATION)
        }

        dispatcher.scheduler.advanceTimeBy(RUN_DURATION + PERIOD)
        dispatcher.scheduler.runCurrent()

        assertEquals(listOf(Duration.ZERO, RUN_DURATION + PERIOD), runStartTimes)
    }

    @Test
    suspend fun `stop cancels run in progress`() = coroutineScope {
        val dispatcher = StandardTestDispatcher()
        var canceled = false
        val periodicTask = PeriodicTask.start(dispatcher, PERIOD) {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                canceled = true
                throw e
            }
        }
        dispatcher.scheduler.runCurrent()

        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { periodicTask.stop() }
        dispatcher.scheduler.runCurrent()
        stopping.join()

        assertTrue(canceled)
    }

    private companion object {
        private val PERIOD = 1.hours
        private val RUN_DURATION = 5.minutes
    }
}
