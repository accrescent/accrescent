// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.api.console2

/**
 * Request to get an app draft icon upload.
 *
 * @property appDraftIconUploadId the ID of the icon upload to get.
 */
data class GetAppDraftIconUploadRequest(val appDraftIconUploadId: String)
