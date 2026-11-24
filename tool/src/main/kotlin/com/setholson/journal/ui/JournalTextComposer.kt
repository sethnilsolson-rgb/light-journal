package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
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
import com.thelightphone.sdk.ui.designVerticalPxToDp
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

private const val INPUT_UNDERLINE_THICKNESS_PX = 3f

/**
 * Scales a [LightThemeTokens.typography] style using LightOS's exact screen-height scaling,
 * preserving LightOS's native typeface, weights, and line spacing so composers look 100% stock.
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
internal fun rememberJournalKeyboardViewModel(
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
 * Seamless stock LightOS Notes & Messages-style multiline composer for Journal entries:
 * - Authentic LightOS typeface & paragraph typography ([LightThemeTokens.typography.paragraph])
 * - Anchored cleanly above the keyboard, rising naturally as you write
 * - Effortless vertical scrolling with tap-to-place cursor (never fights vertical scroll!)
 * - Live draft sync via [onTextChanged] so paragraphs are never lost
 * - Clean LightOS top bar & single "Save" bottom bar
 */
@Composable
fun JournalNotesComposer(
    title: String,
    state: TextFieldState,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    onSave: (String) -> Unit,
    onBack: (String) -> Unit,
    onTextChanged: (String) -> Unit = {},
    promptHint: String = "",
    placeholder: String = "Write\u2026",
    editorKey: Any = "notes-body",
) {
    val colors = LightThemeTokens.colors
    val content = colors.content
    val secondary = colors.contentSecondary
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
    val currentOnTextChanged by rememberUpdatedState(onTextChanged)

    // Continuously mirror every edit back into the draft so text can never be lost
    LaunchedEffect(textStr) {
        currentOnTextChanged(textStr)
    }

    val wordCount = remember(textStr) {
        textStr.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.size ?: 0
    }
    val topCenterText = if (wordCount > 0) "$title \u00B7 ${wordCount}w" else title

    val scrollState = rememberScrollState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var lastTextLength by remember { mutableIntStateOf(textStr.length) }
    var cursorVisible by remember { mutableStateOf(true) }

    // Gentle cursor blink matching stock LightOS text fields
    LaunchedEffect(textStr, state.selection.min) {
        cursorVisible = true
        while (true) {
            delay(550L)
            cursorVisible = !cursorVisible
        }
    }

    // Only auto-scroll down when text grows while typing at the end — NEVER fights scrolling up
    LaunchedEffect(textStr.length) {
        val grew = textStr.length > lastTextLength
        lastTextLength = textStr.length
        if (grew && state.selection.min >= (textStr.length - 1).coerceAtLeast(0)) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    val bodyStyle = lightScaledTextStyle(LightThemeTokens.typography.paragraph, content)
    val sidePad = 2f.gridUnitsAsDp()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = { onBack(state.text.toString()) },
            ),
            center = LightTopBarCenter.Text(topCenterText),
            modifier = Modifier.padding(bottom = 0.2f.gridUnitsAsDp()),
        )

        if (promptHint.isNotBlank()) {
            LightText(
                text = promptHint,
                variant = LightTextVariant.Detail,
                lighten = true,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = sidePad, vertical = 2.dp),
            )
        }

        // Bottom-anchored, upward-rising scrollable composer right above the keyboard
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { viewportHeightPx = it.height },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = sidePad, end = sidePad),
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
                                detectTapGestures { tapOffset ->
                                    textLayout?.let { layout ->
                                        val pos = layout.getOffsetForPosition(tapOffset)
                                        state.edit { selection = TextRange(pos) }
                                    }
                                }
                            },
                    ) {
                        if (textStr.isEmpty()) {
                            BasicText(
                                text = placeholder,
                                style = bodyStyle.copy(color = secondary.copy(alpha = 0.65f)),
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
                        if (cursorVisible) {
                            textLayout?.let { layout ->
                                val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                                val rect = layout.getCursorRect(cursorPos)
                                Box(
                                    modifier = Modifier
                                        .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                                        .width(2.dp)
                                        .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(16.dp) })
                                        .background(content),
                                )
                            }
                        }
                    }
                }
            }

            // Minimal LightOS-style vertical scroll thumb when entry spans multiple screens
            if (scrollState.maxValue > 0 && viewportHeightPx > 0) {
                val totalContentPx = viewportHeightPx + scrollState.maxValue
                val thumbFraction = (viewportHeightPx.toFloat() / totalContentPx.toFloat()).coerceIn(0.14f, 0.85f)
                val thumbHeightPx = (viewportHeightPx * thumbFraction).roundToInt()
                val travelPx = (viewportHeightPx - thumbHeightPx).coerceAtLeast(0)
                val progress = scrollState.value.toFloat() / scrollState.maxValue.toFloat()
                val thumbTopPx = (travelPx * progress).roundToInt()
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 5.dp)
                        .fillMaxHeight()
                        .width(2.5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(0, thumbTopPx) }
                            .width(2.5.dp)
                            .height(with(LocalDensity.current) { thumbHeightPx.toDp() })
                            .background(content.copy(alpha = 0.55f), RoundedCornerShape(2.dp)),
                    )
                }
            }
        }

        // Crisp stock LightOS underline rule directly above the keyboard
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = sidePad)
                .height(INPUT_UNDERLINE_THICKNESS_PX.designVerticalPxToDp())
                .background(content),
        )
        Spacer(modifier = Modifier.height(0.35f.gridUnitsAsDp()))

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
 * - Authentic LightOS typeface ([LightThemeTokens.typography.copy])
 * - Positioned comfortably in the lower-center right above the keyboard
 * - Clean horizontal scrolling with tap-to-place cursor
 * - Uses clear text labels ("Save" / "Search") matching LightOS text tools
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
    val secondary = colors.contentSecondary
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
        horizScroll.scrollTo(horizScroll.maxValue)
    }

    val inputStyle = lightScaledTextStyle(LightThemeTokens.typography.copy, content)
    val sidePad = 2f.gridUnitsAsDp()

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
                .padding(horizontal = sidePad),
        ) {
            Spacer(modifier = Modifier.weight(1.25f))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(horizScroll)
                    .pointerInput(Unit) {
                        detectTapGestures { tapOffset ->
                            textLayout?.let { layout ->
                                val pos = layout.getOffsetForPosition(tapOffset)
                                state.edit { selection = TextRange(pos) }
                            }
                        }
                    },
            ) {
                if (textStr.isEmpty() && placeholder.isNotBlank()) {
                    BasicText(
                        text = placeholder,
                        style = inputStyle.copy(color = secondary.copy(alpha = 0.65f)),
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
                            .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                            .width(2.dp)
                            .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(20.dp) })
                            .background(content),
                    )
                }
            }

            Spacer(modifier = Modifier.height(0.5f.gridUnitsAsDp()))
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(INPUT_UNDERLINE_THICKNESS_PX.designVerticalPxToDp())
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
