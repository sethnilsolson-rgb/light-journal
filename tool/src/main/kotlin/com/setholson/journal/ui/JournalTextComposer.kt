package com.setholson.journal.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import com.thelightphone.sdk.ui.designVerticalPxToSp

/**
 * Scales a [com.thelightphone.sdk.ui.LightThemeTokens.typography] style using LightOS's
 * screen-height scaling so journal text matches native LightOS proportions.
 *
 * Text entry itself uses [com.thelightphone.sdk.SimpleLightScreen.editText] so LightOS
 * can present the system-wide keyboard automatically when available.
 */
@Composable
internal fun lightScaledTextStyle(base: TextStyle, color: Color): TextStyle = base.copy(
    color = color,
    fontSize = base.fontSize.value.designVerticalPxToSp(),
    lineHeight = if (base.lineHeight == TextUnit.Unspecified) {
        TextUnit.Unspecified
    } else {
        base.lineHeight.value.designVerticalPxToSp()
    },
    letterSpacing = if (base.letterSpacing == TextUnit.Unspecified) {
        TextUnit.Unspecified
    } else {
        base.letterSpacing.value.designVerticalPxToSp()
    },
)

/**
 * Checks whether the cursor position should auto-capitalize (start of text, after newline,
 * or after sentence-ending punctuation `. `, `! `, `? `).
 */
internal fun shouldAutoCapitalize(text: CharSequence, cursorPos: Int): Boolean {
    val pos = cursorPos.coerceIn(0, text.length)
    if (pos == 0) return true
    val before = text.subSequence(0, pos)
    if (before.endsWith('\n')) return true
    val trimmedRight = before.trimEnd(' ')
    val trailingSpaces = before.length - trimmedRight.length
    if (trailingSpaces >= 1 && trimmedRight.isNotEmpty()) {
        val last = trimmedRight[trimmedRight.length - 1]
        if (last == '.' || last == '!' || last == '?') return true
    }
    return false
}
