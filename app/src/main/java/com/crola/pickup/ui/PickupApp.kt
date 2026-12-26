package com.crola.pickup.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.crola.pickup.core.ImportPolicy
import com.crola.pickup.service.ParcelImport
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.detail.DetailScreen
import com.crola.pickup.ui.home.HomeScreen
import com.crola.pickup.ui.mine.MineScreen
import com.crola.pickup.ui.settings.ConfigSheet
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Bottom navigation destinations. Detail is a full-screen overlay above both. */
enum class AppTab(val label: String, val icon: ImageVector) {
    Pickup("取件", PickupIcons.Parcel),
    Mine("我的", PickupIcons.Account),
}

/** Space the pages must reserve under their last row so the floating glass bar never covers content. */
val BottomBarReserve = 104.dp

private val BarPillShape = RoundedCornerShape(Radius.full)

/**
 * Root. One activity, zero LookaheadScope overhead, keep-alive tab & overlay architecture:
 *  1. HomeScreen is permanently mounted (scroll position & compositions preserved),
 *     MineScreen mounts lazily on first visit and stays alive afterwards.
 *  2. The floating frosted bottom bar blurs only the single active page beneath it.
 *  3. DetailScreen slides in as an overlay without tearing down HomeScreen beneath it,
 *     so opening and dismissing detail tickets never rebuilds the list.
 */
@Composable
fun PickupApp(
    controller: PickupController,
    pendingParcelKey: String? = null,
    onConsumedParcelKey: () -> Unit = {},
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var activeDetail by remember { mutableStateOf<ParcelUi?>(null) }
    var lastDetail by remember { mutableStateOf<ParcelUi?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf(AppTab.Pickup) }
    val hazeState = remember { HazeState() }

    LaunchedEffect(Unit) { controller.refresh(initial = true) }

    val context = LocalContext.current
    val rows = controller.allParcels
    if (tab == AppTab.Pickup && !showSettings && activeDetail == null && pendingParcelKey.isNullOrEmpty() &&
        controller.config.autoFetch && rows.isNotEmpty()) {
        LaunchedEffect(lifecycleOwner, rows) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (ParcelImport.enabled(context) && rows.any { ImportPolicy.eligible(it, System.currentTimeMillis()) }) {
                    ParcelImport.consider(context)
                }
            }
        }
    }

    // Support tapping a Live Activity notification to open its parcel directly.
    LaunchedEffect(pendingParcelKey, controller.parcelUis) {
        val key = pendingParcelKey
        if (!key.isNullOrEmpty() && controller.parcelUis.isNotEmpty()) {
            val match = controller.defaultAllUis.firstOrNull { it.key == key }
                ?: controller.parcelUis.firstOrNull { it.key == key }
            if (match != null) {
                tab = AppTab.Pickup
                lastDetail = match
                activeDetail = match
            }
            onConsumedParcelKey()
        }
    }

    // Hooked apps & floating capture write in the background; re-read on resume and on live bus events.
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { controller.refresh(initial = controller.loading, silent = true) }
            }
        }
        val dataListener = {
            scope.launch { controller.refresh(initial = false, silent = true) }
            Unit
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        IngestHandler.addDataListener(dataListener)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            IngestHandler.removeDataListener(dataListener)
        }
    }

    val onOpenParcel = remember {
        { ui: ParcelUi ->
            lastDetail = ui
            activeDetail = ui
        }
    }
    val onCloseDetail = remember { { activeDetail = null } }
    val onOpenSettings = remember { { showSettings = true } }
    val onSelectTab = remember { { next: AppTab -> tab = next } }

    BackHandler(enabled = activeDetail != null) { activeDetail = null }
    BackHandler(enabled = activeDetail == null && tab != AppTab.Pickup) { tab = AppTab.Pickup }

    Box(Modifier.fillMaxSize().background(Tokens.colors.paper)) {
        TabScaffold(
            controller = controller,
            tab = tab,
            onTab = onSelectTab,
            onOpenParcel = onOpenParcel,
            onOpenSettings = onOpenSettings,
            hazeState = hazeState,
            obscured = activeDetail != null,
        )

        AnimatedVisibility(
            visible = activeDetail != null,
            modifier = Modifier.fillMaxSize().zIndex(10f),
            enter = fadeIn(tween(Motion.quick)) +
                slideInHorizontally(tween(Motion.normal, easing = Motion.Emphasized)) { it / 5 },
            exit = fadeOut(tween(Motion.micro)) +
                slideOutHorizontally(tween(Motion.quick, easing = Motion.Exit)) { it / 5 },
        ) {
            val base = activeDetail ?: lastDetail
            val shown = base?.let { cur ->
                val rows = if (controller.selectedUid == null) controller.defaultAllUis else controller.parcelUis
                rows.firstOrNull { it.key == cur.key }
                    ?: rows.singleOrNull { cur.parcel.trackingNo.isNotBlank() && cur.parcel.trackingNo.equals(it.parcel.trackingNo, true) }
                    ?: controller.parcelUis.firstOrNull { it.key == cur.key } ?: cur
            }
            if (shown != null) {
                DetailScreen(
                    item = shown,
                    sourceRows = rows,
                    onBack = onCloseDetail,
                    onChanged = { controller.refresh(silent = true) },
                    onTogglePickedUp = {
                        scope.launch { controller.toggleParcelPickedUp(shown) }
                    },
                    onDelete = {
                        activeDetail = null
                        scope.launch { controller.deleteParcel(shown.key) }
                    },
                )
            }
        }
    }

    if (showSettings) {
        ConfigSheet(controller = controller, onDismiss = { showSettings = false })
    }
}

