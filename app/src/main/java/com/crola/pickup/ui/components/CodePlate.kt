package com.crola.pickup.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.ui.ParcelState
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens

private val RowPlateShape = RoundedCornerShape(Radius.plate)
private val HeroPlateShape = RoundedCornerShape(18.dp)

/**
 * The signature object of the product: a printed label holding one pickup code.
 *
 * Uses a plain [Box] instead of BoxWithConstraints (SubcomposeLayout) so scrolling a
 * LazyColumn never triggers nested subcomposition per row.
 */
@Composable
fun CodePlate(
    code: String,
    modifier: Modifier = Modifier,
    emphasis: Boolean = false,
    struck: Boolean = false,
    state: ParcelState = ParcelState.READY,
    plateWidthDp: Float = 108f,
) {
    val c = Tokens.colors
    val hasCode = code.isNotEmpty()
    val shape = if (emphasis) HeroPlateShape else RowPlateShape
    Box(
        modifier = modifier
            .clip(shape)
            .then(
                if (hasCode) Modifier.background(c.labelBg)
                else Modifier.background(c.labelIdleBg).border(1.dp, c.hairline, shape)
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (!hasCode) {
            val icon = when (state) {
                ParcelState.TRANSIT -> PickupIcons.TransitParcel
                ParcelState.READY -> PickupIcons.Parcel
                ParcelState.PICKED -> PickupIcons.ParcelPicked
            }
            val description = when (state) {
                ParcelState.TRANSIT -> "运输中包裹"
                ParcelState.READY -> "未取件包裹"
                ParcelState.PICKED -> "已取件包裹"
            }
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = c.labelIdle,
                modifier = Modifier.size(if (emphasis) 64.dp else 30.dp),
            )
        } else {
            val density = LocalDensity.current
            val widthDp = if (emphasis) {
                val screenW = LocalConfiguration.current.screenWidthDp.coerceAtMost(640)
                (screenW - 84f).coerceAtLeast(180f)
            } else {
                plateWidthDp
            }
            val (sizeSp, lineHeightSp, spacingSp) = remember(code.length, emphasis, widthDp, density.density, density.fontScale) {
                val horizontalPad = if (emphasis) 18f else 6f
                val cap = if (emphasis) 46f else 24f
                val spacingDp = if (emphasis) 1.6f else 0.4f
                val available = (widthDp - horizontalPad * 2f).coerceAtLeast(20f)
                val sizeDp = (((available / code.length.coerceAtLeast(1)) - spacingDp) / 0.61f)
                    .coerceAtMost(cap)
                    .coerceAtLeast(9f)
                val sSp = with(density) { sizeDp.dp.toSp() }
                val lhSp = (sSp.value * 1.1f).sp
                val spSp = with(density) { spacingDp.dp.toSp() }
                Triple(sSp, lhSp, spSp)
            }
            Text(
                text = code,
                color = c.onLabel,
                fontSize = sizeSp,
                lineHeight = lineHeightSp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = spacingSp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                textDecoration = if (struck) TextDecoration.LineThrough else null,
            )
        }
    }
}

/** Convenience so callers don't have to remember `fillMaxSize` for a plate box. */
@Composable
fun FillCodePlate(
    code: String,
    modifier: Modifier = Modifier,
    emphasis: Boolean = false,
    state: ParcelState = ParcelState.READY,
) {
    CodePlate(code = code, modifier = modifier.fillMaxSize(), emphasis = emphasis, state = state)
}
