package dev.sudharsana.babbleflow.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleMotion
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the orb shows. Shape, icon and colour all change, so no state relies on colour alone. */
enum class MicOrbState { READY, LISTENING, PROCESSING, INSERTED, ERROR, BLOCKED }

/** Test hook: called after every composition of [MicOrb]. Null in production. */
@VisibleForTesting
internal var micOrbCompositionProbe: (() -> Unit)? = null

/** True when the system animator duration scale is 0 (Remove animations). Re-reads when the setting changes. */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    var reduced by remember { mutableStateOf(readReducedMotion(context)) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduced = readReducedMotion(context) }
        }
        runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        }
        onDispose { runCatching { resolver.unregisterContentObserver(observer) } }
    }
    return reduced
}

private fun readReducedMotion(context: android.content.Context): Boolean =
    runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
        .getOrDefault(false)

private const val SQUIRCLE = 0.32f
private const val CIRCLE = 0.5f
private const val LOBES = 8
private val BAR_PATTERN = floatArrayOf(.45f, .75f, .55f, 1f, .6f, .8f, .4f)

/**
 * The shared hero control for the voice keyboard and the recording screen.
 *
 * [level] is a lambda so audio frames never recompose the orb: it is read in a coroutine, smoothed by one [Animatable] (fast rise,
 * slow fall), and the halos and bars read that value only while drawing. Pass `{ state.floatValue }` from a remembered state, not a
 * lambda that captures a fresh value, so the orb stays skippable.
 *
 * The halos draw outside the orb bounds (up to 1.34 times the radius, which is 56 dp for the 84 dp orb). Leave that room around the orb in the parent.
 *
 * The orb adds no click handling when [onClick] is null, so the keyboard can attach its own press and hold input through [modifier].
 * [label] is the action ("Start dictation") and [stateText] is the state ("Listening"); the caller supplies both so they stay localised.
 */
