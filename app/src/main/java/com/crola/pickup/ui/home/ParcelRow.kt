package com.crola.pickup.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crola.pickup.ui.ParcelUi
import com.crola.pickup.ui.appColor
import com.crola.pickup.ui.components.CodePlate
import com.crola.pickup.ui.components.StatusPill
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type

/**
 * One parcel row. Consumes pre-computed [ParcelUi] fields (zero regex, zero DateFormat)
 * and defers press scale + highlight tint to the graphicsLayer / draw phases so touch
 * feedback and list scrolling cause zero recomposition.
 */
@Composable
fun ParcelRow(
    item: ParcelUi,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val parcel = item.parcel
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.975f)
    val pressed by interaction.collectIsPressedAsState()
    val bgState = animateColorAsState(
        targetValue = if (pressed) c.surfaceAlt.copy(alpha = 0.5f) else Color.Transparent,
        animationSpec = tween(Motion.micro),
        label = "rowBg",
    )
    Column(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .deferredScale(scale)
                .drawBehind {
                    val bg = bgState.value
                    if (bg.alpha > 0f) drawRect(bg)
                }
                .clickable(interactionSource = interaction, indication = null) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onOpen()
                }
                .padding(horizontal = Space.xl, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CodePlate(
                code = parcel.pickupCode,
                modifier = Modifier.size(100.dp, 52.dp),
                struck = item.isPickedUp,
                state = item.state,
                plateWidthDp = 100f,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.placeLine,
                        style = Type.bodyStrong,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(state = item.state, label = item.displayStatus)
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(appColor(parcel.app, c)))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = item.metaLine,
                        style = Type.caption,
                        color = c.inkSoft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (parcel.shelf.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Text(parcel.shelf, style = Type.monoSmall, color = c.inkSoft, maxLines = 1)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = item.formattedTime,
                        style = Type.monoSmall,
                        color = c.inkFaint,
                        maxLines = 1,
                    )
                }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl)
                .height(1.dp)
                .background(c.hairline),
        )
    }
}
