/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import java.security.MessageDigest

/** Finite, subdued One UI-inspired palettes for generated artwork only. */
internal object ArtworkPalettes {
    private val palettes = listOf(
        ArtworkPaletteDto("lime", "#52672B", "#8DA83B", "#D4E975", shapeSecondaryColor = "#263215"),
        ArtworkPaletteDto("green", "#245B43", "#43865C", "#B5DF8A", shapeSecondaryColor = "#17392B"),
        ArtworkPaletteDto("teal", "#1E5E5B", "#358985", "#A4DED1", shapeSecondaryColor = "#123C3B"),
        ArtworkPaletteDto("cyan", "#17586C", "#347E91", "#A0DFE9", shapeSecondaryColor = "#113844"),
        ArtworkPaletteDto("blue", "#214D7B", "#3975AC", "#A9CEFF", shapeSecondaryColor = "#172F4D"),
        ArtworkPaletteDto("violet", "#51427C", "#7860A4", "#D1BFFA", shapeSecondaryColor = "#33294F"),
        ArtworkPaletteDto("pink", "#713B52", "#A55270", "#F2B2C9", shapeSecondaryColor = "#492638"),
        ArtworkPaletteDto("red", "#713C38", "#A94D48", "#F0AAA0", shapeSecondaryColor = "#492725"),
        ArtworkPaletteDto("orange", "#754923", "#AA6934", "#F1C083", shapeSecondaryColor = "#4A301B"),
    )
    private val byId = palettes.associateBy(ArtworkPaletteDto::id)

    val ids: List<String> = palettes.map(ArtworkPaletteDto::id)

    fun get(id: String?): ArtworkPaletteDto? = id?.let(byId::get)

    fun forEntity(entityType: String, entityId: String): ArtworkPaletteDto {
        val bytes = MessageDigest.getInstance("MD5").digest("${entityType.uppercase()}|$entityId".toByteArray(Charsets.UTF_8))
        val index = (bytes[0].toInt() and 0xff) % palettes.size
        return palettes[index]
    }

    fun initials(value: String?): String? {
        val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val tokens = text.split(Regex("\\s+"))
        val first = tokens.first()
        val token = when {
            first.contains('/') && first.substringBefore('/').length >= 2 -> first.substringBefore('/').take(2)
            first.all(Char::isDigit) && tokens.size > 1 -> first.take(1) + firstCodePoint(tokens[1])
            first.all(Char::isDigit) -> first.take(2)
            first.any(Char::isLetter) && first.any(Char::isDigit) && tokens.size == 1 -> first.takeWhile(Char::isDigit).take(2).ifBlank { first.take(1) }
            else -> firstCodePoint(first) + (tokens.getOrNull(1)?.let(::firstCodePoint).orEmpty())
        }
        return token.uppercase().take(2).ifBlank { null }
    }

    private fun firstCodePoint(value: String): String = if (value.isEmpty()) "" else {
        val end = value.offsetByCodePoints(0, 1)
        value.substring(0, end)
    }
}