@Composable
private fun TabScaffold(
    controller: PickupController,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    onOpenParcel: (ParcelUi) -> Unit,
    onOpenSettings: () -> Unit,
    hazeState: HazeState,
    obscured: Boolean,
) {
    val c = Tokens.colors
    // Lazy-mount MineScreen on first visit so cold start pays zero cost for it,
    // then keep both screens alive to eliminate tab-switch destruction/recreation jank.
    var mineMounted by remember { mutableStateOf(tab == AppTab.Mine) }
    if (tab == AppTab.Mine && !mineMounted) mineMounted = true

    val onSwitchToPickup = remember(controller, onTab) {
        { uid: String? ->
            controller.select(uid)
            onTab(AppTab.Pickup)
        }
    }

    val isPickup = tab == AppTab.Pickup
    val pickupAlpha = animateFloatAsState(
        targetValue = if (isPickup) 1f else 0f,
        animationSpec = tween(Motion.micro + 40),
        label = "pickupTabAlpha",
    )
    val mineAlpha = animateFloatAsState(
        targetValue = if (!isPickup) 1f else 0f,
        animationSpec = tween(Motion.micro + 40),
        label = "mineTabAlpha",
    )

    Box(Modifier.fillMaxSize().background(c.paper)) {
        Box(Modifier.fillMaxSize().haze(hazeState)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(if (isPickup) 1f else 0f)
                    .skipPlaceWhenHidden { !isPickup && pickupAlpha.value <= 0.01f }
                    .graphicsLayer { alpha = pickupAlpha.value },
            ) {
                HomeScreen(
                    controller = controller,
                    active = isPickup && !obscured,
                    onOpenParcel = onOpenParcel,
                    onOpenSettings = onOpenSettings,
                    bottomReserve = BottomBarReserve,
                )
            }
            if (mineMounted) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (!isPickup) 1f else 0f)
                        .skipPlaceWhenHidden { isPickup && mineAlpha.value <= 0.01f }
                        .graphicsLayer { alpha = mineAlpha.value },
                ) {
                    MineScreen(
                        controller = controller,
                        onSwitchToPickup = onSwitchToPickup,
                        onOpenSettings = onOpenSettings,
                        bottomReserve = BottomBarReserve,
                    )
                }
            }
        }

        if (!obscured) {
            AppBottomBar(
                selected = tab,
                onSelect = onTab,
                hazeState = hazeState,
                modifier = Modifier.align(Alignment.BottomCenter).zIndex(2f),
            )
        }
    }
}

