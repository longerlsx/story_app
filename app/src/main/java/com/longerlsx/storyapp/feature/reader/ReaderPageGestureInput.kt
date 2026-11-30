package com.longerlsx.storyapp.feature.reader

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlin.math.abs
import kotlin.math.sign

private const val TURN_DISTANCE_IN_PAGES = 0.22f
private const val FLICK_DP_PER_SECOND = 240f
private const val REVERSAL_DP_PER_SECOND = 400f

/** The raw gesture supplies intent even when Pager has no prepared boundary preview. */
internal fun readerPageTurnForRelease(
    distanceInPages: Float,
    velocityDpPerSecond: Float,
    nativeDragDistanceInPages: Float = 0f,
): Int {
    val direction = distanceInPages.sign.toInt()
    val velocityAlongDrag = direction * velocityDpPerSecond
    if (velocityAlongDrag <= -REVERSAL_DP_PER_SECOND) return 0
    // A reversing finger may have returned toward the start since the last Pager frame.
    val draggedFarEnough = abs(distanceInPages) >= TURN_DISTANCE_IN_PAGES ||
        (velocityAlongDrag >= 0f && direction * nativeDragDistanceInPages >= TURN_DISTANCE_IN_PAGES)
    return if (draggedFarEnough || velocityAlongDrag >= FLICK_DP_PER_SECOND) direction else 0
}

/** Dispatch the primary finger's intent before Pager flings. Animated drags remain owned by Pager. */
internal fun Modifier.readerPageGestureInput(
    enabled: Boolean,
    forwardSign: Float,
    density: Float,
    onStart: () -> Long?,
    onDrag: (Long) -> Boolean,
    onRelease: (Long, Int) -> Unit,
    onCancel: (Long) -> Unit,
    onTrailingTouchChange: (Boolean) -> Unit,
    consumeHorizontalDrag: Boolean = false,
    nativeDragDistanceInPages: (Long) -> Float = { 0f },
): Modifier = composed {
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val release by rememberUpdatedState(onRelease)
    val cancel by rememberUpdatedState(onCancel)
    val trailingTouch by rememberUpdatedState(onTrailingTouchChange)
    val nativeDistance by rememberUpdatedState(nativeDragDistanceInPages)
    pointerInput(enabled, forwardSign, density, consumeHorizontalDrag) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val owner = start() ?: return@awaitEachGesture
            val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
            var horizontalDrag = false
            var rejected = currentEvent.changes.any { it.id != down.id && it.pressed }
            var released = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val delta = change.position - down.position
                    if (!horizontalDrag && !rejected) {
                        if (event.changes.any { it.id != down.id && it.pressed }) {
                            rejected = true
                        } else if (abs(delta.x) > viewConfiguration.touchSlop) {
                            horizontalDrag = drag(owner)
                            rejected = !horizontalDrag
                        }
                    }
                    if (horizontalDrag && consumeHorizontalDrag && change.pressed &&
                        change.position != change.previousPosition
                    ) {
                        // Without native dragging, the paragraph's long-press detector still
                        // needs to see the consumed motion even if the finger subsequently rests.
                        change.consume()
                    }
                    velocity.addPosition(change.uptimeMillis, change.position)
                    if (!change.pressed) {
                        if (horizontalDrag && change.previousPressed && !change.isConsumed) {
                            release(owner, readerPageTurnForRelease(
                                distanceInPages = delta.x * forwardSign / size.width.coerceAtLeast(1),
                                velocityDpPerSecond = velocity.calculateVelocity().x * forwardSign / density,
                                nativeDragDistanceInPages = nativeDistance(owner),
                            ))
                        } else cancel(owner)
                        released = true
                        if (horizontalDrag && currentEvent.changes.any { it.pressed }) {
                            // End Pager's native drag even if the palm never moves after release.
                            trailingTouch(true)
                            try {
                                while (currentEvent.changes.any { it.pressed }) {
                                    val remaining = awaitPointerEvent(PointerEventPass.Initial)
                                    remaining.changes.forEach { if (it.position != it.previousPosition) it.consume() }
                                }
                            } finally {
                                trailingTouch(false)
                            }
                        }
                        break
                    }
                }
            } finally {
                if (!released) cancel(owner)
            }
        }
    }
}
