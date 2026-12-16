// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.api.console2

import app.accrescent.server.domain.uri.HttpUri

/**
 * Response to creating an app draft icon upload.
 *
 * @property appDraftIconUploadId the unique ID of the created icon upload.
 * @property uploadUri the URI to upload the icon to via an HTTP PUT request.
 * @property uploadHeaders the HTTP headers which must be sent unaltered with the PUT request.
 */
data class UploadAppDraftIconResponse(
    val appDraftIconUploadId: String,
    val uploadUri: HttpUri,
    val uploadHeaders: Map<String, String>,
)
