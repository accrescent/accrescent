// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.uploadevent

import app.accrescent.server.domain.blob.BlobVersion
import arrow.core.Either

/**
 * Handler for file upload events.
 *
 * Events may be delivered more than once, out of order, and to multiple receivers concurrently, so
 * processing received events is idempotent, and events which are no longer relevant are ignored.
 */
interface UploadEventProcessor {
    /**
     * Processes an event indicating that an app draft icon was uploaded.
     *
     * Success means the event has been handled and needn't be delivered again. An error means the
     * event couldn't be handled and should be delivered again later.
     *
     * @param version the version of the object which was uploaded.
     */
    suspend fun processAppDraftIconUpload(
        version: BlobVersion,
    ): Either<ProcessAppDraftIconUploadError, Unit>
}