@Composable
fun MicOrb(
    state: MicOrbState,
    label: String,
    stateText: String,
    modifier: Modifier = Modifier,
    size: Dp = 84.dp,
    level: () -> Float = { 0f },
    progress: (() -> Float)? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = state != MicOrbState.BLOCKED,
    reducedMotion: Boolean = rememberReducedMotion(),
) {
    SideEffect { micOrbCompositionProbe?.invoke() }
    val reduced by rememberUpdatedState(reducedMotion)
    val levelNow by rememberUpdatedState(level)
    val progressNow by rememberUpdatedState(progress)
    val colors = MaterialTheme.colorScheme
    val recording = BabbleScribe.colors.recording
    val onRecording = BabbleScribe.colors.onRecording

    // One smoothed level. Read in draw lambdas only.
    val smoothed = remember { Animatable(0f) }
    LaunchedEffect(state) {
        if (state != MicOrbState.LISTENING) { smoothed.snapTo(0f); return@LaunchedEffect }
        snapshotFlow { levelNow().coerceIn(0f, 1f) }.collectLatest { target ->
            when {
                reduced -> smoothed.snapTo(0.5f)
                target > smoothed.value -> smoothed.animateTo(target, spring(stiffness = Spring.StiffnessMedium))
                else -> smoothed.animateTo(target, spring(stiffness = Spring.StiffnessLow))
            }
        }
    }

    val shapeSpec = BabbleMotion.spatial<Float>(reducedMotion)
    val corner by animateFloatAsState(if (state == MicOrbState.LISTENING) CIRCLE else SQUIRCLE, shapeSpec, label = "orb-corner")
    val scallop by animateFloatAsState(if (state == MicOrbState.PROCESSING) 1f else 0f, shapeSpec, label = "orb-scallop")

    val colorSpec = BabbleMotion.effects<Color>(reducedMotion)
    val body by animateColorAsState(
        when (state) {
            MicOrbState.READY, MicOrbState.INSERTED -> colors.primary
            MicOrbState.LISTENING -> recording
            MicOrbState.PROCESSING -> colors.primaryContainer
            MicOrbState.ERROR -> colors.surface
            MicOrbState.BLOCKED -> colors.surfaceVariant
        },
        colorSpec, label = "orb-body",
    )
    val ink = when (state) {
        MicOrbState.READY, MicOrbState.INSERTED -> colors.onPrimary
        MicOrbState.LISTENING -> onRecording
        MicOrbState.PROCESSING -> colors.onPrimaryContainer
        MicOrbState.ERROR -> recording
        MicOrbState.BLOCKED -> colors.onSurfaceVariant
    }

    // The loop exists only while processing and never under reduced motion.
    val spin = if (state == MicOrbState.PROCESSING && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "orb-spin")
        transition.animateFloat(0f, 360f, infiniteRepeatable(tween(3000, easing = LinearEasing), RepeatMode.Restart), label = "orb-angle")
    } else null

    val pop = remember { Animatable(1f) }
    val shake = remember { Animatable(0f) }
    LaunchedEffect(state, reducedMotion) {
        pop.snapTo(1f); shake.snapTo(0f)
        if (reducedMotion) return@LaunchedEffect
        when (state) {
            MicOrbState.INSERTED -> { pop.snapTo(0.6f); pop.animateTo(1f, BabbleMotion.fastSpatial()) }
            MicOrbState.ERROR -> {
                for (target in floatArrayOf(-1f, 1f, -.6f, .6f, 0f)) shake.animateTo(target, tween(24, easing = LinearEasing))
            }
            else -> Unit
        }
    }

    val scallopPath = remember { Path() }
    val statusLabel = stateText
    Box(
        modifier
            .size(size)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
                stateDescription = statusLabel
                if (!enabled) disabled()
            }
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .graphicsLayer { translationX = shake.value * 3.dp.toPx() }
            .drawBehind {
                val radius = this.size.minDimension / 2f
                val centre = Offset(this.size.width / 2f, this.size.height / 2f)
                if (state == MicOrbState.LISTENING && !reduced) {
                    val v = smoothed.value
                    drawCircle(recording.copy(alpha = 0.16f), radius * (1.14f + 0.20f * v), centre)
                    drawCircle(recording.copy(alpha = 0.28f), radius * (1.06f + 0.12f * v), centre)
                }
                if (scallop < 0.99f) {
                    val cornerPx = this.size.minDimension * corner
                    drawRoundRect(
                        body.copy(alpha = body.alpha * (1f - scallop)), Offset.Zero, this.size, CornerRadius(cornerPx, cornerPx),
                    )
                    if (state == MicOrbState.ERROR) {
                        val stroke = 2.dp.toPx()
                        drawRoundRect(
                            recording, Offset(stroke / 2, stroke / 2), Size(this.size.width - stroke, this.size.height - stroke),
                            CornerRadius(cornerPx, cornerPx), style = Stroke(stroke),
                        )
                    }
                }
                if (scallop > 0.01f) {
                    scallopPath.rewind()
                    buildScallop(scallopPath, radius * 0.94f, centre)
                    rotate(spin?.value ?: 0f, centre) { drawPath(scallopPath, body.copy(alpha = body.alpha * scallop)) }
                }
                val p = progressNow?.invoke()
                if (state == MicOrbState.PROCESSING && p != null) {
                    val stroke = 3.dp.toPx()
                    val inset = stroke / 2f + radius * 0.06f
                    drawArc(
                        ink.copy(alpha = 0.85f), -90f, 360f * p.coerceIn(0f, 1f), false,
                        Offset(inset, inset), Size(this.size.width - 2 * inset, this.size.height - 2 * inset),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val iconSize = size * 0.42f
        when (state) {
            MicOrbState.LISTENING -> Canvas(Modifier.size(iconSize)) { drawBars(ink, if (reduced) 0.5f else smoothed.value) }
            MicOrbState.INSERTED -> Icon(Icons.Rounded.Check, null, Modifier.size(iconSize).graphicsLayer { scaleX = pop.value; scaleY = pop.value }, tint = ink)
            MicOrbState.ERROR -> Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(iconSize), tint = ink)
            MicOrbState.BLOCKED -> Icon(Icons.Rounded.Lock, null, Modifier.size(iconSize), tint = ink)
            else -> Icon(Icons.Rounded.Mic, null, Modifier.size(iconSize), tint = ink)
        }
    }
}

/** A rounded 8 lobed outline: radius swings between 0.93 and 1.0 of [radius]. */
private fun buildScallop(path: Path, radius: Float, centre: Offset) {
    val steps = 96
    for (i in 0..steps) {
        val angle = (2 * PI * i / steps).toFloat()
        val r = radius * (0.965f + 0.035f * cos(LOBES * angle))
        val x = centre.x + r * cos(angle)
        val y = centre.y + r * sin(angle)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
}

private fun DrawScope.drawBars(color: Color, level: Float) {
    val count = BAR_PATTERN.size
    val slot = this.size.width / count
    val barWidth = slot * 0.55f
    val gain = 0.3f + 0.7f * level
    BAR_PATTERN.forEachIndexed { i, shape ->
        val h = max(barWidth, this.size.height * min(1f, shape * gain))
        val x = slot * i + (slot - barWidth) / 2f
        drawRoundRect(
            color, Offset(x, (this.size.height - h) / 2f), Size(barWidth, h), CornerRadius(barWidth / 2f, barWidth / 2f),
        )
    }
}
