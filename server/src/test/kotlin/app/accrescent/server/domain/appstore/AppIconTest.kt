// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.appstore

import app.accrescent.server.core.unwrap
import app.accrescent.server.core.unwrapErr
import app.accrescent.server.domain.crypto.Sha256Hash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createTempFile
import kotlin.io.path.readBytes

class AppIconTest {
    @Test
    fun `parse accepts 512x512 PNG`(@TempDir tempDir: Path) {
        val path = imagePath(tempDir)

        val result = AppIcon.parse(path)

        assertTrue(result.isRight())
    }

    @Test
    fun `parse returns icon with SHA-256 hash of file contents`(@TempDir tempDir: Path) {
        val path = imagePath(tempDir)

        val icon = AppIcon.parse(path)

        assertEquals(Sha256Hash.hash(path.readBytes()), icon.unwrap().sha256)
    }

    @Test
    fun `parse returns InvalidDimensions for PNG with incorrect dimensions`(@TempDir tempDir: Path) {
        val path = imagePath(tempDir, width = 256, height = 256)

        val result = AppIcon.parse(path)

        assertInstanceOf<AppIconParseError.InvalidDimensions>(result.unwrapErr())
    }

    @Test
    fun `parse returns InvalidPng for image of another format`(@TempDir tempDir: Path) {
        val path = imagePath(tempDir, format = "jpeg")

        val result = AppIcon.parse(path)

        assertInstanceOf<AppIconParseError.InvalidPng>(result.unwrapErr())
    }

    @Test
    fun `parse returns Io for file which cannot be read`(@TempDir tempDir: Path) {
        val path = tempDir.resolve("nonexistent")

        val result = AppIcon.parse(path)

        assertInstanceOf<AppIconParseError.Io>(result.unwrapErr())
    }
}

private fun imagePath(
    directory: Path,
    format: String = "png",
    width: Int = 512,
    height: Int = 512,
): Path {
    val path = createTempFile(directory)
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)

    check(ImageIO.write(image, format, path.toFile())) { "failed to encode $format image" }

    return path
}
