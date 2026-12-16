// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.blobstorage2

import app.accrescent.server.IntegrationTest
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageConformanceTest
import app.accrescent.server.integrationTestProperty
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll

/**
 * [BlobStorage] conformance test suite for [GcsBlobStorage].
 *
 * These tests authenticate to Google Cloud via application default credentials, which must
 * authenticate as a service account. They require the following integration test properties:
 *
 * - `gcs.bucket`: the name of the bucket to be used for testing. The service account must have
 * read/write access to all objects in the bucket. It should have a lifecycle rule deleting old
 * objects to ensure it doesn't accumulate them from test runs.
 */
@IntegrationTest
class GcsBlobStorageConformanceTest : BlobStorageConformanceTest<GcsBlobStorage>() {
    override val bucketName = integrationTestProperty("gcs.bucket")

    override suspend fun <T> withBlobStorage(block: suspend (GcsBlobStorage) -> T): T {
        return block(storage)
    }

    override suspend fun createObject(
        storage: GcsBlobStorage,
        location: BlobLocation,
        contents: Bytes,
    ): BlobVersion {
        val blob = runOnVirtualThread {
            client.value.create(
                BlobInfo.newBuilder(location.bucketName, location.objectKey).build(),
                contents.copyToByteArray(),
                Storage.BlobTargetOption.doesNotExist(),
            )
        }

        return BlobVersion(location, blob.generation)
    }

    private companion object {
        // Shared by all tests so that each test doesn't re-authenticate and open new connections
        private lateinit var storage: GcsBlobStorage
        private val client = lazy { StorageOptions.getDefaultInstance().service }

        @BeforeAll
        @JvmStatic
        fun createStorage() {
            storage = runBlocking { GcsBlobStorage.new().unwrap() }
        }

        @AfterAll
        @JvmStatic
        fun closeClients() {
            storage.close()
            if (client.isInitialized()) {
                client.value.close()
            }
        }
    }
}
