/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.nikitasud.latentjam.smart.text

import org.koin.core.module.Module
import java.text.Normalizer
import java.text.Normalizer.Form

public actual fun normalizeUnicode(value: String, form: UnicodeForm): String = Normalizer.normalize(
    value,
    when (form) {
        UnicodeForm.NFC -> Form.NFC
        UnicodeForm.NFD -> Form.NFD
        UnicodeForm.NFKC -> Form.NFKC
        UnicodeForm.NFKD -> Form.NFKD
    },
)

internal actual fun nfdNormalize(text: String): String = Normalizer.normalize(text, Form.NFD)

internal actual fun isSpaceSeparator(codePoint: Int): Boolean = Character.getType(codePoint) == Character.SPACE_SEPARATOR.toInt()

internal actual fun isControlCategory(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
    Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
    Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt() -> true
    else -> false
}

internal actual fun isPunctuationCategory(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
    Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt() -> true
    else -> false
}

internal actual fun isNonSpacingMark(codePoint: Int): Boolean = Character.getType(codePoint) == Character.NON_SPACING_MARK.toInt()

internal actual fun isNonspacingMark(codePoint: Int): Boolean = Character.getType(codePoint) == Character.NON_SPACING_MARK.toInt()

internal actual fun isLetterNumberOrMark(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
    Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt(),
    Character.MODIFIER_LETTER.toInt(), Character.OTHER_LETTER.toInt(), Character.DECIMAL_DIGIT_NUMBER.toInt(),
    Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt(), Character.NON_SPACING_MARK.toInt(),
    Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
    else -> false
}

public actual fun smartTextEncoderModule(): Module = io.github.nikitasud.latentjam.smart.jvmTextAssetsModule()
