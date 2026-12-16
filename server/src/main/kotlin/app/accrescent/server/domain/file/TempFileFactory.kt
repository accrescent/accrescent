// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.file

import app.accrescent.server.core.Error
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * A factory for temporary files on the local filesystem.
 *
 * @param directory the directory to create temporary files in.
 */
class TempFileFactory(private val directory: Path) {
    /**
     * Runs a lambda with a new, empty, temporary file.
     *
     * The created file permits reading and writing by its owner. It is deleted when [block] returns
     * or throws. If the calling coroutine is already canceled when this method is called, no file
     * is created and [block] doesn't run.
     *
     * @param block the lambda to run with the path of the temporary file.
     * @return the value returned by [block], or [TempFileError] if the file couldn't be created or
     * deleted.
     */
    suspend fun <T> withTempFile(block: suspend (Path) -> T): Either<TempFileError, T> {
        // Don't create a file if the caller is canceled
        currentCoroutineContext().ensureActive()

        val path = try {
            runNonCancellableOnVirtualThread { Files.createTempFile(directory, null, null) }
        } catch (e: IOException) {
            return TempFileError().causedBy(ThrowableError(e)).left()
        }

        val result = try {
            block(path)
        } catch (t: Throwable) {
            try {
                runNonCancellableOnVirtualThread { Files.deleteIfExists(path) }
            } catch (deleteException: IOException) {
                t.addSuppressed(deleteException)
            }
            throw t
        }

        return try {
            runNonCancellableOnVirtualThread { Files.deleteIfExists(path) }
            result.right()
        } catch (e: IOException) {
            TempFileError().causedBy(ThrowableError(e)).left()
        }
    }
}

/**
 * An error which can occur when creating or deleting a temporary file.
 */
class TempFileError : Error() {
    override val message = "failed to create or delete temporary file"
}

private suspend fun <T> runNonCancellableOnVirtualThread(block: () -> T): T {
    return withContext(NonCancellable) { runOnVirtualThread(block) }
}
