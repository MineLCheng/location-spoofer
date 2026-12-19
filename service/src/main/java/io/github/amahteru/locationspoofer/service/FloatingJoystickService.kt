package io.github.amahteru.locationspoofer.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.amahteru.locationspoofer.data.motion.MotionController
import io.github.amahteru.locationspoofer.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

class FloatingJoystickService :
    Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val motionController: MotionController by inject()

    private lateinit var windowManager: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private var composeView: ComposeView? = null

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        showFloatingWindow()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        lifecycleScope.launch {
            motionController.state.collect {
                if (!it.hasRoute && !it.hasPendingRecording) stopSelf()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showFloatingWindow() {
        val density = resources.displayMetrics.density
        params =
            WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = (16 * density).toInt()
                    y = (160 * density).toInt()
                    windowAnimations = android.R.style.Animation_Dialog
                }

        composeView =
            ComposeView(this).apply {
                setViewTreeLifecycleOwner(this@FloatingJoystickService)
                setViewTreeViewModelStoreOwner(this@FloatingJoystickService)
                setViewTreeSavedStateRegistryOwner(this@FloatingJoystickService)
                setContent {
                    MaterialExpressiveTheme(
                        colorScheme =
                            appColorScheme(this@FloatingJoystickService, isSystemInDarkTheme())
                    ) {
                        val state by motionController.state.collectAsState()
                        FloatingJoystickOverlay(
                            state = state,
                            onMoveWindow = { dx, dy -> moveWindow(dx, dy) },
                            onJoystick = { bearing, intensity ->
                                motionController.joystick(bearing, intensity)
                            },
                            onPause = { motionController.pause() },
                            onResume = { motionController.resume() },
                            onPreset = { motionController.setSpeedPreset(it) },
                            onStartRecording = { motionController.startRecording() },
                            onStopRecording = { motionController.stopRecording() },
                            onSaveRecording = { name -> saveRecording(name) },
                            onDiscardRecording = { motionController.discardRecording() },
                            onNeedKeyboard = { setFocusable(it) },
                        )
                    }
                }
            }
        windowManager.addView(composeView, params)
    }

    private fun moveWindow(dx: Float, dy: Float) {
        params.x += dx.roundToInt()
        params.y += dy.roundToInt()
        composeView?.let { windowManager.updateViewLayout(it, params) }
    }

    private fun setFocusable(focusable: Boolean) {
        val flags =
            if (focusable) {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            } else {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
        if (flags == params.flags) return
        params.flags = flags
        composeView?.let { windowManager.updateViewLayout(it, params) }
    }

    private fun saveRecording(name: String) {
        lifecycleScope.launch {
            val saved = motionController.saveRecording(name)
            if (saved)
                Toast.makeText(
                        this@FloatingJoystickService,
                        R.string.fj_saved_toast,
                        Toast.LENGTH_SHORT,
                    )
                    .show()
        }
    }

    override fun onDestroy() {
        motionController.joystick(0.0, 0f)
        composeView?.let { windowManager.removeView(it) }
        composeView = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

private fun statusColor(state: MotionController.State, colors: ColorScheme): Color =
    when {
        !state.active -> colors.onSurfaceVariant
        state.returning -> colors.primary
        state.paused -> colors.warning
        state.mode == MotionController.Mode.ROUTE -> colors.success
        else -> colors.primary
    }

@Composable
private fun FloatingJoystickOverlay(
    state: MotionController.State,
    onMoveWindow: (Float, Float) -> Unit,
    onJoystick: (Double, Float) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onPreset: (MotionController.SpeedPreset) -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onSaveRecording: (String) -> Unit,
    onDiscardRecording: () -> Unit,
    onNeedKeyboard: (Boolean) -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    var collapsed by remember { mutableStateOf(false) }
    val currentOnNeedKeyboard by rememberUpdatedState(onNeedKeyboard)
    LaunchedEffect(state.hasPendingRecording) {
        if (state.hasPendingRecording) collapsed = false
        currentOnNeedKeyboard(state.hasPendingRecording)
    }
    val dragModifier =
        Modifier.pointerInput(Unit) {
            detectDragGestures { change, drag ->
                change.consume()
                onMoveWindow(drag.x, drag.y)
            }
        }

    AnimatedContent(
        targetState = collapsed,
        transitionSpec = {
            (fadeIn(motionScheme.defaultEffectsSpec()) +
                scaleIn(
                    motionScheme.defaultSpatialSpec(),
                    initialScale = 0.8f,
                    transformOrigin = TransformOrigin(0f, 0f),
                )) togetherWith
                (fadeOut(motionScheme.fastEffectsSpec()) +
                    scaleOut(
                        motionScheme.fastSpatialSpec(),
                        targetScale = 0.8f,
                        transformOrigin = TransformOrigin(0f, 0f),
                    )) using
                null
        },
        label = "joystick_collapse",
    ) { isCollapsed ->
        if (isCollapsed) {
            CollapsedBubble(
                state = state,
                onExpand = { collapsed = false },
                modifier = Modifier.padding(AppSpacing.md).then(dragModifier),
            )
            return@AnimatedContent
        }

        Surface(
            modifier = Modifier.padding(AppSpacing.md).width(216.dp).then(dragModifier),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(AppSpacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    modifier = Modifier.size(width = 32.dp, height = 4.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                ) {}
                Spacer(Modifier.height(AppSpacing.md))

                if (state.hasPendingRecording) {
                    SaveRecordingForm(onSaveRecording, onDiscardRecording)
                    return@Column
                }

                Joystick(enabled = state.joystickEnabled, onJoystick = onJoystick)
                Spacer(Modifier.height(AppSpacing.md))
                SpeedSegments(state, onPreset)
                Spacer(Modifier.height(AppSpacing.sm))
                ActionTabs(
                    state,
                    onPause,
                    onResume,
                    onStartRecording,
                    onStopRecording,
                    onCollapse = { collapsed = true },
                )
            }
        }
    }
}

@Composable
private fun CollapsedBubble(
    state: MotionController.State,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Box(modifier = modifier) {
        Surface(
            modifier =
                Modifier.size(48.dp).pointerInput(Unit) {
                    detectTapGestures(onTap = { onExpand() })
                },
            shape = CircleShape,
            color = colors.surfaceContainer,
            shadowElevation = 6.dp,
            border = BorderStroke(2.dp, statusColor(state, colors)),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.Gamepad,
                    stringResource(R.string.floating_joystick_title),
                    tint = colors.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        if (state.recording) {
            Badge(
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .size(12.dp)
                        .border(2.dp, colors.surfaceContainer, CircleShape),
                containerColor = colors.error,
            )
        }
    }
}

@Composable
private fun Joystick(enabled: Boolean, onJoystick: (Double, Float) -> Unit) {
    val latestJoystick by rememberUpdatedState(onJoystick)
    DisposableEffect(Unit) {
        // Collapsing the overlay can remove pointerInput mid-drag.
        onDispose { latestJoystick(0.0, 0f) }
    }
    val motionScheme = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val baseSize = 120.dp
    val thumbSize = 48.dp
    val maxRadiusPx = with(LocalDensity.current) { ((baseSize - thumbSize) / 2).toPx() }
    var thumb by remember { mutableStateOf(Offset.Zero) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        if (!enabled) {
            thumb = Offset.Zero
            dragging = false
        }
    }
    val thumbElevation by
        animateDpAsState(
            targetValue =
                when {
                    !enabled -> 0.dp
                    dragging -> 6.dp
                    else -> 3.dp
                },
            animationSpec = motionScheme.defaultEffectsSpec(),
            label = "joystick_thumb_elevation",
        )

    Surface(
        modifier =
            Modifier.size(baseSize).alpha(if (enabled) 1f else 0.38f).pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = {
                        dragging = false
                        thumb = Offset.Zero
                        onJoystick(0.0, 0f)
                    },
                    onDragCancel = {
                        dragging = false
                        thumb = Offset.Zero
                        onJoystick(0.0, 0f)
                    },
                ) { change, drag ->
                    change.consume()
                    val raw = thumb + drag
                    val dist = sqrt(raw.x * raw.x + raw.y * raw.y)
                    thumb = if (dist <= maxRadiusPx) raw else raw * (maxRadiusPx / dist)
                    val angle = atan2(thumb.y.toDouble(), thumb.x.toDouble())
                    val intensity =
                        (sqrt(thumb.x * thumb.x + thumb.y * thumb.y) / maxRadiusPx).coerceIn(0f, 1f)
                    onJoystick((Math.toDegrees(angle) + 90 + 360) % 360, intensity)
                }
            },
        shape = CircleShape,
        color = colors.surfaceContainerHighest,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Box(contentAlignment = Alignment.Center) {
            listOf(
                    Alignment.TopCenter to Icons.Rounded.KeyboardArrowUp,
                    Alignment.BottomCenter to Icons.Rounded.KeyboardArrowDown,
                    Alignment.CenterStart to Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    Alignment.CenterEnd to Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                )
                .forEach { (align, arrow) ->
                    Icon(
                        imageVector = arrow,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.align(align).padding(AppSpacing.xs).size(16.dp),
                    )
                }
            Surface(
                modifier =
                    Modifier.offset { IntOffset(thumb.x.roundToInt(), thumb.y.roundToInt()) }
                        .size(thumbSize),
                shape = CircleShape,
                color = colors.primary,
                shadowElevation = thumbElevation,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Surface(
                        modifier = Modifier.size(14.dp),
                        shape = CircleShape,
                        color = colors.onPrimary.copy(alpha = 0.85f),
                    ) {}
                }
            }
        }
    }
}

@Composable
private fun SpeedSegments(
    state: MotionController.State,
    onPreset: (MotionController.SpeedPreset) -> Unit,
) {
    val icons =
        mapOf(
            "WALKING" to Icons.AutoMirrored.Rounded.DirectionsWalk,
            "RUNNING" to Icons.AutoMirrored.Rounded.DirectionsRun,
            "CYCLING" to Icons.AutoMirrored.Rounded.DirectionsBike,
            "DRIVING" to Icons.Rounded.DirectionsCar,
        )
    val labels =
        mapOf(
            "WALKING" to stringResource(R.string.fj_preset_walking),
            "RUNNING" to stringResource(R.string.fj_preset_running),
            "CYCLING" to stringResource(R.string.fj_preset_cycling),
            "DRIVING" to stringResource(R.string.fj_preset_driving),
        )
    val presets =
        MotionController.PRESETS +
            listOfNotNull(
                state.preset.takeIf { p -> MotionController.PRESETS.none { it.name == p.name } }
            )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        presets.forEach { preset ->
            FilledTonalIconToggleButton(
                checked = preset.name == state.preset.name,
                onCheckedChange = { onPreset(preset) },
                enabled = state.active,
                shapes = IconButtonDefaults.toggleableShapes(),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = icons[preset.name] ?: Icons.Rounded.Tune,
                    contentDescription =
                        labels[preset.name] ?: stringResource(R.string.fj_preset_custom),
                )
            }
        }
    }
}

