// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.statesync

/**
 * Synchronizes application state which lives in separate systems.
 *
 * Some state, such as blob references in the database and their corresponding objects in object
 * storage, cannot be written atomically, so the server writes them independently and relies on
 * synchronization to eventually eliminate any discrepancies which arise. This is the
 * [sync job approach](https://authzed.com/blog/the-dual-write-problem-in-spicedb-a-deep-dive-from-google-and-canva-experience#approach-1-cron-sync-jobs-googles-solution)
 * to the dual-write problem.
 *
 * As a result of this design, our dual-write application code can remain relatively simple since it
 * doesn't need to handle complete atomicity and discrepancy resolution itself.
 */
interface StateSynchronizer {
    /**
     * Deletes all orphaned objects in object storage.
     *
     * An object is considered orphaned if there is no reference to it in the database. It is safe
     * to call this method concurrently, and it should be run periodically so that orphaned objects
     * are eventually cleaned up and do not accumulate indefinitely.
     *
     * Any errors encountered are logged. If deleting an orphaned object fails, this function will
     * continue its work with other objects and re-attempt to delete the orphaned object when it is
     * called again.
     */
    suspend fun deleteOrphanedObjects()
}
