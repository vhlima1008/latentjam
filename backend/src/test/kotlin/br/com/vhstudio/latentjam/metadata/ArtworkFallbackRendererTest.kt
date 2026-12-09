/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArtworkFallbackRendererTest {
    @Test
    fun `generated cover uses its assigned palette and contains no brand label`() {
        val palette = ArtworkPalettes.get("lime")!!
        val rendered = ImageIO.read(FallbackArtworkRenderer.render("Example Album", "Example Artist", palette=palette).inputStream())

        assertEquals(512, rendered.width)
        assertEquals(512, rendered.height)
        assertEquals(Color.decode(palette.primaryColor).rgb, rendered.getRGB(0, 0))
        val formerBrandArea = (36..205).flatMap { x -> (40..53).map { y -> Color(rendered.getRGB(x, y)) } }
        assertTrue(formerBrandArea.none { it.red > 235 && it.green > 235 && it.blue > 235 },
            "No brand label should be drawn at the top of the fallback card")
    }

    @Test
    fun `palette assignment and artist monograms are deterministic and Unicode safe`() {
        assertEquals(ArtworkPalettes.forEntity("ARTIST", "artist-1"), ArtworkPalettes.forEntity("ARTIST", "artist-1"))
        assertEquals("3D", ArtworkPalettes.initials("3 Doors Down"))
        assertEquals("5C", ArtworkPalettes.initials("50 Cent"))
        assertEquals("AC", ArtworkPalettes.initials("AC/DC"))
        assertEquals("ÁC", ArtworkPalettes.initials("Álvaro Cação"))

        val lime = ImageIO.read(FallbackArtworkRenderer.render("19", "Adele", palette=ArtworkPalettes.get("lime")!!).inputStream())
        val violet = ImageIO.read(FallbackArtworkRenderer.render("19", "Adele", palette=ArtworkPalettes.get("violet")!!).inputStream())
        assertTrue(lime.getRGB(0, 0) != violet.getRGB(0, 0), "Different assigned palettes should produce distinct fallback artwork")
    }

    @Test
    fun `artist avatar background does not bake its label into the bitmap`() {
        val palette = ArtworkPalettes.get("teal")!!
        val first = FallbackArtworkRenderer.render("Aaliyah", null, includeText = false, palette = palette)
        val second = FallbackArtworkRenderer.render("Different Artist", null, includeText = false, palette = palette)

        assertTrue(first.contentEquals(second), "Artist labels are rendered as UI monograms, not baked into the avatar")
    }

    @Test
    fun `generated cover darkens bright photo background behind white title`() {
        val bright = BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB).apply {
            val graphics = createGraphics()
            try {
                graphics.color = Color.WHITE
                graphics.fillRect(0, 0, width, height)
            } finally { graphics.dispose() }
        }
        val encodedBackground = ByteArrayOutputStream().use { output ->
            ImageIO.write(bright, "png", output)
            output.toByteArray()
        }
        val palette = ArtworkPalettes.get("lime")!!
        val rendered = ImageIO.read(FallbackArtworkRenderer.render("Example Album", "Example Artist", encodedBackground, palette=palette).inputStream())
        val background = Color(rendered.getRGB(480, 310))
        val luminance = relativeLuminance(background)
        val contrast = 1.05 / (luminance + 0.05)

        assertTrue(contrast >= 4.5, "White title should meet WCAG AA contrast against a bright fallback photo, got $contrast")
    }

    private fun relativeLuminance(color: Color): Double {
        fun channel(value: Int): Double {
            val normalized = value / 255.0
            return if (normalized <= 0.04045) normalized / 12.92 else ((normalized + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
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
