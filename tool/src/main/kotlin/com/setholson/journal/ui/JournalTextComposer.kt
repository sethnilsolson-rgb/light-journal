package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import com.setholson.journal.data.JournalRepository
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
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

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
 * Checks whether the cursor position should auto-capitalize (start of text, after newline,
 * or after sentence-ending punctuation `. `, `! `, `? `), matching native LightOS Notes/Messages.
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

/**
 * Keyboard callback wired directly to Compose [TextFieldState] and Light SDK's [LightVibrator]
 * (zero LocalContext access, 100% sandbox compliant).
 * Supports native double-space-for-period and automatic sentence capitalization.
 */
private class JournalKeyboardCallback(
    private val state: TextFieldState,
    private val singleLine: Boolean,
    private val doubleSpacePeriod: Boolean,
    private val onReturn: () -> Unit,
    private val onHaptic: () -> Unit,
    private val onSyncCaps: () -> Unit,
) : Lp3RepeatableKeyboardCallback {

    private var lastSpaceTapMs: Long = 0L

    override fun onKeyPressed(code: Int) {
        onHaptic()
        JournalComposerWheelController.onTypingActivity()
    }

    override fun onSpecialKeyPressed(key: SpecialKey) {
        onHaptic()
        JournalComposerWheelController.onTypingActivity()
        if (key == SpecialKey.Space) {
            val now = System.currentTimeMillis()
            val pos = state.selection.min
            val canDoubleSpace = doubleSpacePeriod &&
                (now - lastSpaceTapMs) <= 450L &&
                pos >= 2 &&
                state.text[pos - 1] == ' ' &&
                state.text[pos - 2].isLetterOrDigit()
            if (canDoubleSpace) {
                state.edit {
                    replace(pos - 1, pos, ". ")
                    selection = TextRange(pos + 1)
                }
                lastSpaceTapMs = 0L
            } else {
                insertAtCursor(" ")
                lastSpaceTapMs = now
            }
            onSyncCaps()
        }
    }

    override fun onKeyReleased(code: Int) {
        lastSpaceTapMs = 0L
        insertCodePoint(code)
        onSyncCaps()
    }

    override fun onSpecialKeyReleased(key: SpecialKey) {
        when (key) {
            SpecialKey.Backspace -> {
                lastSpaceTapMs = 0L
                val before = state.text.subSequence(0, state.selection.min)
                deleteBeforeCursor(surrogateAwareDeleteCount(before))
                onSyncCaps()
            }
            SpecialKey.Return -> {
                lastSpaceTapMs = 0L
                if (singleLine) {
                    onReturn()
                } else {
                    insertAtCursor("\n")
                    onSyncCaps()
                }
            }
            else -> Unit
        }
    }

    override fun onKeyLongPressed(code: Int) = Unit

    override fun onSpecialKeyLongPressed(key: SpecialKey) {
        if (key == SpecialKey.Backspace) {
            lastSpaceTapMs = 0L
            val before = state.text.subSequence(0, state.selection.min)
            deleteBeforeCursor(deleteWordCount(before))
            onSyncCaps()
        }
    }

    override fun onKeyRepeated(code: Int) {
        insertCodePoint(code)
    }

    override fun onSpecialKeyRepeated(specialKey: SpecialKey) {
        if (specialKey == SpecialKey.Space) insertAtCursor(" ")
    }

    override fun onSubmitWord(word: CharSequence) {
        lastSpaceTapMs = 0L
        insertAtCursor(word.toString())
        onSyncCaps()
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

/**
 * Computes the next cursor offset when stepping [delta] characters left (< 0) or right (> 0),
 * respecting UTF-16 surrogate pairs so emoji/symbols move atomically without splitting surrogates.
 */
internal fun stepCursorPosition(text: CharSequence, currentPos: Int, delta: Int): Int {
    var pos = currentPos.coerceIn(0, text.length)
    val steps = abs(delta)
    if (delta < 0) {
        repeat(steps) {
            if (pos <= 0) return 0
            pos -= if (pos >= 2 && Character.isLowSurrogate(text[pos - 1]) && Character.isHighSurrogate(text[pos - 2])) 2 else 1
        }
    } else if (delta > 0) {
        repeat(steps) {
            if (pos >= text.length) return text.length
            pos += if (pos + 1 < text.length && Character.isHighSurrogate(text[pos]) && Character.isLowSurrogate(text[pos + 1])) 2 else 1
        }
    }
    return pos.coerceIn(0, text.length)
}

/**
 * Detects repeated accidental micro-bumps of the side wheel while typing (1-2 ticks at a time
 * interspersed with typing or pauses) while ignoring deliberate continuous cursor rolling (4+ ticks).
 */
internal class WheelAccidentalBumpDetector(
    private val burstGapMs: Long = 850L,
    private val maxBumpBurstTicks: Int = 2,
    private val intentionalRollTicks: Int = 4,
    private val windowMs: Long = 45_000L,
    private val bumpThreshold: Int = 4,
) {
    private var currentBurstTicks: Int = 0
    private var lastTickMs: Long = 0L
    private val recentBumpTimestamps = ArrayDeque<Long>()
    var dismissedForSession: Boolean = false
        private set

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (recentBumpTimestamps.isNotEmpty() && recentBumpTimestamps.first() < cutoff) {
            recentBumpTimestamps.removeFirst()
        }
    }

    private fun finalizeActiveBurstIfSmall(nowMs: Long) {
        if (currentBurstTicks in 1..maxBumpBurstTicks) {
            recentBumpTimestamps.addLast(lastTickMs.takeIf { it > 0L } ?: nowMs)
        }
        currentBurstTicks = 0
    }

    /**
     * Records [tickCount] rotary wheel ticks at [nowMs].
     * Returns true when repeated isolated micro-bumps reach [bumpThreshold] within [windowMs].
     */
    fun onWheelTick(tickCount: Int, nowMs: Long): Boolean {
        if (dismissedForSession) return false
        val ticks = tickCount.coerceAtLeast(1)
        if (currentBurstTicks > 0 && (nowMs - lastTickMs) > burstGapMs) {
            finalizeActiveBurstIfSmall(nowMs)
        }
        currentBurstTicks += ticks
        lastTickMs = nowMs
        if (currentBurstTicks >= intentionalRollTicks) {
            // Deliberate cursor scrolling clears accidental-bump suspicion
            recentBumpTimestamps.clear()
            return false
        }
        prune(nowMs)
        return recentBumpTimestamps.size >= bumpThreshold
    }

    /**
     * Called when the user types on the keyboard. If a tiny 1-2 tick wheel nudge just happened,
     * immediately counts it as an accidental bump; returns true if [bumpThreshold] is reached.
     */
    fun onTypingActivity(nowMs: Long): Boolean {
        if (dismissedForSession) return false
        if (currentBurstTicks > 0) {
            finalizeActiveBurstIfSmall(nowMs)
            prune(nowMs)
            return recentBumpTimestamps.size >= bumpThreshold
        }
        return false
    }

    fun dismissForSession() {
        dismissedForSession = true
        currentBurstTicks = 0
        recentBumpTimestamps.clear()
    }

    fun reset() {
        currentBurstTicks = 0
        lastTickMs = 0L
        recentBumpTimestamps.clear()
    }
}

/**
 * Active text composer rotary-wheel controller: when enabled and any Journal text editor is on screen,
 * turning the Light Phone III wheel steps the cursor smoothly letter-by-letter (UP = left/back,
 * DOWN = right/forward) while consuming keyUp/keyMultiple so system brightness never shifts.
 * Also monitors for repeated accidental micro-bumps while typing and surfaces an inline toggle prompt.
 */
internal object JournalComposerWheelController {
    private data class Binding(
        val state: TextFieldState,
        val onHaptic: () -> Unit,
        val onSyncCaps: () -> Unit,
    )

    @Volatile
    private var activeBinding: Binding? = null

    @Volatile
    private var enabled: Boolean = true

    private val bumpLock = Any()
    private val bumpDetector = WheelAccidentalBumpDetector()

    private val _showBumpPrompt = MutableStateFlow(false)
    val showBumpPrompt: StateFlow<Boolean> = _showBumpPrompt.asStateFlow()

    fun setEnabled(isEnabled: Boolean) {
        enabled = isEnabled
        synchronized(bumpLock) {
            bumpDetector.reset()
        }
        if (!isEnabled) {
            _showBumpPrompt.value = false
        }
    }

    fun dismissBumpPromptForSession() {
        synchronized(bumpLock) {
            bumpDetector.dismissForSession()
        }
        _showBumpPrompt.value = false
    }

    fun onTypingActivity() {
        if (!enabled || activeBinding == null || _showBumpPrompt.value) return
        val shouldPrompt = synchronized(bumpLock) {
            bumpDetector.onTypingActivity(System.currentTimeMillis())
        }
        if (shouldPrompt) {
            _showBumpPrompt.value = true
        }
    }

    fun attach(state: TextFieldState, onHaptic: () -> Unit, onSyncCaps: () -> Unit) {
        activeBinding = Binding(state = state, onHaptic = onHaptic, onSyncCaps = onSyncCaps)
    }

    fun detach(state: TextFieldState) {
        if (activeBinding?.state === state) {
            activeBinding = null
        }
    }

    val isActive: Boolean get() = enabled && activeBinding != null

    fun moveCursor(delta: Int): Boolean {
        if (!enabled) return false
        val binding = activeBinding ?: return false
        if (delta == 0) return true
        val state = binding.state
        val before = state.selection.min.coerceIn(0, state.text.length)
        val after = stepCursorPosition(state.text, before, delta)
        if (after != before || !state.selection.collapsed) {
            state.edit {
                selection = TextRange(after)
            }
            binding.onSyncCaps()
            binding.onHaptic()
        }
        val shouldPrompt = synchronized(bumpLock) {
            bumpDetector.onWheelTick(abs(delta), System.currentTimeMillis())
        }
        if (shouldPrompt) {
            _showBumpPrompt.value = true
        }
        return true
    }

    fun handleKeyDown(keyCode: Int): Boolean {
        if (!enabled || activeBinding == null) return false
        return when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP -> moveCursor(-1)
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> moveCursor(1)
            else -> false
        }
    }

    fun handleKeyMultiple(keyCode: Int, repeatCount: Int): Boolean {
        if (!enabled || activeBinding == null) return false
        val count = repeatCount.coerceAtLeast(1)
        return when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP -> moveCursor(-count)
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> moveCursor(count)
            else -> false
        }
    }

    fun handleKeyUp(keyCode: Int): Boolean {
        if (!enabled || activeBinding == null) return false
        return keyCode == LIGHT_KEYCODE_ROTARY_TURN_UP || keyCode == LIGHT_KEYCODE_ROTARY_TURN_DOWN
    }
}

