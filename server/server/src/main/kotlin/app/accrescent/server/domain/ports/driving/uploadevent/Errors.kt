// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.uploadevent

import app.accrescent.server.core.Error

/**
 * An error that can occur when processing an app draft icon upload event.
 */
sealed interface ProcessAppDraftIconUploadError

/**
 * A server-side error that can occur in any upload event processor method.
 */
sealed class ServerError : Error(), ProcessAppDraftIconUploadError {
    /**
     * The server encountered an unexpected internal error.
     */
    class InternalServerError : ServerError() {
        override val message = "internal server error"
    }

    /**
     * The server is temporarily unable to handle the event.
     */
    class ServiceUnavailableError : ServerError() {
        override val message = "service unavailable"
    }
}
