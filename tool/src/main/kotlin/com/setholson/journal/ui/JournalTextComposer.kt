package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thelightphone.lp3Keyboard.ui.KeyboardOptions
import com.thelightphone.lp3Keyboard.ui.LayoutOptions
import com.thelightphone.lp3Keyboard.ui.SpecialKey
import com.thelightphone.lp3Keyboard.ui.viewmodel.EnQwertyLp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3RepeatableKeyboardCallback
import com.thelightphone.sdk.LightVibrator
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.LocalHapticsEnabled
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import kotlinx.coroutines.flow.StateFlow

/**
 * Keyboard callback wired directly to Compose [TextFieldState] and Light SDK's [LightVibrator]
 * (zero LocalContext access, 100% sandbox compliant).
 */
private class JournalKeyboardCallback(
    private val state: TextFieldState,
    private val singleLine: Boolean,
    private val onReturn: () -> Unit,
    private val onHaptic: () -> Unit,
) : Lp3RepeatableKeyboardCallback {

    override fun onKeyPressed(code: Int) {
        onHaptic()
    }

    override fun onSpecialKeyPressed(key: SpecialKey) {
        onHaptic()
        if (key == SpecialKey.Space) insertAtCursor(" ")
    }

    override fun onKeyReleased(code: Int) {
        insertCodePoint(code)
    }

    override fun onSpecialKeyReleased(key: SpecialKey) {
        when (key) {
            SpecialKey.Backspace -> {
                val before = state.text.subSequence(0, state.selection.min)
                deleteBeforeCursor(surrogateAwareDeleteCount(before))
            }
            SpecialKey.Return -> if (singleLine) onReturn() else insertAtCursor("\n")
            else -> Unit
        }
    }

    override fun onKeyLongPressed(code: Int) = Unit

    override fun onSpecialKeyLongPressed(key: SpecialKey) {
        if (key == SpecialKey.Backspace) {
            val before = state.text.subSequence(0, state.selection.min)
            deleteBeforeCursor(deleteWordCount(before))
        }
    }

    override fun onKeyRepeated(code: Int) {
        insertCodePoint(code)
    }

    override fun onSpecialKeyRepeated(specialKey: SpecialKey) {
        if (specialKey == SpecialKey.Space) insertAtCursor(" ")
    }

    override fun onSubmitWord(word: CharSequence) {
        insertAtCursor(word.toString())
    }

    private fun insertCodePoint(code: Int) {
        insertAtCursor(buildString { appendCodePoint(code) })
    }

    private fun insertAtCursor(text: String) {
        state.edit {
            val start = selection.min
            val end = selection.max
            replace(start, end, text)
            selection = TextRange(start + text.length)
        }
    }

    private fun deleteBeforeCursor(count: Int) {
        if (count <= 0) return
        state.edit {
            val end = selection.min
            if (end == 0) return@edit
            val start = (end - count).coerceAtLeast(0)
            delete(start, end)
            selection = TextRange(start)
        }
    }
}

private fun surrogateAwareDeleteCount(value: CharSequence): Int {
    if (value.isEmpty()) return 0
    return if (Character.isLowSurrogate(value[value.length - 1])) 2 else 1
}

private fun deleteWordCount(value: CharSequence): Int {
    val trimmed = value.trimEnd()
    val lastSpace = trimmed.indexOfLast { it.isWhitespace() }
    return value.length - if (lastSpace >= 0) lastSpace + 1 else 0
}

@Composable
private fun rememberJournalKeyboardViewModel(
    state: TextFieldState,
    singleLine: Boolean,
    initialCaps: Boolean,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    onReturn: () -> Unit,
    editorKey: Any,
): Lp3KeyboardViewModel<*> {
    val currentOnReturn by rememberUpdatedState(onReturn)
    val hapticsEnabled = LocalHapticsEnabled.current
    val currentOnHaptic by rememberUpdatedState {
        if (hapticsEnabled) runCatching { vibrator.click() }
    }
    return remember(editorKey, state, singleLine) {
        val callback = JournalKeyboardCallback(
            state = state,
            singleLine = singleLine,
            onReturn = { currentOnReturn() },
            onHaptic = { currentOnHaptic() },
        )
        EnQwertyLp3KeyboardViewModel<Unit>(
            callback,
            keyboardOptionsFlow = keyboardOptionsFlow,
            optionsForLayout = { LayoutOptions(displayCloseButton = !it.isRootLayout) },
        ).apply {
            if (initialCaps) setCapsMode(true)
        }
    }
}

/**
 * LightOS Notes & Messages-style multiline composer for Journal entries:
 * - Compact, comfortable body font (15.sp) that fits many words at once
 * - Anchored low just above the keyboard, rising naturally as you write
 * - Full vertical scrolling to read and tap-to-edit earlier paragraphs
 * - Uses "Save" (matching LightOS text tools) instead of the call-accept triangle
 */
