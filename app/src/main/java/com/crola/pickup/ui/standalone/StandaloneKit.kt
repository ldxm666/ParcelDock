package com.crola.pickup.ui.standalone

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type

/** Tone of a status / notice card: maps to the app's semantic colour pairs. */
enum class Tone { INFO, SUCCESS, DANGER, NEUTRAL }

/**
 * Shared chrome for the two standalone login pages (PDD SMS login, Cainiao built-in fetch).
 * Same paper background, circle back button, eyebrow section labels and hairline cards as the
 * rest of the app — no platform Button / EditText chrome anywhere.
 */
@Composable
fun StandalonePage(
    title: String,
    subtitle: String?,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val c = Tokens.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.paper)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.lg)
                .padding(top = Space.md, bottom = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleIconButton(
                icon = PickupIcons.Back,
                contentDescription = "返回",
                onClick = onBack,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.title, color = c.ink, maxLines = 1)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = Type.meta, color = c.inkFaint, maxLines = 1)
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                trailing()
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().weight(1f),
            contentPadding = PaddingValues(bottom = Space.xxl + 8.dp),
            content = content,
        )
    }
}

/** Eyebrow section label above a card, same rhythm as the 我的 page. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val c = Tokens.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .padding(top = 22.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Type.eyebrow, color = c.inkFaint, modifier = Modifier.weight(1f))
        if (trailing != null) Text(trailing, style = Type.caption, color = c.inkFaint)
    }
}

/** Hairline surface card: 20dp corners, 1dp border, 16dp inner padding. */
@Composable
fun StandaloneCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Tokens.colors
    val shape = RoundedCornerShape(Radius.card)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.hairline, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        if (title != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = Type.bodyStrong, color = c.ink, modifier = Modifier.weight(1f))
                if (trailing != null) trailing()
            }
            Spacer(Modifier.height(10.dp))
        }
        content()
    }
}

/** Coloured status card (info / success / danger / neutral). */
@Composable
fun Notice(text: String, tone: Tone = Tone.NEUTRAL, modifier: Modifier = Modifier) {
    val c = Tokens.colors
    val fg = when (tone) {
        Tone.INFO -> c.info
        Tone.SUCCESS -> c.success
        Tone.DANGER -> c.danger
        Tone.NEUTRAL -> c.inkSoft
    }
    val bg = when (tone) {
        Tone.INFO -> c.infoSoft
        Tone.SUCCESS -> c.successSoft
        Tone.DANGER -> c.dangerSoft
        Tone.NEUTRAL -> c.surfaceAlt
    }
    Text(
        text = text,
        style = Type.meta,
        color = fg,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.plate))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/** Text input in the product's language: rounded 14dp, hairline border, accent focus ring. */
@Composable
fun StandaloneField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 4,
    maxLength: Int? = null,
    enabled: Boolean = true,
) {
    val c = Tokens.colors
    OutlinedTextField(
        value = value,
        onValueChange = { v ->
            onValueChange(if (maxLength != null) v.take(maxLength) else v)
        },
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = singleLine,
        maxLines = maxLines,
        textStyle = Type.body.copy(color = c.ink),
        placeholder = { Text(placeholder, style = Type.body, color = c.inkFaint) },
        shape = RoundedCornerShape(Radius.plate),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = c.ink,
            unfocusedTextColor = c.ink,
            disabledTextColor = c.inkFaint,
            focusedContainerColor = c.surface,
            unfocusedContainerColor = c.surface,
            disabledContainerColor = c.surfaceAlt,
            cursorColor = c.accent,
            focusedBorderColor = c.accent,
            unfocusedBorderColor = c.hairline,
            disabledBorderColor = c.hairline,
            focusedPlaceholderColor = c.inkFaint,
            unfocusedPlaceholderColor = c.inkFaint,
            disabledPlaceholderColor = c.inkFaint,
        ),
    )
}

/** Weak pill action (删除凭证 / 切换) used inside list rows. */
@Composable
fun RowAction(
    label: String,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.94f)
    val shape = remember { RoundedCornerShape(Radius.full) }
    Box(
        modifier = modifier
            .deferredScale(scale)
            .clip(shape)
            .background(c.surfaceAlt.copy(alpha = 0.7f))
            .border(1.dp, c.hairline, shape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 11.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) color else c.inkFaint,
            maxLines = 1,
        )
    }
}

/** Tiny meta chip (kind / 当前 / 已登录) — same shape as TinyTag in the main app. */
@Composable
fun MetaChip(text: String, color: Color, container: Color, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = Type.caption,
        color = color,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(Radius.full))
            .background(container)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
