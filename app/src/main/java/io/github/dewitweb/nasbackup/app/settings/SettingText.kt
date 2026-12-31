// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

/** The longest text value that saved settings can hold. */
internal const val MAX_TEXT_CHARS = 255

/** Whether [text] can be part of saved settings: not too long, trimmed, valid Unicode and without control characters. */
internal fun isCleanText(text: String) = text.length <= MAX_TEXT_CHARS && isWellFormed(text) && text == text.trim() &&
    text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

/** True when every surrogate in [text] is part of a valid pair, so it encodes to UTF-8 and back unchanged. */
internal fun isWellFormed(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (Character.isHighSurrogate(c)) {
            if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
            i++
        } else if (Character.isLowSurrogate(c)) {
            return false
        }
        i++
    }
    return true
}
