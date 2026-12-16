// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.file

import app.accrescent.server.core.unwrap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable
import kotlin.io.path.isWritable
import kotlin.io.path.listDirectoryEntries

class TempFileFactoryTest {
    @Test
    suspend fun `withTempFile file path is direct child of factory directory`(
        @TempDir tempDir: Path,
    ) {
        val factory = TempFileFactory(tempDir)

        val parent = factory.withTempFile(Path::getParent).unwrap()

        assertEquals(tempDir, parent)
    }

    @Test
    suspend fun `withTempFile file is initially empty`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val size = factory.withTempFile(Path::fileSize).unwrap()

        assertEquals(0L, size)
    }

    @Test
    suspend fun `withTempFile file is readable`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val readable = factory.withTempFile(Path::isReadable).unwrap()

        assertTrue(readable)
    }

    @Test
    suspend fun `withTempFile file is writable`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val writable = factory.withTempFile(Path::isWritable).unwrap()

        assertTrue(writable)
    }

    @Test
    suspend fun `withTempFile file is not executable`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val executable = factory.withTempFile(Path::isExecutable).unwrap()

        assertFalse(executable)
    }

    @Test
    suspend fun `withTempFile returns value returned by block`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val result = factory.withTempFile { "value" }

        assertEquals("value", result.unwrap())
    }

    @Test
    suspend fun `withTempFile deletes file after block returns`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val path = factory.withTempFile { it }.unwrap()

        assertEquals(false, path.exists())
    }

    @Test
    suspend fun `withTempFile deletes file after block throws`(@TempDir tempDir: Path) {
        class TestException : Exception()

        val factory = TempFileFactory(tempDir)

        assertThrows<TestException> {
            factory.withTempFile { throw TestException() }.unwrap()
        }

        assertEquals(emptyList<Path>(), tempDir.listDirectoryEntries())
    }

    @Test
    suspend fun `withTempFile deletes file after calling coroutine is canceled`(
        @TempDir tempDir: Path,
    ) {
        val factory = TempFileFactory(tempDir)
        val created = CompletableDeferred<Path>()

        coroutineScope {
            val job = launch {
                factory
                    .withTempFile { path ->
                        created.complete(path)
                        awaitCancellation()
                    }
                    .unwrap()
            }
            created.await()
            job.cancel()
        }

        assertEquals(false, created.await().exists())
    }

    @Test
    suspend fun `withTempFile does not create file or run block when caller is already canceled`(
        @TempDir tempDir: Path,
    ) {
        val factory = TempFileFactory(tempDir)
        var blockRan = false

        coroutineScope {
            launch {
                cancel()
                factory.withTempFile { blockRan = true }.unwrap()
            }
        }

        assertEquals(false to emptyList<Path>(), blockRan to tempDir.listDirectoryEntries())
    }

    @Test
    suspend fun `withTempFile succeeds when block deletes file`(@TempDir tempDir: Path) {
        val factory = TempFileFactory(tempDir)

        val result = factory.withTempFile { it.deleteExisting() }

        assertTrue(result.isRight())
    }

    @Test
    suspend fun `withTempFile returns error when factory directory does not exist`(
        @TempDir tempDir: Path,
    ) {
        val factory = TempFileFactory(tempDir.resolve("nonexistent"))

        val result = factory.withTempFile {}

        assertTrue(result.isLeft())
    }
}
