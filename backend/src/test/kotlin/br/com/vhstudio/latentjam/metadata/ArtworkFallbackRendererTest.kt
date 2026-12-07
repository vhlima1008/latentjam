/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArtworkFallbackRendererTest {
    @Test
    fun `composites artist photo behind title and artist with purple tint`() {
        val photo = BufferedImage(240, 360, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().also { graphics ->
                graphics.color = Color(0, 255, 0)
                graphics.fillRect(0, 0, width, height)
                graphics.dispose()
            }
        }
        val photoBytes = ByteArrayOutputStream().use { output ->
            ImageIO.write(photo, "png", output)
            output.toByteArray()
        }

        val rendered = ImageIO.read(FallbackArtworkRenderer.render("Example Song", "Example Artist", photoBytes).inputStream())

        assertEquals(512, rendered.width)
        assertEquals(512, rendered.height)
        val background = Color(rendered.getRGB(24, 140))
        assertTrue(background.green > background.red && background.green > background.blue,
            "The cropped source photo should remain visible under the purple treatment")
        val formerBrandArea = (36..205).flatMap { x -> (40..53).map { y -> Color(rendered.getRGB(x, y)) } }
        assertTrue(formerBrandArea.none { it.red > 235 && it.green > 235 && it.blue > 235 },
            "No brand label should be drawn at the top of the fallback card")
    }

    @Test
    fun `renders the same card without an artist photo when none is available`() {
        val rendered = ImageIO.read(FallbackArtworkRenderer.render("Example Album", "Example Artist").inputStream())

        assertEquals(512, rendered.width)
        assertEquals(512, rendered.height)
        assertTrue(Color(rendered.getRGB(256, 100)).alpha > 0)
    }

    @Test
    fun `ignores an invalid background and keeps the fallback usable`() {
        val rendered = ImageIO.read(FallbackArtworkRenderer.render("Example Track", "Example Artist", byteArrayOf(1, 2, 3)).inputStream())

        assertEquals(512, rendered.width)
        assertEquals(512, rendered.height)
    }

    @Test
    fun `generic local backgrounds are licensed attributed and selected deterministically`() {
        val selected = assertNotNull(GenericFallbackBackgrounds.choose("ALBUM", "album-123"))

        assertTrue(selected.asset.bytes.isNotEmpty())
        assertTrue(selected.asset.storageAllowed)
        assertEquals("BACKGROUND", selected.artwork.type)
        assertEquals("WIKIMEDIA_COMMONS", selected.artwork.provider)
        assertTrue(selected.artwork.sourceUrl?.startsWith("https://commons.wikimedia.org/wiki/File:") == true)
        assertTrue(selected.artwork.license in setOf("CC0 1.0", "CC BY 4.0"))
        assertTrue(!selected.artwork.attribution.isNullOrBlank())
        assertEquals(selected.artwork.id, GenericFallbackBackgrounds.choose("ALBUM", "album-123")?.artwork?.id)
    }
}
