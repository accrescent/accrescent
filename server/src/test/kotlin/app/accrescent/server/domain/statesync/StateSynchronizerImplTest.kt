// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.statesync

import app.accrescent.server.UNIX_EPOCH
import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.adapters.driven.datastore2.vertx.MemoryDataStore
import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.FixedTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.unwrap
import app.accrescent.server.core.unwrap2
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageResult
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.httpGet
import app.accrescent.server.httpPut
import arrow.core.left
import io.vertx.core.Vertx
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean

class StateSynchronizerImplTest {
    @Test
    suspend fun `deleteOrphanedObjects keeps object which is referenced in data store`() {
        withTestEnvironment { env ->
            val synchronizer =
                StateSynchronizerImpl(env.dataStore, env.blobStorage, PRIVATE_BUCKET_NAME)
            env.createIconUpload()
            env.createObject(DESTINATION)

            synchronizer.deleteOrphanedObjects()

            assertTrue(env.objectExists(DESTINATION))
        }
    }

    @Test
    suspend fun `deleteOrphanedObjects deletes object not referenced in data store`() {
        withTestEnvironment { env ->
            val synchronizer =
                StateSynchronizerImpl(env.dataStore, env.blobStorage, PRIVATE_BUCKET_NAME)
            env.createObject(DESTINATION)

            synchronizer.deleteOrphanedObjects()

            assertFalse(env.objectExists(DESTINATION))
        }
    }

    @Test
    suspend fun `deleteOrphanedObjects deletes other orphans after failed deletion`() {
        withTestEnvironment { env ->
            val synchronizer = StateSynchronizerImpl(
                dataStore = env.dataStore,
                blobStorage = FirstDeleteFailingBlobStorage(env.blobStorage),
                bucketName = PRIVATE_BUCKET_NAME,
            )
            val orphans = listOf(
                DESTINATION.copy(objectKey = "orphan1"),
                DESTINATION.copy(objectKey = "orphan2"),
            )
            orphans.forEach { env.createObject(it) }

            synchronizer.deleteOrphanedObjects()

            assertEquals(1, orphans.count { env.objectExists(it) })
        }
    }

    private companion object {
        private const val PRIVATE_BUCKET_NAME = "private"
        private val SOURCE = BlobLocation(BlobService.LOCAL, "uploads", "source1")
        private val DESTINATION =
            BlobLocation(BlobService.LOCAL, PRIVATE_BUCKET_NAME, "destination1")
        private val CONTENTS = Bytes("contents".encodeToByteArray())

        private val vertx = Vertx.vertx()

        @AfterAll
        @JvmStatic
        fun closeVertx() {
            vertx.close().await()
        }

        private suspend fun withTestEnvironment(block: suspend (TestEnvironment) -> Unit) {
            val dataStore = MemoryDataStore(vertx)
            try {
                dataStore.migrateToHead().unwrap()
                LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource())
                    .unwrap()
                    .use { blobStorage -> block(TestEnvironment(dataStore, blobStorage)) }
            } finally {
                dataStore.close().unwrap()
            }
        }
    }

    private class TestEnvironment(
        val dataStore: DataStore,
        val blobStorage: LocalBlobStorage,
    ) {
        suspend fun createIconUpload() {
            dataStore
                .runInTransaction { tx ->
                    tx
                        .createOrgWithOwner(
                            "org1",
                            "user1",
                            ExternalUserId.Github(1),
                            UNIX_EPOCH,
                        )
                        .bind()
                    tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                    tx
                        .createAppDraftIconUpload(
                            uploadId = "upload1",
                            appDraftId = "draft1",
                            source = SOURCE,
                            destinationBlobId = "blob1",
                            destination = DESTINATION,
                            createTime = UNIX_EPOCH,
                        )
                        .bind()
                }
                .unwrap2()
        }

        suspend fun createObject(location: BlobLocation) {
            val maxSizeBytes = NonNegativeLong.new(CONTENTS.copyToByteArray().size.toLong()).unwrap()
            (val uri, val headers) = blobStorage.signUploadUri(location, maxSizeBytes).unwrap()
            httpPut(uri, CONTENTS, headers)
        }

        suspend fun objectExists(location: BlobLocation): Boolean {
            val [status, _] = httpGet(blobStorage.signDownloadUri(location).unwrap())

            return status == HttpURLConnection.HTTP_OK
        }
    }

    /**
     * A [BlobStorage] which fails the first deletion and otherwise delegates to [delegate].
     *
     * @param delegate the blob storage to delegate to.
     */
    private class FirstDeleteFailingBlobStorage(
        private val delegate: BlobStorage,
    ) : BlobStorage by delegate {
        private val failed = AtomicBoolean()

        override suspend fun delete(version: BlobVersion): BlobStorageResult<Unit> {
            return if (failed.compareAndSet(false, true)) {
                BlobStorageError.Unavailable().left()
            } else {
                delegate.delete(version)
            }
        }
    }
}
