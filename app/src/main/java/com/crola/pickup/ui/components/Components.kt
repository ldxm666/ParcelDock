package com.crola.pickup.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.crola.pickup.model.Parcel
import com.crola.pickup.ui.ParcelState
import com.crola.pickup.ui.appColor
import com.crola.pickup.ui.displayStatus
import com.crola.pickup.ui.state
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type

private val ActionButtonShape = RoundedCornerShape(16.dp)
private val PillShape = RoundedCornerShape(Radius.full)
private val DialogShape = RoundedCornerShape(Radius.dialog)

/**
 * Deferred press-scale State. Read inside `graphicsLayer { val s = state.value; ... }` so
 * spring frames never trigger recomposition of the host composable.
 */
@Composable
fun rememberPressScaleState(
    interaction: MutableInteractionSource,
    pressed: Float = 0.96f,
): State<Float> {
    val isPressed by interaction.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (isPressed) pressed else 1f,
        animationSpec = Motion.press(),
        label = "pressScale",
    )
}

/** Applies a deferred graphicsLayer press scale (zero recomposition per frame). */
fun Modifier.deferredScale(scaleState: State<Float>): Modifier =
    graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }

/** Legacy helper kept for callers; prefer [rememberPressScaleState] + [deferredScale]. */
@Composable
fun pressScale(interaction: MutableInteractionSource, pressed: Float = 0.96f): Float =
    rememberPressScaleState(interaction, pressed).value

/** 42dp circular icon action with a 1-live-dp press shrink and colour states. */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.9f)
    val bg by animateColorAsState(if (active) c.accentSoft else c.surface, tween(Motion.quick), label = "iconBg")
    val tint by animateColorAsState(if (active) c.accent else c.ink, tween(Motion.quick), label = "iconTint")
    Box(
        modifier = modifier
            .size(42.dp)
            .deferredScale(scale)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, c.hairline, CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else c.inkFaint,
            modifier = Modifier.size(19.dp),
        )
    }
}

/** Circle button whose glyph morphs with a scale cross-fade — search ⇄ close, copy ⇄ check. */
@Composable
fun MorphCircleButton(
    active: Boolean,
    idleIcon: ImageVector,
    activeIcon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.9f)
    val bg by animateColorAsState(if (active) c.accentSoft else c.surface, tween(Motion.quick), label = "morphBg")
    val tint by animateColorAsState(if (active) c.accent else c.ink, tween(Motion.quick), label = "morphTint")
    Box(
        modifier = modifier
            .size(42.dp)
            .deferredScale(scale)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, c.hairline, CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = active,
            transitionSpec = {
                (fadeIn(tween(Motion.quick)) + scaleIn(initialScale = 0.6f)) togetherWith
                    (fadeOut(tween(Motion.micro)) + scaleOut(targetScale = 0.6f))
            },
            label = "morphIcon",
        ) { on ->
            Icon(
                imageVector = if (on) activeIcon else idleIcon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

/** Filled or outlined 52dp action; ink-on-paper for primary, hairline surface for secondary. */
@Composable
fun ActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = true,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.965f)
    val bg = when {
        danger -> if (enabled) c.danger else c.surfaceAlt
        primary -> if (enabled) c.ink else c.surfaceAlt
        else -> c.surface
    }
    val fg = when {
        danger -> if (enabled) c.onDanger else c.inkFaint
        primary -> if (enabled) c.paper else c.inkFaint
        else -> if (enabled) c.ink else c.inkFaint
    }
    Row(
        modifier = modifier
            .height(52.dp)
            .deferredScale(scale)
            .clip(ActionButtonShape)
            .background(bg)
            .border(1.dp, if (primary || danger) Color.Transparent else c.hairline, ActionButtonShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = label,
            style = Type.bodyStrong,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun AnimatedCounter(value: Int, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val animated by androidx.compose.animation.core.animateIntAsState(
        targetValue = value,
        animationSpec = tween(durationMillis = 320, easing = Motion.Emphasized),
        label = "counter",
    )
    Text(text = animated.toString(), style = style, color = color, modifier = modifier, maxLines = 1)
}

@Composable
fun AppDot(app: String, size: Dp = 6.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(appColor(app, Tokens.colors)))
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Tokens.colors.hairline))
}

/** Dashed rule — the perforation line of a printed label. */
@Composable
fun DashedLine(modifier: Modifier = Modifier, color: Color = Tokens.colors.hairline) {
    Canvas(modifier.fillMaxWidth().height(1.dp)) {
        drawLine(
            color = color,
            start = Offset(0f, 0f),
            end = Offset(size.width, 0f),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()), 0f),
        )
    }
}

