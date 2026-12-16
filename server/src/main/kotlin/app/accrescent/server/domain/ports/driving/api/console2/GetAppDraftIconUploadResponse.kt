// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.api.console2

/**
 * Response to getting an app draft icon upload.
 */
sealed interface GetAppDraftIconUploadResponse {
    /**
     * The icon hasn't been uploaded yet.
     */
    data object AwaitingUpload : GetAppDraftIconUploadResponse

    /**
     * The icon has been uploaded and is being processed.
     */
    data object Processing : GetAppDraftIconUploadResponse

    /**
     * Processing succeeded and the app draft's icon was updated accordingly.
     *
     * @property icon the app draft's icon as produced by the upload.
     */
    data class Succeeded(val icon: AppDraftIcon) : GetAppDraftIconUploadResponse

    /**
     * The upload failed.
     *
     * @property error the error which caused the upload to fail.
     */
    data class Failed(val error: AppDraftIconUploadError) : GetAppDraftIconUploadResponse
}