@Composable
private fun WheelBumpQuickPromptBanner(
    onTurnOff: () -> Unit,
    onKeepOn: () -> Unit,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(content.copy(alpha = 0.25f)),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LightText(
            text = "Bumping the wheel?",
            variant = LightTextVariant.Superfine,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .background(content, RoundedCornerShape(4.dp))
                .lightClickable(onClick = onTurnOff)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            BasicText(
                text = "Turn Off",
                style = lightScaledTextStyle(LightThemeTokens.typography.superfine, bg),
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .border(1.dp, content.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                .lightClickable(onClick = onKeepOn)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            LightText(
                text = "Keep On",
                variant = LightTextVariant.Superfine,
            )
        }
    }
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
    autoCapitalize: Boolean = initialCaps,
): Lp3KeyboardViewModel<*> {
    val currentOnReturn by rememberUpdatedState(onReturn)
    val hapticsEnabled = LocalHapticsEnabled.current
    val currentOnHaptic by rememberUpdatedState {
        if (hapticsEnabled) runCatching { vibrator.click() }
    }
    val viewModel = remember(editorKey, state, singleLine, autoCapitalize) {
        var vmRef: EnQwertyLp3KeyboardViewModel<Unit>? = null
        val callback = JournalKeyboardCallback(
            state = state,
            singleLine = singleLine,
            doubleSpacePeriod = !singleLine || autoCapitalize,
            onReturn = { currentOnReturn() },
            onHaptic = { currentOnHaptic() },
            onSyncCaps = {
                if (autoCapitalize) {
                    val wantCaps = shouldAutoCapitalize(state.text, state.selection.min)
                    vmRef?.setCapsMode(wantCaps)
                }
            },
        )
        EnQwertyLp3KeyboardViewModel<Unit>(
            callback,
            keyboardOptionsFlow = keyboardOptionsFlow,
            optionsForLayout = { LayoutOptions(displayCloseButton = !it.isRootLayout) },
        ).also { vm ->
            vmRef = vm
            if (autoCapitalize) {
                vm.setCapsMode(shouldAutoCapitalize(state.text, state.selection.min))
            } else if (initialCaps) {
                vm.setCapsMode(true)
            }
        }
    }

    DisposableEffect(state, viewModel, autoCapitalize) {
        JournalComposerWheelController.attach(
            state = state,
            onHaptic = { currentOnHaptic() },
            onSyncCaps = {
                if (autoCapitalize) {
                    viewModel.setCapsMode(shouldAutoCapitalize(state.text, state.selection.min))
                }
            },
        )
        onDispose {
            JournalComposerWheelController.detach(state)
        }
    }

    return viewModel
}

/**
 * Edge-to-edge LightOS Notes & Texting-style multiline composer for Journal entries:
 * - Full-width writing canvas (10dp clean margin) with full-bleed hairline dividers top & bottom
 * - Authentic LightOS typeface & compact paragraph typography ([LightThemeTokens.typography.paragraph])
 * - Natural top-aligned scrolling canvas: tap anywhere (empty space below jumps cursor to end),
 *   horizontal drag scrubs cursor, vertical drag scrolls smoothly
 * - Cursor-in-view auto-scroll whether typing at the end or editing earlier paragraphs
 * - Sentence auto-capitalization + double-space-for-period
 * - Live draft sync via [onTextChanged] so paragraphs are never lost
 * - Always renders the embedded LP3 keyboard directly so LightOS's external keyboard never
 *   overrides typography, scrolling, or prompt controls.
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
    onRequestPrompt: (() -> Unit)? = null,
    onNextPrompt: (() -> Unit)? = null,
    onClearPrompt: (() -> Unit)? = null,
    placeholder: String = "Write\u2026",
    editorKey: Any = "notes-body",
    isForeground: Boolean = true,
) {
    val colors = LightThemeTokens.colors
    val content = colors.content
    val secondary = colors.contentSecondary
    val bg = colors.background

    val keyboardViewModel = rememberJournalKeyboardViewModel(
        state = state,
        singleLine = false,
        initialCaps = true,
        autoCapitalize = true,
        keyboardOptionsFlow = keyboardOptionsFlow,
        vibrator = vibrator,
        onReturn = {},
        editorKey = editorKey,
    )

    val textStr = state.text.toString()
    val cursorIndex = state.selection.min.coerceIn(0, textStr.length)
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
    var cursorVisible by remember { mutableStateOf(true) }

    LaunchedEffect(textStr, cursorIndex, isForeground) {
        if (!isForeground) {
            cursorVisible = false
            return@LaunchedEffect
        }
        cursorVisible = true
        while (true) {
            delay(550L)
            cursorVisible = !cursorVisible
        }
    }

    // Keep the blinking cursor scrolled cleanly into view whether typing at end or mid-entry
    LaunchedEffect(textStr.length, cursorIndex, textLayout, viewportHeightPx) {
        val layout = textLayout ?: return@LaunchedEffect
        if (viewportHeightPx <= 0) return@LaunchedEffect
        val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
        val rect = layout.getCursorRect(safePos)
        val curScroll = scrollState.value
        val pad = 32
        if (rect.bottom.roundToInt() + pad > curScroll + viewportHeightPx) {
            scrollState.scrollTo((rect.bottom.roundToInt() + pad - viewportHeightPx).coerceAtLeast(0))
        } else if (rect.top.roundToInt() - pad < curScroll) {
            scrollState.scrollTo((rect.top.roundToInt() - pad).coerceAtLeast(0))
        }
    }

    val bodyStyle = lightScaledTextStyle(LightThemeTokens.typography.paragraph, content)
    val edgePad = 10.dp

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
            rightButton = LightBarButton.Text(
                text = "Done",
                onClick = { onSave(state.text.toString()) },
            ),
        )

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(content.copy(alpha = 0.18f)),
        )

        if (promptHint.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = edgePad, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LightText(
                    text = promptHint,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onNextPrompt != null) {
                    LightText(
                        text = "Next",
                        variant = LightTextVariant.Superfine,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .then(
                                Modifier.pointerInput(Unit) {
                                    awaitEachGesture {
                                        val d = awaitFirstDown(requireUnconsumed = false)
                                        while (true) {
                                            val e = awaitPointerEvent()
                                            val c = e.changes.firstOrNull { it.id == d.id } ?: break
                                            if (!c.pressed) {
                                                onNextPrompt()
                                                break
                                            }
                                        }
                                    }
                                },
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                if (onClearPrompt != null) {
                    LightText(
                        text = "×",
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .then(
                                Modifier.pointerInput(Unit) {
                                    awaitEachGesture {
                                        val d = awaitFirstDown(requireUnconsumed = false)
                                        while (true) {
                                            val e = awaitPointerEvent()
                                            val c = e.changes.firstOrNull { it.id == d.id } ?: break
                                            if (!c.pressed) {
                                                onClearPrompt()
                                                break
                                            }
                                        }
                                    }
                                },
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(content.copy(alpha = 0.12f)),
            )
        } else if (onRequestPrompt != null && textStr.length < 40) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val d = awaitFirstDown(requireUnconsumed = false)
                            while (true) {
                                val e = awaitPointerEvent()
                                val c = e.changes.firstOrNull { it.id == d.id } ?: break
                                if (!c.pressed) {
                                    onRequestPrompt()
                                    break
                                }
                            }
                        }
                    }
                    .padding(horizontal = edgePad, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LightText(
                    text = "Don\u2019t know what to write? Tap for a prompt",
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(content.copy(alpha = 0.12f)),
            )
        }

        // Edge-to-edge scrollable Notes/Messages canvas filling the entire space above keyboard
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { viewportHeightPx = it.height },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startPos = down.position
                            var moved = false
                            var draggedHorizontally = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (!moved) {
                                        val layout = textLayout
                                        if (layout != null) {
                                            val localX = (startPos.x - 10.dp.toPx()).coerceAtLeast(0f)
                                            val localY = (startPos.y - 8.dp.toPx()).coerceAtLeast(0f)
                                            val pos = if (localY > layout.size.height) {
                                                state.text.length
                                            } else {
                                                layout.getOffsetForPosition(Offset(localX, localY))
                                            }
                                            state.edit { selection = TextRange(pos.coerceIn(0, length)) }
                                        }
                                    }
                                    break
                                }
                                val dx = abs(change.position.x - startPos.x)
                                val dy = abs(change.position.y - startPos.y)
                                if (dx > viewConfiguration.touchSlop || dy > viewConfiguration.touchSlop) {
                                    moved = true
                                    if (!draggedHorizontally && dx > dy * 1.6f) {
                                        draggedHorizontally = true
                                    }
                                }
                                if (draggedHorizontally) {
                                    val layout = textLayout
                                    if (layout != null) {
                                        val localX = (change.position.x - 10.dp.toPx()).coerceAtLeast(0f)
                                        val localY = (change.position.y - 8.dp.toPx()).coerceAtLeast(0f)
                                        val pos = layout.getOffsetForPosition(Offset(localX, localY))
                                        state.edit { selection = TextRange(pos.coerceIn(0, length)) }
                                    }
                                }
                            }
                        }
                    }
                    .padding(horizontal = edgePad, vertical = 8.dp),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    if (textStr.isEmpty()) {
                        BasicText(
                            text = placeholder,
                            style = bodyStyle.copy(color = secondary.copy(alpha = 0.6f)),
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
                            val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
                            val rect = layout.getCursorRect(safePos)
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
                Spacer(modifier = Modifier.height(24.dp))
            }

            // Minimal right-edge scroll indicator when entry spans multiple screens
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
                        .padding(end = 3.dp)
                        .fillMaxHeight()
                        .width(2.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(0, thumbTopPx) }
                            .width(2.dp)
                            .height(with(LocalDensity.current) { thumbHeightPx.toDp() })
                            .background(content.copy(alpha = 0.5f), RoundedCornerShape(1.dp)),
                    )
                }
            }
        }

        val showWheelBumpPrompt by JournalComposerWheelController.showBumpPrompt.collectAsState()
        val wheelPromptScope = rememberCoroutineScope()
        if (showWheelBumpPrompt) {
            WheelBumpQuickPromptBanner(
                onTurnOff = {
                    JournalComposerWheelController.setEnabled(false)
                    wheelPromptScope.launch {
                        JournalRepository.peekInstance()?.let { repo ->
                            val current = repo.getSettings()
                            repo.saveSettings(current.copy(wheelCursorEnabled = false))
                        }
                    }
                },
                onKeepOn = { JournalComposerWheelController.dismissBumpPromptForSession() },
            )
        }

        // Full edge-to-edge hairline divider right above the keyboard
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(content.copy(alpha = 0.35f)),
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
 * Vertically centered single-line LightOS composer for Search, Title, Location, Weather,
 * Date, Tags, GitHub Repo/Token, and Settings keys:
 * - Compact LightOS paragraph typography centered cleanly between top bar and keyboard
 * - Blinking cursor with tap-anywhere cursor placement + smooth horizontal auto-scroll
 * - Sentence auto-caps when [initialCaps] is enabled
 * - Clean word actions in both top bar and bottom bar
 */
@Composable
fun JournalCenteredInputComposer(
    title: String,
    state: TextFieldState,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    vibrator: LightVibrator,
    onSubmit: (String) -> Unit,
    onBack: () -> Unit,
    submitLabel: String = "Done",
    placeholder: String = "",
    initialCaps: Boolean = false,
    editorKey: Any = title,
    isForeground: Boolean = true,
) {
    val colors = LightThemeTokens.colors
    val content = colors.content
    val secondary = colors.contentSecondary
    val bg = colors.background

    val keyboardViewModel = rememberJournalKeyboardViewModel(
        state = state,
        singleLine = true,
        initialCaps = initialCaps,
        autoCapitalize = initialCaps,
        keyboardOptionsFlow = keyboardOptionsFlow,
        vibrator = vibrator,
        onReturn = { onSubmit(state.text.toString()) },
        editorKey = editorKey,
    )

    val textStr = state.text.toString()
    val cursorIndex = state.selection.min.coerceIn(0, textStr.length)
    val horizScroll = rememberScrollState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    var cursorVisible by remember { mutableStateOf(true) }

    LaunchedEffect(textStr, cursorIndex, isForeground) {
        if (!isForeground) {
            cursorVisible = false
            return@LaunchedEffect
        }
        cursorVisible = true
        while (true) {
            delay(550L)
            cursorVisible = !cursorVisible
        }
    }

    LaunchedEffect(textStr.length, cursorIndex, textLayout, viewportWidthPx) {
        val layout = textLayout ?: return@LaunchedEffect
        if (viewportWidthPx <= 0) return@LaunchedEffect
        val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
        val rect = layout.getCursorRect(safePos)
        val curScroll = horizScroll.value
        val pad = 28
        if (rect.right.roundToInt() + pad > curScroll + viewportWidthPx) {
            horizScroll.scrollTo((rect.right.roundToInt() + pad - viewportWidthPx).coerceAtLeast(0))
        } else if (rect.left.roundToInt() - pad < curScroll) {
            horizScroll.scrollTo((rect.left.roundToInt() - pad).coerceAtLeast(0))
        }
    }

    val inputStyle = lightScaledTextStyle(LightThemeTokens.typography.paragraph, content)
    val edgePad = 14.dp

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
            rightButton = LightBarButton.Text(
                text = submitLabel,
                onClick = { onSubmit(state.text.toString()) },
            ),
        )

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(content.copy(alpha = 0.18f)),
        )

        // Centered single-line input area between the top bar and embedded keyboard
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startPos = down.position
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (!moved) {
                                    val layout = textLayout
                                    if (layout != null) {
                                        val localX = (startPos.x - 14.dp.toPx() + horizScroll.value).coerceAtLeast(0f)
                                        val pos = if (localX > layout.size.width) {
                                            state.text.length
                                        } else {
                                            layout.getOffsetForPosition(Offset(localX, 0f))
                                        }
                                        state.edit { selection = TextRange(pos.coerceIn(0, length)) }
                                    }
                                }
                                break
                            }
                            if (abs(change.position.x - startPos.x) > viewConfiguration.touchSlop) {
                                moved = true
                            }
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = edgePad),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { viewportWidthPx = it.width }
                        .padding(vertical = 8.dp)
                        .horizontalScroll(horizScroll),
                ) {
                    if (textStr.isEmpty() && placeholder.isNotBlank()) {
                        BasicText(
                            text = placeholder,
                            style = inputStyle.copy(color = secondary.copy(alpha = 0.6f)),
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
                    if (cursorVisible) {
                        textLayout?.let { layout ->
                            val safePos = cursorIndex.coerceIn(0, layout.layoutInput.text.length)
                            val rect = layout.getCursorRect(safePos)
                            Box(
                                modifier = Modifier
                                    .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                                    .width(2.dp)
                                    .height(with(LocalDensity.current) { rect.height.toDp().coerceAtLeast(18.dp) })
                                    .background(content),
                            )
                        }
                    }
                }
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(content.copy(alpha = 0.45f)),
                )
            }
        }

        val showCenteredWheelBumpPrompt by JournalComposerWheelController.showBumpPrompt.collectAsState()
        val centeredWheelPromptScope = rememberCoroutineScope()
        if (showCenteredWheelBumpPrompt) {
            WheelBumpQuickPromptBanner(
                onTurnOff = {
                    JournalComposerWheelController.setEnabled(false)
                    centeredWheelPromptScope.launch {
                        JournalRepository.peekInstance()?.let { repo ->
                            val current = repo.getSettings()
                            repo.saveSettings(current.copy(wheelCursorEnabled = false))
                        }
                    }
                },
                onKeepOn = { JournalComposerWheelController.dismissBumpPromptForSession() },
            )
        }

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(content.copy(alpha = 0.35f)),
        )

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
