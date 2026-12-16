// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.appstore

import app.accrescent.server.core.Error
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.crypto.Sha256Hash
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.imageio.IIOException
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream

private const val PNG_FORMAT_NAME = "png"

private const val REQUIRED_WIDTH = 512
private const val REQUIRED_HEIGHT = 512

/**
 * A valid app icon to be displayed in the store.
 *
 * App icons are PNGs exactly 512 x 512 pixels in size.
 *
 * @property sha256 the SHA-256 hash of the icon file's contents.
 */
class AppIcon private constructor(val sha256: Sha256Hash) {
    companion object {
        /**
         * Parses an app icon from a file on the local filesystem.
         *
         * @param path the path to read the icon from.
         */
        fun parse(path: Path): Either<AppIconParseError, AppIcon> {
            val reader = ImageIO.getImageReadersByFormatName(PNG_FORMAT_NAME).next()

            return try {
                FileImageInputStream(path.toFile()).use { input ->
                    reader.setInput(input, true, true)
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    if (width != REQUIRED_WIDTH || height != REQUIRED_HEIGHT) {
                        AppIconParseError.InvalidDimensions(width, height).left()
                    } else {
                        reader.read(0)
                        AppIcon(hashFile(path)).right()
                    }
                }
            } catch (e: IIOException) {
                AppIconParseError.InvalidPng().causedBy(ThrowableError(e)).left()
            } catch (e: IOException) {
                AppIconParseError.Io().causedBy(ThrowableError(e)).left()
            } finally {
                reader.dispose()
            }
        }
    }
}

/**
 * An error which can occur when parsing an [AppIcon].
 */
sealed class AppIconParseError : Error() {
    /**
     * An I/O error occurred while parsing the icon file.
     */
    class Io : AppIconParseError() {
        override val message = "failed to open or close icon file"
    }

    /**
     * The icon is not a valid PNG image.
     */
    class InvalidPng : AppIconParseError() {
        override val message = "icon is not a valid PNG image"
    }

    /**
     * The icon does not have the required dimensions.
     *
     * @param width the icon's width in pixels.
     * @param height the icon's height in pixels.
     */
    class InvalidDimensions(width: Int, height: Int) : AppIconParseError() {
        override val message =
            "expected icon dimensions of ${REQUIRED_WIDTH}x$REQUIRED_HEIGHT, but they were " +
                    "${width}x$height"
    }
}

/**
 * Computes the SHA-256 hash of a file's contents.
 *
 * @param path the path of the file to hash.
 * @return the SHA-256 hash of the file's contents.
 * @throws IOException if reading the file fails.
 */
private fun hashFile(path: Path): Sha256Hash {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(path), digest).use {
        it.transferTo(OutputStream.nullOutputStream())
    }

    // SHA-256 digests are always 32 bytes long
    return Sha256Hash.fromDigest(digest.digest()).unwrap()
}
