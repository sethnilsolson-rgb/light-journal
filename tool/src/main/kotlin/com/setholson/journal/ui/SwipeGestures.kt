package com.setholson.journal.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * Triggers [onBack] when the user deliberately swipes right starting from the left edge.
 * Observes [PointerEventPass.Initial] so child click/tap/zoom handlers never starve left-edge back.
 */
fun Modifier.swipeToBack(
    sideOnly: Boolean = true,
    edgeThresholdPx: Float = 150f,
    swipeDistanceThresholdPx: Float = 110f,
    onBack: () -> Unit,
): Modifier = pointerInput(sideOnly, edgeThresholdPx, swipeDistanceThresholdPx) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (sideOnly && down.position.x > edgeThresholdPx) return@awaitEachGesture

        val startPos = down.position
        var totalDx = 0f
        var lockedHorizontal = false

        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (lockedHorizontal && totalDx >= swipeDistanceThresholdPx) {
                    onBack()
                }
                break
            }
            if (event.changes.count { it.pressed } > 1) break

            val dx = change.position.x - startPos.x
            val dy = change.position.y - startPos.y
            totalDx = dx

            if (!lockedHorizontal) {
                if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
                    break
                }
                if (dx > touchSlop && dx > abs(dy) * 1.25f) {
                    lockedHorizontal = true
                    change.consume()
                }
            } else {
                change.consume()
            }
        }
    }
}