/**
 * Keeps a tab subtree composed and preserving its LazyListState, while skipping placement
 * (so zero draw, zero hit-testing, and zero Haze blur cost) once completely hidden.
 */
private fun Modifier.skipPlaceWhenHidden(isHidden: () -> Boolean): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) {
        if (!isHidden()) {
            placeable.place(0, 0)
        }
    }
}

/**
 * Floating frosted bar. Indicator offset and press scales are read inside layout/graphicsLayer
 * lambdas so 120Hz spring animations trigger zero recomposition of the glass surface.
 */
@Composable
private fun AppBottomBar(
    selected: AppTab,
    onSelect: (AppTab) -> Unit,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val density = LocalDensity.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val indicatorState = animateFloatAsState(
        targetValue = if (selected == AppTab.Mine) 1f else 0f,
        animationSpec = Motion.settle(damping = 0.78f, stiffness = 560f),
        label = "tabPill",
    )
    // Static glass style, remembered per theme: 12dp blur (=42px on 3.5x QHD+ screen),
    // zero noise, static tint — keeps frosted depth while trimming RenderEffect bandwidth.
    val style = remember(c.surface) {
        HazeStyle(
            Color.Transparent,
            HazeTint(c.surface.copy(alpha = 0.66f)),
            12.dp,
            0f,
            HazeTint(c.surface.copy(alpha = 0.94f)),
        )
    }
    val borderBrush = remember {
        Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.34f), Color.White.copy(alpha = 0.07f)),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = navBottom + 10.dp)
            .height(64.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 12.dp,
                    shape = BarPillShape,
                    ambientColor = Color.Black.copy(alpha = 0.14f),
                    spotColor = Color.Black.copy(alpha = 0.20f),
                )
                .clip(BarPillShape)
                .hazeChild(hazeState, style = style)
                .border(
                    width = 1.dp,
                    brush = borderBrush,
                    shape = BarPillShape,
                )
                .padding(6.dp),
        ) {
            var innerWidth by remember { mutableIntStateOf(0) }
            Box(Modifier.fillMaxSize().onSizeChanged { innerWidth = it.width }) {
                val itemWidthPx = innerWidth / 2f
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset((itemWidthPx * indicatorState.value).roundToInt(), 0) }
                        .width(with(density) { itemWidthPx.toDp() })
                        .height(52.dp)
                        .clip(BarPillShape)
                        .background(c.ink),
                )
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    TabItem(
                        tab = AppTab.Pickup,
                        selected = selected == AppTab.Pickup,
                        onClick = { onSelect(AppTab.Pickup) },
                        modifier = Modifier.weight(1f),
                    )
                    TabItem(
                        tab = AppTab.Mine,
                        selected = selected == AppTab.Mine,
                        onClick = { onSelect(AppTab.Mine) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun TabItem(
    tab: AppTab,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.94f)
    val fg by animateColorAsState(
        targetValue = if (selected) c.paper else c.inkSoft,
        animationSpec = tween(Motion.quick),
        label = "tabFg",
    )
    val iconScale = animateFloatAsState(
        targetValue = if (selected) 1.08f else 1f,
        animationSpec = Motion.settle(damping = 0.65f, stiffness = 700f),
        label = "tabIcon",
    )
    Row(
        modifier = modifier
            .height(52.dp)
            .deferredScale(scale)
            .clip(BarPillShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = tab.icon,
            contentDescription = tab.label,
            tint = fg,
            modifier = Modifier.size(20.dp).deferredScale(iconScale),
        )
        Spacer(Modifier.width(8.dp))
        Text(tab.label, style = Type.bodyStrong, color = fg, maxLines = 1)
    }
}
