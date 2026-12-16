// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.api.console2

/**
 * Request to create an icon upload for an app draft which has no icon.
 *
 * @property appDraftId the ID of the app draft to upload an icon for.
 */
data class UploadAppDraftIconRequest(val appDraftId: String)
