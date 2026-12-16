// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent.pubsub

import app.accrescent.server.core.Error
import app.accrescent.server.core.causedBy
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import arrow.core.Either
import arrow.core.raise.context.either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.ensureNotNull
import arrow.core.raise.context.raise
import com.google.pubsub.v1.PubsubMessage

// Sourced from https://docs.cloud.google.com/storage/docs/pubsub-notifications#attributes
private const val BUCKET_ID_ATTRIBUTE = "bucketId"
private const val EVENT_TYPE_ATTRIBUTE = "eventType"
private const val OBJECT_FINALIZE_EVENT_TYPE = "OBJECT_FINALIZE"
private const val OBJECT_GENERATION_ATTRIBUTE = "objectGeneration"
private const val OBJECT_ID_ATTRIBUTE = "objectId"

/**
 * Parses a Cloud Storage `OBJECT_FINALIZE` notification into a [BlobVersion].
 *
 * @param message the [Pub/Sub notification](https://docs.cloud.google.com/storage/docs/pubsub-notifications)
 * to parse.
 */
fun parseObjectFinalizeNotification(
    message: PubsubMessage,
): Either<NotificationParseError, BlobVersion> = either {
    val eventType = ensureNotNull(message.attributesMap[EVENT_TYPE_ATTRIBUTE]) {
        NotificationParseError().causedBy(MissingAttributeError(EVENT_TYPE_ATTRIBUTE))
    }
    ensure(eventType == OBJECT_FINALIZE_EVENT_TYPE) {
        NotificationParseError().causedBy(
            IncorrectAttributeValueError(
                name = EVENT_TYPE_ATTRIBUTE,
                expectedValue = OBJECT_FINALIZE_EVENT_TYPE,
                actualValue = eventType,
            )
        )
    }

    val bucketName = ensureNotNull(message.attributesMap[BUCKET_ID_ATTRIBUTE]) {
        NotificationParseError().causedBy(MissingAttributeError(BUCKET_ID_ATTRIBUTE))
    }
    val objectKey = ensureNotNull(message.attributesMap[OBJECT_ID_ATTRIBUTE]) {
        NotificationParseError().causedBy(MissingAttributeError(OBJECT_ID_ATTRIBUTE))
    }
    val generation = ensureNotNull(message.attributesMap[OBJECT_GENERATION_ATTRIBUTE]) {
        NotificationParseError().causedBy(MissingAttributeError(OBJECT_GENERATION_ATTRIBUTE))
    }
        .let { generation ->
            generation.toLongOrNull() ?: raise(
                NotificationParseError().causedBy(
                    InvalidAttributeValueError(OBJECT_GENERATION_ATTRIBUTE, generation)
                )
            )
        }

    BlobVersion(BlobLocation(BlobService.GCS, bucketName, objectKey), generation)
}

/**
 * An error occurred parsing a Pub/Sub message.
 */
class NotificationParseError : Error() {
    override val message = "parsing Pub/Sub message failed"
}

private class MissingAttributeError(attribute: String) : Error() {
    override val message = "message attribute \"$attribute\" is required but missing"
}

private class IncorrectAttributeValueError(
    name: String,
    expectedValue: String,
    actualValue: String,
) : Error() {
    override val message = "expected attribute \"$name\" to be \"$expectedValue\", but it was " +
            "\"$actualValue\""
}

private class InvalidAttributeValueError(name: String, value: String) : Error() {
    override val message = "\"$value\" is not a valid value for attribute \"$name\""
}
