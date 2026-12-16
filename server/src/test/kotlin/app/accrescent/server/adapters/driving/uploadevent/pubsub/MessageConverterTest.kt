// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent.pubsub

import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import com.google.pubsub.v1.PubsubMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MessageConverterTest {
    @Test
    fun `parseObjectFinalizeNotification returns error for missing eventType attribute`() {
        val message = VALID_MESSAGE.toBuilder().removeAttributes("eventType").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification returns error for eventType other than OBJECT_FINALIZE`() {
        val message = VALID_MESSAGE.toBuilder().putAttributes("eventType", "OBJECT_DELETE").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification returns error for missing bucketId attribute`() {
        val message = VALID_MESSAGE.toBuilder().removeAttributes("bucketId").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification returns error for missing objectId attribute`() {
        val message = VALID_MESSAGE.toBuilder().removeAttributes("objectId").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification returns error for missing objectGeneration attribute`() {
        val message = VALID_MESSAGE.toBuilder().removeAttributes("objectGeneration").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification returns error for non-Long objectGeneration`() {
        val message = VALID_MESSAGE.toBuilder().putAttributes("objectGeneration", "abc").build()

        val result = parseObjectFinalizeNotification(message)

        assertTrue(result.isLeft())
    }

    @Test
    fun `parseObjectFinalizeNotification correctly converts valid message`() {
        val expected = BlobVersion(BlobLocation(BlobService.GCS, "foo", "bar"), 123456)

        val result = parseObjectFinalizeNotification(VALID_MESSAGE).unwrap()

        assertEquals(expected, result)
    }

    private companion object {
        private val VALID_MESSAGE = PubsubMessage.newBuilder().putAllAttributes(
            mapOf(
                "eventType" to "OBJECT_FINALIZE",
                "bucketId" to "foo",
                "objectId" to "bar",
                "objectGeneration" to "123456",
            )
        )
            .build()
    }
}
