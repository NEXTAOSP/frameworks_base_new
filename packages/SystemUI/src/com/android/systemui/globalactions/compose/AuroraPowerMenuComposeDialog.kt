/*
 * Copyright (C) 2025-2026 RisingOS Revived Android Project
 * Copyright (C) 2026 The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.globalactions.compose

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.PowerManager
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.android.systemui.globalactions.GlobalActionsDialogLite.Action
import com.android.systemui.prism.PrismGlassParams
import com.android.systemui.prism.prismSurfaceGlass
import com.android.systemui.prism.rememberPrismPowerMenuGlassParams
import com.android.systemui.res.R
import com.android.systemui.statusbar.BlurUtils
import kotlin.math.max
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

private const val PREFS_NAME = "aurora_power_menu_layout"
private const val KEY_ACTIVE_TILES = "active_tiles"
private const val KEY_ACTIVE_TILES_LAND = "active_tiles_land"

data class PowerMenuTileConfig(
    val id: String,
    val spanCols: Int = 1,
    val spanRows: Int = 1,
    val position: Int = 0,
)

private data class PowerMenuGridPlacement(
    val config: PowerMenuTileConfig,
    val col: Int,
    val row: Int,
)

private enum class PowerMenuViewState {
    GRID,
    RESTART_OPTIONS,
    CONFIRMATION,
}

private data class PendingConfirmation(
    val label: String,
    val icon: ImageVector,
    val accentColor: Color,
    val onConfirm: () -> Unit,
)

private data class RestartOptionItem(
    val id: String,
    val titleRes: Int,
    val subtitleRes: Int,
    val confirmLabelRes: Int,
    val icon: ImageVector,
    val reason: String?,
    val isSystemUi: Boolean = false,
)

class AuroraPowerMenuComposeDialog(
    context: Context,
    private val actions: List<Action>,
    private val showAdvancedRestart: Boolean,
    private val onActionClick: (Action) -> Unit,
    private val onActionLongClick: (Action) -> Boolean,
    private val onReboot: (String?) -> Unit,
    private val onRestartSystemUi: () -> Unit,
    private val onDismissCallback: () -> Unit,
    private val blurUtils: BlurUtils?,
) : Dialog(context, R.style.Theme_SystemUI_Dialog_GlobalActions),
    LifecycleOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(savedInstanceState)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        val useGlass = AuroraPowerMenuConfig.useGlass(context)
        val dimAlpha = AuroraPowerMenuConfig.dimAlpha(context)
        val supportsBlur = useGlass && (
            blurUtils?.supportsBlursOnWindows()
                ?: com.android.systemui.shared.system.BlurUtils.isVolumeAndPowerBlurEnabled()
        )

        window?.apply {
            setType(WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY)
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.CENTER)
            addFlags(
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                    WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            val lp = attributes
            lp.title = "AuroraPowerMenuDialog"
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            if (supportsBlur) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                val prismBlur = AuroraPowerMenuConfig.resolveGlassParams(context)?.blurRadiusDp
                val blurPx = if (prismBlur != null) {
                    (prismBlur.coerceAtLeast(16f) * context.resources.displayMetrics.density)
                        .roundToInt()
                } else {
                    context.resources.getDimensionPixelSize(R.dimen.max_window_blur_radius)
                }
                lp.blurBehindRadius = blurPx
                lp.dimAmount = dimAlpha
            } else {
                lp.dimAmount = max(dimAlpha, 0.55f)
            }
            attributes = lp
            decorView.setViewTreeLifecycleOwner(this@AuroraPowerMenuComposeDialog)
            decorView.setViewTreeSavedStateRegistryOwner(this@AuroraPowerMenuComposeDialog)
        }

        val composeView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@AuroraPowerMenuComposeDialog)
            setViewTreeSavedStateRegistryOwner(this@AuroraPowerMenuComposeDialog)
            setContent {
                AuroraPowerMenuTheme {
                    AuroraPowerMenuScreen(
                        actions = actions,
                        showAdvancedRestart = showAdvancedRestart,
                        onActionClick = { action ->
                            dismiss()
                            onActionClick(action)
                        },
                        onActionLongClick = { action ->
                            val handled = onActionLongClick(action)
                            if (handled) dismiss()
                            handled
                        },
                        onReboot = { reason ->
                            dismiss()
                            onReboot(reason)
                        },
                        onRestartSystemUi = {
                            dismiss()
                            onRestartSystemUi()
                        },
                        onDismiss = { dismiss() },
                    )
                }
            }
        }
        setContentView(composeView)
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onStop() {
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        super.onStop()
    }

    override fun dismiss() {
        super.dismiss()
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED &&
            lifecycleRegistry.currentState != Lifecycle.State.INITIALIZED
        ) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        onDismissCallback()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            dismiss()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

@Composable
private fun AuroraPowerMenuTheme(content: @Composable () -> Unit) {
    val isDark = isSystemInDarkTheme()
    val prismAccent = remember { AuroraPowerMenuConfig.prismAccentColor()?.let { Color(it) } }
    val primary = prismAccent ?: colorResource(
        if (isDark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
    )
    val onPrimary = colorResource(
        if (isDark) android.R.color.system_accent1_800 else android.R.color.system_accent1_0
    )
    val primaryContainer = colorResource(
        if (isDark) android.R.color.system_accent1_700 else android.R.color.system_accent1_100
    )
    val onPrimaryContainer = colorResource(
        if (isDark) android.R.color.system_accent1_100 else android.R.color.system_accent1_900
    )
    val surface = colorResource(
        if (isDark) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50
    )
    val surfaceContainer = colorResource(
        if (isDark) android.R.color.system_neutral1_800 else android.R.color.system_neutral1_100
    )
    val surfaceContainerHigh = colorResource(
        if (isDark) android.R.color.system_neutral1_700 else android.R.color.system_neutral1_200
    )
    val onSurface = colorResource(
        if (isDark) android.R.color.system_neutral1_50 else android.R.color.system_neutral1_900
    )
    val onSurfaceVariant = colorResource(
        if (isDark) android.R.color.system_neutral1_300 else android.R.color.system_neutral1_600
    )

    val scheme = if (isDark) {
        darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            surface = surface,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceContainerHigh,
            onSurface = onSurface,
            onSurfaceVariant = onSurfaceVariant,
            error = Color(0xFFFFB4AB),
            errorContainer = Color(0xFF93000A),
            onErrorContainer = Color(0xFFFFDAD6),
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            surface = surface,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceContainerHigh,
            onSurface = onSurface,
            onSurfaceVariant = onSurfaceVariant,
            error = Color(0xFFBA1A1A),
            errorContainer = Color(0xFFFFDAD6),
            onErrorContainer = Color(0xFF410002),
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun AuroraPowerMenuScreen(
    actions: List<Action>,
    showAdvancedRestart: Boolean,
    onActionClick: (Action) -> Unit,
    onActionLongClick: (Action) -> Boolean,
    onReboot: (String?) -> Unit,
    onRestartSystemUi: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val visualStyle = remember(context) { AuroraPowerMenuConfig.visualStyle(context) }
    val columns = remember(context) { AuroraPowerMenuConfig.columns(context) }
    val slideToConfirm = remember(context) { AuroraPowerMenuConfig.slideToConfirm(context) }
    val showEditButton = remember(context) { AuroraPowerMenuConfig.showEditButton(context) }
    val cornerDp = remember(context) { AuroraPowerMenuConfig.cornerRadiusDp(context) }
    val useGlass = remember(context) { AuroraPowerMenuConfig.useGlass(context) }
    val glassParams = if (useGlass) rememberPrismPowerMenuGlassParams() else null

    val actionMap = remember(actions) {
        actions.associateBy { stableActionId(it, context) }
    }
    val allIds = remember(actionMap) { actionMap.keys.toList() }

    var activeTiles by remember(isLandscape, allIds, columns) {
        mutableStateOf(loadTileLayout(context, isLandscape, allIds, columns))
    }
    var isEditMode by remember { mutableStateOf(false) }
    var viewState by remember { mutableStateOf(PowerMenuViewState.GRID) }
    var pendingConfirmation by remember { mutableStateOf<PendingConfirmation?>(null) }

    LaunchedEffect(activeTiles, isLandscape) {
        saveTileLayout(context, isLandscape, activeTiles)
    }

    val containerShape = RoundedCornerShape(cornerDp.dp)
    val containerModifier = Modifier
        .widthIn(max = if (isLandscape) 520.dp else 390.dp)
        .fillMaxWidth(if (isLandscape) 0.72f else 0.90f)
        .clip(containerShape)
        .then(
            when (visualStyle) {
                AuroraPowerMenuConfig.STYLE_MINIMAL_OUTLINE ->
                    Modifier
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
                        .border(1.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f), containerShape)
                AuroraPowerMenuConfig.STYLE_PRISM_GLASS ->
                    if (glassParams != null) {
                        Modifier
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.48f))
                            .prismSurfaceGlass(
                                shape = containerShape,
                                params = glassParams,
                                cornerRadiusOverrideDp = cornerDp.toFloat(),
                            )
                    } else {
                        Modifier
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.86f))
                            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f), containerShape)
                    }
                else ->
                    Modifier.background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f))
            }
        )
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {},
        )
        .padding(18.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(modifier = containerModifier) {
            AnimatedContent(
                targetState = viewState,
                transitionSpec = {
                    (fadeIn() + scaleIn(initialScale = 0.95f)) togetherWith
                        (fadeOut() + scaleOut(targetScale = 0.95f))
                },
                label = "powerMenuView",
            ) { state ->
                when (state) {
                    PowerMenuViewState.GRID -> {
                        PowerMenuGridContent(
                            actionMap = actionMap,
                            activeTiles = activeTiles,
                            columns = columns,
                            isEditMode = isEditMode,
                            showEditButton = showEditButton,
                            visualStyle = visualStyle,
                            cornerDp = cornerDp,
                            glassParams = glassParams,
                            onToggleEdit = { isEditMode = !isEditMode },
                            onResetLayout = {
                                activeTiles = defaultTileLayout(allIds, columns)
                            },
                            onTilesChanged = { activeTiles = it },
                            onActionTap = { id, action ->
                                handlePowerMenuActionTap(
                                    context = context,
                                    id = id,
                                    action = action,
                                    showAdvancedRestart = showAdvancedRestart,
                                    slideToConfirm = slideToConfirm,
                                    onOpenRestartOptions = {
                                        viewState = PowerMenuViewState.RESTART_OPTIONS
                                    },
                                    onRequestConfirm = { confirm ->
                                        pendingConfirmation = confirm
                                        viewState = PowerMenuViewState.CONFIRMATION
                                    },
                                    onDirectExecute = { onActionClick(action) },
                                )
                            },
                            onActionLongPress = { action -> onActionLongClick(action) },
                        )
                    }

                    PowerMenuViewState.RESTART_OPTIONS -> {
                        RestartOptionsContent(
                            visualStyle = visualStyle,
                            cornerDp = cornerDp,
                            glassParams = glassParams,
                            slideToConfirm = slideToConfirm,
                            onBack = { viewState = PowerMenuViewState.GRID },
                            onSelectOption = { opt ->
                                val execute: () -> Unit = {
                                    if (opt.isSystemUi) onRestartSystemUi() else onReboot(opt.reason)
                                }
                                if (slideToConfirm) {
                                    pendingConfirmation = PendingConfirmation(
                                        label = context.getString(opt.confirmLabelRes),
                                        icon = opt.icon,
                                        accentColor = Color(0xFF42A5F5),
                                        onConfirm = execute,
                                    )
                                    viewState = PowerMenuViewState.CONFIRMATION
                                } else {
                                    execute()
                                }
                            },
                        )
                    }

                    PowerMenuViewState.CONFIRMATION -> {
                        val confirm = pendingConfirmation
                        if (confirm != null) {
                            ConfirmationSliderContent(
                                confirmation = confirm,
                                cornerDp = cornerDp,
                                onCancel = {
                                    pendingConfirmation = null
                                    viewState = PowerMenuViewState.GRID
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun handlePowerMenuActionTap(
    context: Context,
    id: String,
    action: Action,
    showAdvancedRestart: Boolean,
    slideToConfirm: Boolean,
    onOpenRestartOptions: () -> Unit,
    onRequestConfirm: (PendingConfirmation) -> Unit,
    onDirectExecute: () -> Unit,
) {
    when {
        id == "restart" && showAdvancedRestart -> onOpenRestartOptions()
        id == "power" && slideToConfirm -> {
            onRequestConfirm(
                PendingConfirmation(
                    label = context.getString(R.string.aurora_power_menu_confirm_power_off),
                    icon = Icons.Rounded.PowerSettingsNew,
                    accentColor = Color(0xFFEF5350),
                    onConfirm = onDirectExecute,
                )
            )
        }
        id == "restart" && slideToConfirm -> {
            onRequestConfirm(
                PendingConfirmation(
                    label = context.getString(R.string.aurora_power_menu_confirm_restart),
                    icon = Icons.Rounded.RestartAlt,
                    accentColor = Color(0xFF42A5F5),
                    onConfirm = onDirectExecute,
                )
            )
        }
        else -> onDirectExecute()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PowerMenuGridContent(
    actionMap: Map<String, Action>,
    activeTiles: List<PowerMenuTileConfig>,
    columns: Int,
    isEditMode: Boolean,
    showEditButton: Boolean,
    visualStyle: Int,
    cornerDp: Int,
    glassParams: PrismGlassParams?,
    onToggleEdit: () -> Unit,
    onResetLayout: () -> Unit,
    onTilesChanged: (List<PowerMenuTileConfig>) -> Unit,
    onActionTap: (String, Action) -> Unit,
    onActionLongPress: (Action) -> Boolean,
) {
    val activeIds = remember(activeTiles) { activeTiles.map { it.id }.toSet() }
    val inactiveIds = remember(actionMap, activeIds) {
        actionMap.keys.filter { it !in activeIds }
    }

    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(
                    if (isEditMode) R.string.aurora_power_menu_arrange_tiles
                    else R.string.aurora_power_menu_title
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isEditMode) {
                    TextButton(onClick = onResetLayout) {
                        Text(
                            text = stringResource(R.string.aurora_power_menu_reset_layout),
                            fontSize = 13.sp,
                        )
                    }
                }
                if (showEditButton) {
                    IconButton(onClick = onToggleEdit, modifier = Modifier.size(36.dp)) {
                        Icon(
                            imageVector = if (isEditMode) Icons.Rounded.Check else Icons.Rounded.Edit,
                            contentDescription = stringResource(
                                if (isEditMode) R.string.aurora_power_menu_done
                                else R.string.aurora_power_menu_edit
                            ),
                            tint = if (isEditMode) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        // Interactive draggable & resizable grid
        DraggablePowerGrid(
            tiles = activeTiles,
            actionMap = actionMap,
            columns = columns,
            isEditMode = isEditMode,
            visualStyle = visualStyle,
            cornerDp = cornerDp,
            glassParams = glassParams,
            onTilesChanged = onTilesChanged,
            onActionTap = onActionTap,
            onActionLongPress = onActionLongPress,
        )

        // Inactive actions tray in Edit Mode
        if (isEditMode && inactiveIds.isNotEmpty()) {
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.aurora_power_menu_add_actions),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val context = LocalContext.current
                inactiveIds.forEach { id ->
                    val action = actionMap[id] ?: return@forEach
                    val label = actionLabel(action, context)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.8f),
                        modifier = Modifier.clickable {
                            val next = activeTiles + PowerMenuTileConfig(
                                id = id,
                                spanCols = 1,
                                spanRows = 1,
                                position = activeTiles.size,
                            )
                            onTilesChanged(next)
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = label,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DraggablePowerGrid(
    tiles: List<PowerMenuTileConfig>,
    actionMap: Map<String, Action>,
    columns: Int,
    isEditMode: Boolean,
    visualStyle: Int,
    cornerDp: Int,
    glassParams: PrismGlassParams?,
    onTilesChanged: (List<PowerMenuTileConfig>) -> Unit,
    onActionTap: (String, Action) -> Unit,
    onActionLongPress: (Action) -> Boolean,
) {
    val density = LocalDensity.current
    val view = LocalView.current
    val gapDp = 10.dp
    val cellHeightDp = 76.dp
    val placements = remember(tiles, columns) { calculateGridPositions(tiles, columns) }
    val totalRows = remember(placements) {
        (placements.maxOfOrNull { it.row + it.config.spanRows } ?: 1).coerceAtLeast(1)
    }

    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val totalWidthPx = with(density) { maxWidth.toPx() }
        val gapPx = with(density) { gapDp.toPx() }
        val cellWidthPx = (totalWidthPx - gapPx * (columns - 1)) / columns
        val cellWidthDp = with(density) { cellWidthPx.toDp() }
        val cellHeightPx = with(density) { cellHeightDp.toPx() }
        val totalHeightDp = cellHeightDp * totalRows + gapDp * (totalRows - 1)

        Box(modifier = Modifier.fillMaxWidth().height(totalHeightDp)) {
            placements.forEach { placement ->
                val tile = placement.config
                val action = actionMap[tile.id] ?: return@forEach
                val isDragging = draggingId == tile.id
                val targetX: Dp = (cellWidthDp + gapDp) * placement.col
                val targetY: Dp = (cellHeightDp + gapDp) * placement.row
                val animX by animateDpAsState(targetX, spring(stiffness = 500f), label = "tileX")
                val animY by animateDpAsState(targetY, spring(stiffness = 500f), label = "tileY")
                val tileWidth = cellWidthDp * tile.spanCols + gapDp * (tile.spanCols - 1)
                val tileHeight = cellHeightDp * tile.spanRows + gapDp * (tile.spanRows - 1)
                val dragScale by animateFloatAsState(if (isDragging) 1.05f else 1f, label = "scale")

                val tileCorner = (cornerDp - 4).coerceAtLeast(10)
                val tileShape = RoundedCornerShape(tileCorner.dp)
                val isDestructive = tile.id == "power" || tile.id == "emergency"
                val baseTileBg = when {
                    isDestructive -> MaterialTheme.colorScheme.errorContainer
                    tile.id == "restart" -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                }
                val tileContentColor = when {
                    isDestructive -> MaterialTheme.colorScheme.onErrorContainer
                    tile.id == "restart" -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSurface
                }

                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = with(density) { animX.roundToPx() } +
                                    if (isDragging) dragOffset.x.roundToInt() else 0,
                                y = with(density) { animY.roundToPx() } +
                                    if (isDragging) dragOffset.y.roundToInt() else 0,
                            )
                        }
                        .size(tileWidth, tileHeight)
                        .zIndex(if (isDragging) 10f else 1f)
                        .scale(dragScale)
                        .clip(tileShape)
                        .then(
                            when (visualStyle) {
                                AuroraPowerMenuConfig.STYLE_MINIMAL_OUTLINE ->
                                    Modifier
                                        .background(baseTileBg.copy(alpha = 0.35f))
                                        .border(1.dp, tileContentColor.copy(alpha = 0.28f), tileShape)
                                AuroraPowerMenuConfig.STYLE_PRISM_GLASS ->
                                    if (glassParams != null) {
                                        Modifier
                                            .background(baseTileBg.copy(alpha = 0.56f))
                                            .prismSurfaceGlass(
                                                shape = tileShape,
                                                params = glassParams,
                                                cornerRadiusOverrideDp = tileCorner.toFloat(),
                                            )
                                    } else {
                                        Modifier
                                            .background(baseTileBg.copy(alpha = 0.85f))
                                            .border(1.dp, Color.White.copy(alpha = 0.14f), tileShape)
                                    }
                                else -> Modifier.background(baseTileBg)
                            }
                        )
                        .then(
                            if (isEditMode) {
                                Modifier.pointerInput(tile.id, tiles, columns) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            draggingId = tile.id
                                            dragOffset = Offset.Zero
                                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragOffset += amount
                                        },
                                        onDragEnd = {
                                            val curIdx = tiles.indexOfFirst { it.id == tile.id }
                                            if (curIdx >= 0) {
                                                val dropCol = ((placement.col * (cellWidthPx + gapPx) + dragOffset.x) /
                                                    (cellWidthPx + gapPx)).roundToInt().coerceIn(0, columns - 1)
                                                val dropRow = ((placement.row * (cellHeightPx + gapPx) + dragOffset.y) /
                                                    (cellHeightPx + gapPx)).roundToInt().coerceAtLeast(0)
                                                val targetPlacement = placements.minByOrNull { p ->
                                                    val dx = p.col - dropCol
                                                    val dy = p.row - dropRow
                                                    dx * dx + dy * dy
                                                }
                                                val targetIdx = targetPlacement?.let { tp ->
                                                    tiles.indexOfFirst { it.id == tp.config.id }
                                                } ?: curIdx
                                                if (targetIdx != curIdx && targetIdx >= 0) {
                                                    val mutable = tiles.toMutableList()
                                                    val moved = mutable.removeAt(curIdx)
                                                    mutable.add(targetIdx, moved)
                                                    onTilesChanged(
                                                        mutable.mapIndexed { i, t -> t.copy(position = i) }
                                                    )
                                                }
                                            }
                                            draggingId = null
                                            dragOffset = Offset.Zero
                                        },
                                        onDragCancel = {
                                            draggingId = null
                                            dragOffset = Offset.Zero
                                        },
                                    )
                                }
                            } else {
                                Modifier.combinedClickable(
                                    onClick = { onActionTap(tile.id, action) },
                                    onLongClick = {
                                        if (onActionLongPress(action)) {
                                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        }
                                    },
                                )
                            }
                        )
                ) {
                    PowerMenuTileBody(
                        action = action,
                        spanCols = tile.spanCols,
                        contentColor = tileContentColor,
                    )

                    if (isEditMode) {
                        // Remove badge (top-end)
                        if (tiles.size > 1) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.error)
                                    .clickable {
                                        onTilesChanged(
                                            tiles.filterNot { it.id == tile.id }
                                                .mapIndexed { i, t -> t.copy(position = i) }
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }

                        // Resize handle (bottom-end)
                        var resizeAccumX by remember { mutableFloatStateOf(0f) }
                        var resizeAccumY by remember { mutableFloatStateOf(0f) }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
                                .pointerInput(tile.id, tiles, columns) {
                                    detectDragGestures(
                                        onDragStart = {
                                            resizeAccumX = 0f
                                            resizeAccumY = 0f
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            resizeAccumX += amount.x
                                            resizeAccumY += amount.y
                                            val colStep = cellWidthPx * 0.55f
                                            val rowStep = cellHeightPx * 0.55f
                                            var newCols = tile.spanCols
                                            var newRows = tile.spanRows
                                            if (resizeAccumX > colStep && newCols < columns) {
                                                newCols++
                                                resizeAccumX = 0f
                                            } else if (resizeAccumX < -colStep && newCols > 1) {
                                                newCols--
                                                resizeAccumX = 0f
                                            }
                                            if (resizeAccumY > rowStep && newRows < 3) {
                                                newRows++
                                                resizeAccumY = 0f
                                            } else if (resizeAccumY < -rowStep && newRows > 1) {
                                                newRows--
                                                resizeAccumY = 0f
                                            }
                                            if (newCols != tile.spanCols || newRows != tile.spanRows) {
                                                view.performHapticFeedback(
                                                    HapticFeedbackConstants.CLOCK_TICK
                                                )
                                                onTilesChanged(
                                                    tiles.map {
                                                        if (it.id == tile.id) {
                                                            it.copy(spanCols = newCols, spanRows = newRows)
                                                        } else {
                                                            it
                                                        }
                                                    }
                                                )
                                            }
                                        },
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInFull,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PowerMenuTileBody(
    action: Action,
    spanCols: Int,
    contentColor: Color,
) {
    val context = LocalContext.current
    val label = remember(action, context) { actionLabel(action, context) }
    val drawable: Drawable? = remember(action, context) {
        runCatching { action.getIcon(context) }.getOrNull()
    }
    val bitmap = remember(drawable) {
        drawable?.let {
            runCatching { it.toBitmap(72, 72).asImageBitmap() }.getOrNull()
        }
    }

    if (spanCols >= 2) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = label,
                    colorFilter = ColorFilter.tint(contentColor),
                    modifier = Modifier.size(26.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = label,
                color = contentColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.basicMarquee(),
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = label,
                    colorFilter = ColorFilter.tint(contentColor),
                    modifier = Modifier.size(26.dp),
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                color = contentColor.copy(alpha = 0.88f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun RestartOptionsContent(
    visualStyle: Int,
    cornerDp: Int,
    glassParams: PrismGlassParams?,
    slideToConfirm: Boolean,
    onBack: () -> Unit,
    onSelectOption: (RestartOptionItem) -> Unit,
) {
    val options = remember {
        listOf(
            RestartOptionItem(
                id = "system",
                titleRes = R.string.aurora_power_menu_restart_system,
                subtitleRes = R.string.aurora_power_menu_restart_system_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_restart,
                icon = Icons.Rounded.RestartAlt,
                reason = null,
            ),
            RestartOptionItem(
                id = "systemui",
                titleRes = R.string.aurora_power_menu_restart_systemui,
                subtitleRes = R.string.aurora_power_menu_restart_systemui_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_systemui,
                icon = Icons.Rounded.Refresh,
                reason = null,
                isSystemUi = true,
            ),
            RestartOptionItem(
                id = "recovery",
                titleRes = R.string.aurora_power_menu_restart_recovery,
                subtitleRes = R.string.aurora_power_menu_restart_recovery_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_recovery,
                icon = Icons.Rounded.SettingsBackupRestore,
                reason = PowerManager.REBOOT_RECOVERY,
            ),
            RestartOptionItem(
                id = "bootloader",
                titleRes = R.string.aurora_power_menu_restart_bootloader,
                subtitleRes = R.string.aurora_power_menu_restart_bootloader_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_bootloader,
                icon = Icons.Rounded.Terminal,
                reason = PowerManager.REBOOT_BOOTLOADER,
            ),
            RestartOptionItem(
                id = "fastboot",
                titleRes = R.string.aurora_power_menu_restart_fastboot,
                subtitleRes = R.string.aurora_power_menu_restart_fastboot_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_fastboot,
                icon = Icons.Rounded.Memory,
                reason = PowerManager.REBOOT_FASTBOOT,
            ),
            RestartOptionItem(
                id = "download",
                titleRes = R.string.aurora_power_menu_restart_download,
                subtitleRes = R.string.aurora_power_menu_restart_download_sub,
                confirmLabelRes = R.string.aurora_power_menu_confirm_download,
                icon = Icons.Rounded.Download,
                reason = PowerManager.REBOOT_DOWNLOAD,
            ),
        )
    }

    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.aurora_power_menu_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.aurora_power_menu_restart_options),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        val itemCorner = (cornerDp - 6).coerceAtLeast(12)
        val itemShape = RoundedCornerShape(itemCorner.dp)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(itemShape)
                        .then(
                            if (visualStyle == AuroraPowerMenuConfig.STYLE_PRISM_GLASS && glassParams != null) {
                                Modifier
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f))
                                    .prismSurfaceGlass(
                                        shape = itemShape,
                                        params = glassParams,
                                        cornerRadiusOverrideDp = itemCorner.toFloat(),
                                    )
                            } else {
                                Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            }
                        )
                        .clickable { onSelectOption(option) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = option.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(option.titleRes),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(option.subtitleRes),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfirmationSliderContent(
    confirmation: PendingConfirmation,
    cornerDp: Int,
    onCancel: () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var triggered by remember { mutableStateOf(false) }
    val animatedFraction by animateFloatAsState(
        targetValue = dragFraction,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 400f),
        label = "sliderFrac",
    )

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(32.dp))
                .background(confirmation.accentColor.copy(alpha = 0.18f))
                .border(1.dp, confirmation.accentColor.copy(alpha = 0.35f), RoundedCornerShape(32.dp))
                .padding(4.dp)
        ) {
            val thumbSize = 56.dp
            val maxTravelPx = with(density) { (maxWidth - thumbSize).toPx().coerceAtLeast(1f) }

            Text(
                text = stringResource(R.string.aurora_power_menu_slide_to_confirm, confirmation.label),
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.Center)
                    .alpha((1f - animatedFraction * 1.4f).coerceIn(0f, 1f)),
            )

            Box(
                modifier = Modifier
                    .offset { IntOffset((animatedFraction * maxTravelPx).roundToInt(), 0) }
                    .size(thumbSize)
                    .clip(CircleShape)
                    .background(confirmation.accentColor)
                    .pointerInput(confirmation) {
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, delta ->
                                if (triggered) return@detectHorizontalDragGestures
                                change.consume()
                                dragFraction = (dragFraction + delta / maxTravelPx).coerceIn(0f, 1f)
                                if (dragFraction >= 0.78f) {
                                    triggered = true
                                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                    confirmation.onConfirm()
                                }
                            },
                            onDragEnd = {
                                if (!triggered) dragFraction = 0f
                            },
                            onDragCancel = {
                                if (!triggered) dragFraction = 0f
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = confirmation.icon,
                    contentDescription = confirmation.label,
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onCancel) {
            Text(
                text = stringResource(R.string.aurora_power_menu_cancel),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun calculateGridPositions(
    tiles: List<PowerMenuTileConfig>,
    columns: Int,
): List<PowerMenuGridPlacement> {
    val occupied = mutableSetOf<Pair<Int, Int>>()
    val placements = mutableListOf<PowerMenuGridPlacement>()
    for (tile in tiles) {
        val spanCols = tile.spanCols.coerceIn(1, columns)
        val spanRows = tile.spanRows.coerceIn(1, 3)
        var placed = false
        var row = 0
        while (!placed) {
            for (col in 0..(columns - spanCols)) {
                var fits = true
                for (r in row until row + spanRows) {
                    for (c in col until col + spanCols) {
                        if ((c to r) in occupied) {
                            fits = false
                            break
                        }
                    }
                    if (!fits) break
                }
                if (fits) {
                    for (r in row until row + spanRows) {
                        for (c in col until col + spanCols) {
                            occupied.add(c to r)
                        }
                    }
                    placements.add(
                        PowerMenuGridPlacement(
                            config = tile.copy(spanCols = spanCols, spanRows = spanRows),
                            col = col,
                            row = row,
                        )
                    )
                    placed = true
                    break
                }
            }
            row++
        }
    }
    return placements
}

private fun stableActionId(action: Action, context: Context): String {
    val simple = action.javaClass.simpleName.lowercase()
    return when {
        simple.contains("shutdown") -> "power"
        simple.contains("restart") -> "restart"
        simple.contains("emergency") -> "emergency"
        simple.contains("lockdown") -> "lockdown"
        simple.contains("screenshot") -> "screenshot"
        simple.contains("torch") -> "torch"
        simple.contains("airplane") -> "airplane"
        simple.contains("silent") -> "silent"
        simple.contains("bugreport") -> "bugreport"
        simple.contains("logout") -> "logout"
        simple.contains("standby") -> "standby"
        simple.contains("update") -> "system_update"
        simple.contains("lock") -> "lock"
        else -> {
            val label = actionLabel(action, context).lowercase()
            if (label.isNotBlank()) label else simple
        }
    }
}

private fun actionLabel(action: Action, context: Context): String {
    val label = runCatching { action.getLabelForAccessibility(context) }.getOrNull()
    if (!label.isNullOrBlank()) return label.toString()
    val msg = runCatching { action.getMessage() }.getOrNull()
    if (!msg.isNullOrBlank()) return msg.toString()
    val resId = runCatching { action.getMessageResId() }.getOrDefault(0)
    if (resId != 0) return runCatching { context.getString(resId) }.getOrDefault("")
    return action.javaClass.simpleName.replace("Action", "")
}

private fun defaultTileLayout(allIds: List<String>, columns: Int): List<PowerMenuTileConfig> {
    return allIds.take(8).mapIndexed { index, id ->
        val spanCols = when (id) {
            "emergency" -> columns
            "power", "restart" -> (columns / 2).coerceAtLeast(1)
            else -> 1
        }
        PowerMenuTileConfig(id = id, spanCols = spanCols, spanRows = 1, position = index)
    }
}

private fun loadTileLayout(
    context: Context,
    isLandscape: Boolean,
    allIds: List<String>,
    columns: Int,
): List<PowerMenuTileConfig> {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = if (isLandscape) KEY_ACTIVE_TILES_LAND else KEY_ACTIVE_TILES
    val raw = prefs.getString(key, null) ?: return defaultTileLayout(allIds, columns)
    val parsed = runCatching {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id")
            if (id.isBlank() || id !in allIds) return@mapNotNull null
            PowerMenuTileConfig(
                id = id,
                spanCols = obj.optInt("spanCols", 1).coerceIn(1, columns),
                spanRows = obj.optInt("spanRows", 1).coerceIn(1, 3),
                position = obj.optInt("position", i),
            )
        }.sortedBy { it.position }
    }.getOrNull()
    return if (parsed.isNullOrEmpty()) defaultTileLayout(allIds, columns) else parsed
}

private fun saveTileLayout(
    context: Context,
    isLandscape: Boolean,
    tiles: List<PowerMenuTileConfig>,
) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = if (isLandscape) KEY_ACTIVE_TILES_LAND else KEY_ACTIVE_TILES
    val arr = JSONArray()
    tiles.forEachIndexed { idx, tile ->
        arr.put(
            JSONObject().apply {
                put("id", tile.id)
                put("spanCols", tile.spanCols)
                put("spanRows", tile.spanRows)
                put("position", idx)
            }
        )
    }
    prefs.edit().putString(key, arr.toString()).apply()
}