@Composable
private fun ActionTabs(
    state: MotionController.State,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onCollapse: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm),
    ) {
        if (state.hasRoute) {
            if (state.paused) {
                TabButton(
                    Icons.Rounded.PlayArrow,
                    stringResource(R.string.fj_resume),
                    container = colors.success,
                    content = colors.onSuccess,
                    enabled = state.active && !state.returning,
                    onClick = onResume,
                )
            } else {
                TabButton(
                    Icons.Rounded.Pause,
                    stringResource(R.string.fj_pause),
                    container = colors.warningContainer,
                    content = colors.onWarningContainer,
                    enabled = state.active && !state.returning,
                    onClick = onPause,
                )
            }
        }
        if (state.recording) {
            TabButton(
                Icons.Rounded.Stop,
                stringResource(R.string.fj_stop_record),
                container = colors.error,
                content = colors.onError,
                enabled = true,
                onClick = onStopRecording,
            )
        } else {
            TabButton(
                Icons.Rounded.FiberManualRecord,
                stringResource(R.string.fj_record),
                container = colors.errorContainer,
                content = colors.onErrorContainer,
                enabled = state.active,
                onClick = onStartRecording,
            )
        }
        TabButton(
            Icons.Rounded.CloseFullscreen,
            stringResource(R.string.fj_collapse),
            container = colors.surfaceContainerHighest,
            content = colors.onSurfaceVariant,
            enabled = true,
            onClick = onCollapse,
        )
    }
}

@Composable
private fun RowScope.TabButton(
    icon: ImageVector,
    description: String,
    container: Color,
    content: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(),
        colors =
            IconButtonDefaults.filledIconButtonColors(
                containerColor = container,
                contentColor = content,
            ),
        modifier = Modifier.weight(1f),
    ) {
        Icon(icon, description)
    }
}

@Composable
private fun SaveRecordingForm(onSave: (String) -> Unit, onDiscard: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val defaultName =
        stringResource(
            R.string.fj_default_route_name,
            SimpleDateFormat("MM-dd HH:mm", LocalConfiguration.current.locales[0]).format(Date()),
        )
    var name by remember { mutableStateOf(defaultName) }
    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.fj_route_name_hint)) },
            textStyle = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(AppSpacing.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            TabButton(
                Icons.Rounded.Close,
                stringResource(R.string.fj_discard),
                container = colors.surfaceContainerHighest,
                content = colors.onSurfaceVariant,
                enabled = true,
                onClick = onDiscard,
            )
            TabButton(
                Icons.Rounded.Check,
                stringResource(R.string.fj_save),
                container = colors.primary,
                content = colors.onPrimary,
                enabled = name.isNotBlank(),
                onClick = { onSave(name) },
            )
        }
    }
}