@Composable
fun TinyTag(text: String, color: Color, container: Color, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = Type.caption,
        color = color,
        maxLines = 1,
        modifier = modifier
            .clip(PillShape)
            .background(container)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** Running shimmer for skeleton rows; one transition shared by every block on screen. */
@Composable
fun rememberShimmer(): Brush {
    val c = Tokens.colors
    val transition = rememberInfiniteTransition(label = "shimmer")
    val x by transition.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(tween(1350, easing = LinearEasing)),
        label = "shimmerX",
    )
    return Brush.linearGradient(
        colors = listOf(c.surfaceAlt.copy(alpha = 0.45f), c.surfaceAlt, c.surfaceAlt.copy(alpha = 0.45f)),
        start = Offset(x * 1000f, 0f),
        end = Offset(x * 1000f + 460f, 0f),
    )
}

private val LogoBarWidths = floatArrayOf(0.08f, 0.05f, 0.11f, 0.05f, 0.07f)

/** Product logomark: an ink tile holding a printed label strip with bars. */
@Composable
fun LogoMark(modifier: Modifier = Modifier) {
    val c = Tokens.colors
    Canvas(modifier) {
        val r = size.minDimension * 0.3f
        drawRoundRect(color = c.ink, cornerRadius = CornerRadius(r, r))
        val l = size.width * 0.24f
        val t = size.height * 0.31f
        val w = size.width * 0.52f
        val h = size.height * 0.38f
        drawRoundRect(
            color = c.onLabel,
            topLeft = Offset(l, t),
            size = Size(w, h),
            cornerRadius = CornerRadius(size.minDimension * 0.08f, size.minDimension * 0.08f),
        )
        val barColor = c.ink
        val by = t + h * 0.26f
        val bh = h * 0.48f
        var x = l + w * 0.14f
        for (ww in LogoBarWidths) {
            val bw = w * ww
            drawRect(color = barColor, topLeft = Offset(x, by), size = Size(bw, bh))
            x += bw + w * 0.055f
        }
    }
}

/** Generic destructive confirmation, damped in with a spring and out with a fade. */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    confirmIcon: ImageVector = Icons.Filled.Delete,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val c = Tokens.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shown = remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { shown.value = true }
        val scaleState = animateFloatAsState(
            targetValue = if (shown.value) 1f else 0.93f,
            animationSpec = Motion.settle(damping = 0.78f, stiffness = 460f),
            label = "dialogScale",
        )
        val alphaState = animateFloatAsState(
            targetValue = if (shown.value) 1f else 0f,
            animationSpec = tween(Motion.quick),
            label = "dialogAlpha",
        )
        Box(
            modifier = Modifier.fillMaxWidth().padding(28.dp),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.layout.Column(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val s = scaleState.value
                        scaleX = s
                        scaleY = s
                        alpha = alphaState.value
                    }
                    .clip(DialogShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, DialogShape)
                    .padding(22.dp),
            ) {
                Text(title, style = Type.title, color = c.ink)
                Spacer(Modifier.height(10.dp))
                Text(
                    message,
                    style = Type.meta,
                    color = c.inkSoft,
                )
                Spacer(Modifier.height(22.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        label = "取消",
                        onClick = onDismiss,
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = confirmLabel,
                        icon = confirmIcon,
                        onClick = onConfirm,
                        danger = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * Status capsule using pre-computed [state] and [label] — zero regex or string scanning
 * during composition or list scrolling.
 */
@Composable
fun StatusPill(state: ParcelState, label: String, modifier: Modifier = Modifier) {
    val c = Tokens.colors
    val fg = when (state) {
        ParcelState.READY -> c.danger
        ParcelState.TRANSIT -> c.info
        ParcelState.PICKED -> c.success
    }
    val bg = when (state) {
        ParcelState.READY -> c.dangerSoft
        ParcelState.TRANSIT -> c.infoSoft
        ParcelState.PICKED -> c.successSoft
    }
    Row(
        modifier = modifier
            .clip(PillShape)
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(fg))
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Convenience overload when only a raw [Parcel] is available. */
@Composable
fun StatusPill(parcel: Parcel, modifier: Modifier = Modifier) {
    val computed = remember(parcel) {
        val st = parcel.state()
        st to parcel.displayStatus(st)
    }
    StatusPill(state = computed.first, label = computed.second, modifier = modifier)
}
