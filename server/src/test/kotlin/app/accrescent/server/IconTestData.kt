// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server

import app.accrescent.server.core.Bytes
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Encodes a PNG image of the given dimensions.
 *
 * Images with different seeds have different contents.
 *
 * @param width the image's width in pixels.
 * @param height the image's height in pixels.
 * @param seed a value which varies the image's contents.
 * @return the PNG-encoded image.
 */
fun pngImage(width: Int = 512, height: Int = 512, seed: Int = 0): Bytes {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    image.setRGB(0, 0, seed)

    return ByteArrayOutputStream()
        .also { ImageIO.write(image, "png", it) }
        .toByteArray()
        .let(::Bytes)
}
