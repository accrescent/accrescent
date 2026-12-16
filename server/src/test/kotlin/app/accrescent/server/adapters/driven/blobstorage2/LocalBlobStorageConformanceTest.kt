// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.blobstorage2

import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.SystemTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageConformanceTest
import app.accrescent.server.httpPut

/**
 * [BlobStorage] conformance test suite for [LocalBlobStorage].
 */
class LocalBlobStorageConformanceTest : BlobStorageConformanceTest<LocalBlobStorage>() {
    override val bucketName = "bucket"

    override suspend fun <T> withBlobStorage(block: suspend (LocalBlobStorage) -> T): T {
        return LocalBlobStorage.start(DeterministicRandomSource(), SystemTimestampSource())
            .unwrap()
            .use { block(it) }
    }

    override suspend fun createObject(
        storage: LocalBlobStorage,
        location: BlobLocation,
        contents: Bytes,
    ): BlobVersion {
        val maxSizeBytes = NonNegativeLong.new(contents.copyToByteArray().size.toLong()).unwrap()
        (val uri, val headers) = storage.signUploadUri(location, maxSizeBytes).unwrap()
        httpPut(uri, contents, headers)

        // Skip the events of uploads the test made itself
        while (true) {
            val version = storage.uploadEvents.receive()
            if (version.location == location) {
                return version
            }
        }
    }
}
