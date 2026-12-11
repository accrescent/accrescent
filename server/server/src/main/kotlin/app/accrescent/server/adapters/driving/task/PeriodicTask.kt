// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.task

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * A task which runs periodically in the background.
 */
class PeriodicTask private constructor(dispatcher: CoroutineDispatcher) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + dispatcher)

    companion object {
        /**
         * Starts running a task periodically in the background.
         *
         * The first run begins immediately. Each subsequent run begins after the previous run
         * completes and [period] passes, so runs never overlap.
         *
         * @param dispatcher the dispatcher to run the task on.
         * @param period the time to wait between when one run completes and the next run begins.
         * @param task the task to run.
         * @return the running task.
         */
        fun start(
            dispatcher: CoroutineDispatcher,
            period: Duration,
            task: suspend () -> Unit,
        ): PeriodicTask {
            val scheduler = PeriodicTask(dispatcher)
            scheduler.scope.launch {
                while (true) {
                    task()
                    delay(period)
                }
            }

            return scheduler
        }
    }

    /**
     * Stops running the periodic task, suspending until any run in progress has finished.
     *
     * Any run in progress is canceled, and no future runs will be scheduled.
     */
    suspend fun stop() {
        job.cancelAndJoin()
    }
}