@Composable
fun JournalNotesComposer(
    title: String,
    state: TextFieldState,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    onSave: (String) -> Unit,
    onBack: () -> Unit,
    promptHint: String = "",
    placeholder: String = "Start writing\u2026",
    editorKey: Any = "notes-body",
) {
    val colors = LightThemeTokens.colors
    val content = colors.content
    val bg = colors.background

    val keyboardViewModel = rememberJournalKeyboardViewModel(
        state = state,
        singleLine = false,
        initialCaps = state.text.isEmpty(),
        keyboardOptionsFlow = keyboardOptionsFlow,
        vibrator = vibrator,
        onReturn = {},
        editorKey = editorKey,
    )

    val textStr = state.text.toString()
    val wordCount = remember(textStr) {
        textStr.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.size ?: 0
    }
    val topCenterText = if (wordCount > 0) "$title \u00B7 ${wordCount}w" else title

    val scrollState = rememberScrollState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    // Auto-scroll smoothly toward the bottom as the user writes near the end
    LaunchedEffect(textStr.length, state.selection.min) {
        if (state.selection.min >= (textStr.length - 2).coerceAtLeast(0)) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    val bodyStyle = TextStyle(
        color = content,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = onBack,
            ),
            center = LightTopBarCenter.Text(topCenterText),
            rightButton = LightBarButton.Text(
                text = "Save",
                onClick = { onSave(state.text.toString()) },
            ),
            modifier = Modifier.padding(bottom = 0.05f.gridUnitsAsDp()),
        )

        if (promptHint.isNotBlank()) {
            LightText(
                text = promptHint,
                variant = LightTextVariant.Fine,
                lighten = true,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 2.dp),
            )
        }

        // Bottom-anchored, upward-rising scrollable composer right above the keyboard
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(top = 6.dp, bottom = 8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                textLayout?.let { layout ->
                                    state.edit {
                                        selection = TextRange(layout.getOffsetForPosition(down.position))
                                    }
                                }
                                drag(down.id) { change ->
                                    textLayout?.let { layout ->
                                        state.edit {
                                            selection = TextRange(layout.getOffsetForPosition(change.position))
                                        }
                                    }
                                    change.consume()
                                }
                            }
                        },
                ) {
                    if (textStr.isEmpty()) {
                        BasicText(
                            text = placeholder,
                            style = bodyStyle.copy(color = content.copy(alpha = 0.42f)),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    BasicText(
                        text = textStr,
                        style = bodyStyle,
                        onTextLayout = { textLayout = it },
                        softWrap = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    textLayout?.let { layout ->
                        val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                        val rect = layout.getCursorRect(cursorPos)
                        Box(
                            modifier = Modifier
                                .offset { IntOffset(rect.left.toInt(), rect.top.toInt()) }
                                .width(2.dp)
                                .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(16.dp) })
                                .background(content),
                        )
                    }
                }
            }
        }

        // Subtle baseline rule directly above the keyboard
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .height(1.dp)
                .background(content.copy(alpha = 0.45f)),
        )

        LightEmbeddedLp3Keyboard(
            viewModel = keyboardViewModel,
            additionalBottomHeight = 5f.gridUnitsAsDp(),
            bottomBar = {
                LightBottomBar(
                    items = listOf(
                        LightBarButton.Text(
                            text = "Save",
                            onClick = { onSave(state.text.toString()) },
                        ),
                    ),
                )
            },
        )
    }
}

/**
 * Centered / above-keyboard single-line text composer for Search, Title, Location,
 * Weather, Date, and Tags:
 * - Positioned comfortably in the lower-center right above the keyboard (not way up top)
 * - Clean 19.sp font with horizontal scrolling so long phrases stay readable
 * - Uses clear text labels ("Save" / "Search") matching LightOS text conventions
 */
@Composable
fun JournalCenteredInputComposer(
    title: String,
    state: TextFieldState,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    onSubmit: (String) -> Unit,
    onBack: () -> Unit,
    submitLabel: String = "Save",
    placeholder: String = "",
    initialCaps: Boolean = false,
    editorKey: Any = title,
) {
    val colors = LightThemeTokens.colors
    val content = colors.content
    val bg = colors.background

    val keyboardViewModel = rememberJournalKeyboardViewModel(
        state = state,
        singleLine = true,
        initialCaps = initialCaps,
        keyboardOptionsFlow = keyboardOptionsFlow,
        vibrator = vibrator,
        onReturn = { onSubmit(state.text.toString()) },
        editorKey = editorKey,
    )

    val textStr = state.text.toString()
    val horizScroll = rememberScrollState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    LaunchedEffect(textStr.length) {
        horizScroll.animateScrollTo(horizScroll.maxValue)
    }

    val inputStyle = TextStyle(
        color = content,
        fontSize = 19.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = onBack,
            ),
            center = LightTopBarCenter.Text(title),
            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
        )

        // Centered slightly low — right above the keyboard for effortless thumb & eye flow
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 2f.gridUnitsAsDp()),
        ) {
            Spacer(modifier = Modifier.weight(1.25f))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(horizScroll)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            textLayout?.let { layout ->
                                state.edit {
                                    selection = TextRange(layout.getOffsetForPosition(down.position))
                                }
                            }
                            drag(down.id) { change ->
                                textLayout?.let { layout ->
                                    state.edit {
                                        selection = TextRange(layout.getOffsetForPosition(change.position))
                                    }
                                }
                                change.consume()
                            }
                        }
                    },
            ) {
                if (textStr.isEmpty() && placeholder.isNotBlank()) {
                    BasicText(
                        text = placeholder,
                        style = inputStyle.copy(color = content.copy(alpha = 0.4f)),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                BasicText(
                    text = textStr,
                    style = inputStyle,
                    onTextLayout = { textLayout = it },
                    maxLines = 1,
                    softWrap = false,
                )
                textLayout?.let { layout ->
                    val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                    val rect = layout.getCursorRect(cursorPos)
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(rect.left.toInt(), rect.top.toInt()) }
                            .width(2.dp)
                            .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(20.dp) })
                            .background(content),
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.5.dp)
                    .background(content),
            )

            Spacer(modifier = Modifier.weight(0.75f))
        }

        LightEmbeddedLp3Keyboard(
            viewModel = keyboardViewModel,
            additionalBottomHeight = 5f.gridUnitsAsDp(),
            bottomBar = {
                LightBottomBar(
                    items = listOf(
                        LightBarButton.Text(
                            text = submitLabel,
                            onClick = { onSubmit(state.text.toString()) },
                        ),
                    ),
                )
            },
        )
    }
}
