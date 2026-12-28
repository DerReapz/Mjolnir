package app.mjolnir.android.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.mjolnir.R
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.offset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import app.mjolnir.android.throwing.FlickSensor
import app.mjolnir.client.Messages

/** The label under the hammer: what the button says in each state. */
fun hammerLabel(phase: ThrowPhase, hasTarget: Boolean, hasSelection: Boolean): String = when {
    !hasTarget -> "Pair a device first"
    phase == ThrowPhase.Armed -> Messages.ARMED
    phase == ThrowPhase.Throwing -> "Throwing…"
    !hasSelection -> Messages.NOTHING_CHOSEN
    else -> Messages.HOLD_TO_SEND
}

/** How far up the finger moves to throw. */
private val SwipeUp = 64.dp

/**
 * One hold of the hammer, from the press at [startY]: follows the finger wherever it goes (off the disc too) until it
 * lifts, and calls [onSwipe] once when it has moved up by [upPx].
 */
class HammerHold(private val startY: Float, private val upPx: Float, private val onSwipe: () -> Unit) {
    private var swiped = false

    /** The finger is at [y], still [pressed] or lifted; returns whether the hold goes on. */
    fun onPointer(y: Float, pressed: Boolean): Boolean {
        if (!swiped && startY - y >= upPx) { // counts on the lifting event too: a fast swipe may have few others
            swiped = true
            onSwipe()
        }
        return pressed
    }
}

/**
 * Press and hold to arm, then swipe up or flick the phone to throw. [sensor] counts flicks only while held; the view model decides
 * whether a press arms (needs a target and a selection). [onCentre] reports the circle's centre in window coordinates.
 */
@Composable
fun HammerButton(
    vm: ThrowViewModel, sensor: FlickSensor, phase: ThrowPhase, hasTarget: Boolean, hasSelection: Boolean, flight: HammerFlight,
    modifier: Modifier = Modifier, compact: Boolean = false, onCentre: (Offset) -> Unit = {},
) {
    val view = LocalView.current
    val enabled = hasTarget
    val currentVm by rememberUpdatedState(vm)
    val currentSensor by rememberUpdatedState(sensor)
    val armedNow = phase == ThrowPhase.Armed

    val gesture = Modifier
        .onGloballyPositioned { onCentre(it.boundsInWindow().center) }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                currentVm.onHoldStart()
                val armed = currentVm.state.value.phase == ThrowPhase.Armed
                if (armed) {
                    currentSensor.start()
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                try {
                    val hold = HammerHold(down.position.y, SwipeUp.toPx()) {
                        if (currentVm.state.value.phase == ThrowPhase.Armed) {
                            currentVm.onFlick()
                            currentSensor.stop()
                            confirmHaptic(view)
                        }
                    }
                    down.consume()
                    while (true) {
                        val finger = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        val held = hold.onPointer(finger.position.y, finger.pressed)
                        finger.consume() // the hold is the hammer's: nothing around it scrolls
                        if (!held) break
                    }
                } finally { // also runs when this coroutine is cancelled mid-hold (e.g. `enabled` flips)
                    if (armed) {
                        currentSensor.stop()
                        currentVm.onHoldEnd()
                    }
                }
            }
        }
    HammerDisc(hammerLabel(phase, hasTarget, hasSelection), enabled, armed = phase == ThrowPhase.Armed, restAlpha = flight.restAlpha.value, modifier, gesture, compact)
}

/** The look of the hammer button: a 176 dp disc ([compact]: 112 dp) with an accent border and a glow ring, and its label below. */
@Composable
fun HammerDisc(label: String, enabled: Boolean, armed: Boolean, restAlpha: Float, modifier: Modifier = Modifier, disc: Modifier = Modifier, compact: Boolean = false) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp)) {
        Box(
            Modifier.size(if (compact) 126.dp else 196.dp).background(if (armed) Forge.AccentGlow.copy(alpha = 0.3f) else Forge.AccentGlow, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(if (compact) 112.dp else 176.dp)
                    .then(disc)
                    .background(Forge.Surface, CircleShape)
                    .border(3.dp, if (!enabled) Forge.Border else if (armed) Forge.AccentPressed else Forge.Accent, CircleShape)
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                HammerImage(Modifier.size(if (compact) 76.dp else 120.dp).alpha(restAlpha))
            }
        }
        Text(label, style = MaterialTheme.typography.titleMedium.copy(letterSpacing = 0.5.sp), textAlign = TextAlign.Center)
    }
}

/** The white hammer, for the dark Forge surfaces. */
@Composable
fun HammerImage(modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.hammer_white), contentDescription = null, modifier = modifier)
}

/** The haptic for a registered flick: CONFIRM on API 30+, LONG_PRESS before. */
fun confirmHaptic(view: android.view.View) {
    view.performHapticFeedback(
        if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS,
    )
}

/** Animation state shared by the resting hammer in the button and the [FlyingHammer] overlay. */
class HammerFlight(val progress: Animatable<Float, *>, val restAlpha: Animatable<Float, *>)

@Composable
fun rememberHammerFlight(phase: ThrowPhase): HammerFlight {
    val flight = remember { HammerFlight(Animatable(0f), Animatable(1f)) }
    LaunchedEffect(phase == ThrowPhase.Throwing) {
        if (phase == ThrowPhase.Throwing) {
            flight.restAlpha.snapTo(0f) // the resting hammer is the one that flies
            flight.progress.snapTo(0f)
            flight.progress.animateTo(1f, tween(400))
        } else {
            flight.progress.snapTo(0f)
            flight.restAlpha.animateTo(1f, tween(250)) // fades back in at rest
        }
    }
    return flight
}

/**
 * The flying hammer, drawn at the root of the throw screen (outside the button's clipped surface): 400 ms from the
 * button up past the top edge, 0 to 720 degrees. [start] is the resting hammer's centre (the button's centre) in this
 * overlay's coordinates, measured from the button's layout; null until the button has been laid out. Takes no
 * pointer input.
 */
@Composable
fun FlyingHammer(flight: HammerFlight, phase: ThrowPhase, start: Offset?, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val screenHeightPx = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    if (phase != ThrowPhase.Throwing || flight.progress.value >= 1f || start == null) return
    val halfPx = with(density) { 60.dp.roundToPx() }
    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .offset { IntOffset(start.x.roundToInt() - halfPx, start.y.roundToInt() - halfPx) }
                .size(120.dp)
                .graphicsLayer {
                    clip = false
                    translationY = -screenHeightPx * flight.progress.value
                    rotationZ = 720f * flight.progress.value
                },
            contentAlignment = Alignment.Center,
        ) { HammerImage(Modifier.size(120.dp)) }
    }
}
