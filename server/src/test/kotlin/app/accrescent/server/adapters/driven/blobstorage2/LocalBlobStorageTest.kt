// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.blobstorage2

import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.FixedTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.httpPut
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalBlobStorageTest {
    @Test
    suspend fun `upload via signed upload URI publishes upload event`() {
        LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource())
            .unwrap()
            .use { storage ->
                (val uri, val headers) = storage.signUploadUri(LOCATION, MAX_SIZE_BYTES).unwrap()
                httpPut(uri, CONTENTS, headers)

                val event = storage.uploadEvents.receive()

                assertEquals(LOCATION, event.location)
            }
    }

    @Test
    suspend fun `rejected upload via signed upload URI does not publish upload event`() {
        LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource())
            .unwrap()
            .use { storage ->
                val uploadUri = storage.signUploadUri(LOCATION, MAX_SIZE_BYTES).unwrap()
                httpPut(uploadUri.uri, CONTENTS)

                // Events are published before the upload's response is sent, so any event for the
                // upload would already be available
                val event = storage.uploadEvents.tryReceive()

                assertTrue(event.isFailure)
            }
    }

    private companion object {
        private val LOCATION = BlobLocation(BlobService.LOCAL, "bucket", "object")
        private val MAX_SIZE_BYTES = NonNegativeLong.new(100).unwrap()
        private val CONTENTS = Bytes("contents".encodeToByteArray())
    }
}
