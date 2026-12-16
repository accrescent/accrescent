// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server

import app.accrescent.server.core.Bytes
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageResult
import java.nio.file.Path
import kotlin.io.path.createTempFile
import kotlin.io.path.readBytes

/**
 * Downloads an object to a new, empty file and returns its contents.
 *
 * @param version the version of the object to download.
 * @param directory the directory to create the destination file in.
 * @return the version's contents, or an error if [BlobStorage.download] returned one.
 */
suspend fun BlobStorage.downloadContents(
    version: BlobVersion,
    directory: Path,
): BlobStorageResult<Bytes> {
    val file = createTempFile(directory)

    return download(version, file).map { Bytes(file.readBytes()) }
}
