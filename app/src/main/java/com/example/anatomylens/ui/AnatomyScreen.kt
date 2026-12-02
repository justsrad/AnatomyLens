package com.example.anatomylens.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.anatomylens.ai.AnatomyFocusCalculator
import com.example.anatomylens.ai.AnatomyFocusState
import com.example.anatomylens.ai.AnatomySpatialIndex
import com.example.anatomylens.ai.AnatomyStructureEntry
import com.example.anatomylens.ai.AnatomyTargetResolver
import com.example.anatomylens.ai.ChatMessage
import com.example.anatomylens.ai.GeminiAnatomyService
import com.example.anatomylens.ai.GeminiKeyStore
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.ar.Vec3
import com.example.anatomylens.ar.spun
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.StructureInfo
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.TrackingFrame
import com.example.anatomylens.model.getStructureInfoById
import com.example.anatomylens.model.loadStructureInfo
import com.example.anatomylens.render.AnatomyRenderer
import com.example.anatomylens.render.Canvas2DAnatomyRenderer
import com.example.anatomylens.render.filament.FilamentPicker
import com.example.anatomylens.render.loadStructureNames
import com.example.anatomylens.render.MeshOverlay
import com.example.anatomylens.render.OverlaySettings
import com.example.anatomylens.tracking.BodyTracker
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

private enum class ViewChoice(val label: String) { AUTO("Auto"), FRONT("Front"), BACK("Back") }

/**
 * Get user-friendly message for ARCore unavailability.
 */
private fun getArUnavailableMessage(reason: ArUnavailableReason): String = when (reason) {
    ArUnavailableReason.NOT_SUPPORTED -> "ARCore not supported on this device. Using 2D mode."
    ArUnavailableReason.NEEDS_INSTALL -> "ARCore needs to be installed. Please install Google Play Services for AR."
    ArUnavailableReason.INSTALL_DENIED -> "ARCore installation was denied. Using 2D mode."
    ArUnavailableReason.INITIALIZATION_FAILED -> "ARCore failed to initialize. Using 2D mode."
    ArUnavailableReason.CAMERA_PERMISSION_DENIED -> "Camera permission denied. Please allow camera access."
    ArUnavailableReason.UNKNOWN -> "ARCore unavailable. Using 2D mode."
}

@Composable
fun AnatomyScreen() {
    val context = LocalContext.current
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
    LaunchedEffect(Unit) { if (!hasCamera) launcher.launch(Manifest.permission.CAMERA) }

    // Check if onboarding has been completed
    val prefs = remember { context.getSharedPreferences("AnatomyLensPrefs", Context.MODE_PRIVATE) }
    var onboardingCompleted by remember {
        mutableStateOf(prefs.getBoolean("onboardingCompleted", false))
    }
    
    // Show onboarding on first launch
    if (!onboardingCompleted) {
        OnboardingScreen(
            onDismiss = {
                onboardingCompleted = true
                prefs.edit().putBoolean("onboardingCompleted", true).apply()
            }
        )
        return
    }

    if (hasCamera) {
        AnatomyCamera()
    } else {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("AnatomyLens needs the camera to overlay anatomy on your body.", textAlign = TextAlign.Center)
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }, Modifier.padding(top = 16.dp)) {
                Text("Allow camera")
            }
        }
    }
}

@Composable
private fun AnatomyCamera() {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    // --- tracking pipeline
    var frame by remember { mutableStateOf(TrackingFrame()) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val tracker = remember { BodyTracker(context) { frame = it } }
    DisposableEffect(Unit) {
        onDispose {
            executor.execute { tracker.close() }
            executor.shutdown()
        }
    }

    // --- camera: through ARCore where the device has it, otherwise a plain CameraX preview
    var arState by rememberArState(tracker, executor)
    val ar = (arState as? ArState.Ready)?.camera
    
    // Show message when ARCore becomes unavailable
    val arUnavailableReason = (arState as? ArState.Unavailable)?.reason
    LaunchedEffect(arUnavailableReason) {
        arUnavailableReason?.let { reason ->
            val message = getArUnavailableMessage(reason)
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long
            )
        }
    }

    // --- 2D fallback renderer; the 3D mesh is drawn by MeshOverlay
    val renderer: AnatomyRenderer = remember { Canvas2DAnatomyRenderer() }

    // --- UI state
    var settings by remember { mutableStateOf(OverlaySettings()) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var viewChoice by rememberSaveable { mutableStateOf(ViewChoice.AUTO) }
    var manualPart by rememberSaveable { mutableStateOf(BodyPart.FOREARM) }
    var manualSide by rememberSaveable { mutableStateOf(Side.RIGHT) }
    var placement by remember { mutableStateOf(ManualPlacement()) }
    // Manual 3D: a one-finger drag either moves the part or turns it round to see all sides.
    var spinMode by rememberSaveable { mutableStateOf(false) }
    var spin by rememberSaveable { mutableStateOf(0f) }   // radians about the part's long axis
    var tilt by rememberSaveable { mutableStateOf(0f) }   // radians, far end towards / away from the camera
    var controlsOpen by rememberSaveable { mutableStateOf(true) }
    var use3D by rememberSaveable { mutableStateOf(true) }
    // 3D through Filament (physically based engine) or the app's own GL renderer.
    var useFilament by rememberSaveable { mutableStateOf(true) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }

    // --- tap a structure (Filament 3D) to highlight it and see its name; tap it again, or empty space, to clear
    val picker = remember { FilamentPicker() }
    val structureNames = remember { loadStructureNames(context) }
    val structureInfoList = remember { loadStructureInfo(context) }

    // --- Gemini AI Anatomy Tutor & Smart 3D Auto-Zoom state
    val localView = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    var isTakingScreenshot by remember { mutableStateOf(false) }
    var hideChromeForCapture by remember { mutableStateOf(false) }
    val shutterFlashAlpha = remember { Animatable(0f) }
    var spatialIndex by remember { mutableStateOf<AnatomySpatialIndex?>(null) }
    LaunchedEffect(Unit) {
        spatialIndex = withContext(Dispatchers.IO) { AnatomySpatialIndex.load(context) }
    }
    val geminiService = remember { GeminiAnatomyService(context, structureInfoList) }
    DisposableEffect(Unit) {
        onDispose { geminiService.close() }
    }

    var chatOpen by rememberSaveable { mutableStateOf(false) }
    var chatMinimized by rememberSaveable { mutableStateOf(false) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var hasApiKey by remember { mutableStateOf(GeminiKeyStore.hasApiKey(context)) }
    var aiFocusActive by rememberSaveable { mutableStateOf(false) }
    var messages by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    var nextMessageId by remember { mutableLongStateOf(1L) }
    var isAiThinking by remember { mutableStateOf(false) }
    var aiStatusText by remember { mutableStateOf("") }

    // Animated focus transition state: interpolates placement, spin, and tilt smoothly when
    // Gemini or a structure chip targets a new anatomical part, and yields to user drag gestures.
    var pendingFocus by remember { mutableStateOf<AnatomyFocusState?>(null) }
    var focusToken by remember { mutableIntStateOf(0) }
    var userDraggedSinceFocus by remember { mutableStateOf(false) }

    LaunchedEffect(focusToken) {
        val target = pendingFocus ?: return@LaunchedEffect
        userDraggedSinceFocus = false
        val startPlacement = placement
        val startSpin = spin
        val startTilt = tilt
        val deltaSpin = shortestAngleDelta(startSpin, target.spin)
        val deltaAngle = shortestAngleDelta(startPlacement.angle, target.placement.angle)
        val anim = Animatable(0f)
        anim.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        ) {
            if (userDraggedSinceFocus) return@animateTo
            val t = value
            placement = ManualPlacement(
                center = Offset(
                    startPlacement.center.x + (target.placement.center.x - startPlacement.center.x) * t,
                    startPlacement.center.y + (target.placement.center.y - startPlacement.center.y) * t,
                ),
                length = startPlacement.length + (target.placement.length - startPlacement.length) * t,
                angle = startPlacement.angle + deltaAngle * t,
            )
            spin = startSpin + deltaSpin * t
            tilt = startTilt + (target.tilt - startTilt) * t
        }
    }

    // State for showing structure info panel
    var selectedStructureId by rememberSaveable { mutableStateOf(-1) }

    /** Applies a computed [AnatomyFocusState] to the 3D Filament viewport and triggers smooth zoom. */
    val applyFocus: (AnatomyFocusState) -> Unit = { focus ->
        aiFocusActive = true
        manual = true
        use3D = true
        useFilament = true
        spinMode = true
        controlsOpen = false
        selectedStructureId = -1
        manualPart = focus.bodyPart
        manualSide = Side.RIGHT
        viewChoice = ViewChoice.FRONT
        settings = settings.copy(
            selectedStructure = focus.structureId,
            showBones = focus.showBones,
            showMuscles = focus.showMuscles,
            showTendons = focus.showTendons,
        )
        pendingFocus = focus
        focusToken += 1
    }

    /** Focuses directly onto a known [AnatomyStructureEntry] (used by structure chips). */
    val focusOnEntry: (AnatomyStructureEntry) -> Unit = { entry ->
        val vw = if (viewSize.width > 0) viewSize.width.toFloat() else 1080f
        val vh = if (viewSize.height > 0) viewSize.height.toFloat() else 2400f
        val targetY = if (chatOpen && !chatMinimized) 0.27f else 0.45f
        applyFocus(AnatomyFocusCalculator.computeFocus(entry, entry.bodyPart, vw, vh, targetCenterY = targetY))
    }

    /** Exits AI Focus mode and restores live AR body tracking with all tissue layers visible. */
    val exitAiFocus: () -> Unit = {
        aiFocusActive = false
        manual = false
        spinMode = false
        placement = ManualPlacement()
        spin = 0f
        tilt = 0f
        settings = settings.copy(
            selectedStructure = -1,
            showBones = true,
            showMuscles = true,
            showTendons = true,
        )
    }

    /**
     * Captures the camera + 3D anatomy view without control sheets, flashes a brief shutter
     * effect, saves the PNG to Photos (`Pictures/AnatomyLens`), and offers a Share action.
     */
    val takeScreenshot: () -> Unit = captureAction@{
        if (isTakingScreenshot) return@captureAction
        coroutineScope.launch {
            isTakingScreenshot = true
            try {
                // Hide control panels for one rendered frame so the captured photo stays clean.
                hideChromeForCapture = true
                withFrameNanos { }

                val captureGl = ar != null || (use3D && !useFilament)
                val savedUri = ScreenshotUtils.captureAndSaveScreenshot(
                    context = context,
                    composeView = localView,
                    captureGlSurface = captureGl,
                )
                hideChromeForCapture = false

                // Brief camera shutter flash animation on top of the viewport.
                launch {
                    shutterFlashAlpha.snapTo(0.65f)
                    shutterFlashAlpha.animateTo(0f, tween(durationMillis = 220))
                }

                if (savedUri != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = "Screenshot saved to Photos",
                        actionLabel = "Share",
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        ScreenshotUtils.shareUri(context, savedUri)
                    }
                } else {
                    snackbarHostState.showSnackbar(
                        message = "Could not capture screenshot",
                        duration = SnackbarDuration.Short,
                    )
                }
            } finally {
                hideChromeForCapture = false
                isTakingScreenshot = false
            }
        }
    }

    /** Sends a question to Gemini AI, zooming immediately on local match and refining on reply. */
    val sendChatQuestion: (String) -> Unit = sendQuestion@{ rawText ->
        val question = rawText.trim()
        if (question.isEmpty() || isAiThinking) return@sendQuestion

        val historySnapshot = messages
        val userMsg = ChatMessage(id = nextMessageId++, isUser = true, text = question)
        messages = messages + userMsg

        val vw = if (viewSize.width > 0) viewSize.width.toFloat() else 1080f
        val vh = if (viewSize.height > 0) viewSize.height.toFloat() else 2400f
        val targetY = if (chatMinimized) 0.45f else 0.27f

        // Instant zero-latency zoom if the question already names a recognizable structure/region.
        val index = spatialIndex
        val instantMatch = index?.let { AnatomyTargetResolver(it.entries).resolveFromText(question) }
        if (instantMatch != null) {
            applyFocus(
                AnatomyFocusCalculator.computeFocus(
                    entry = instantMatch.primary,
                    bodyPart = instantMatch.bodyPart,
                    viewWidth = vw,
                    viewHeight = vh,
                    targetCenterY = targetY,
                )
            )
        }

        val currentSelectedEntry = settings.selectedStructure.takeIf { it >= 0 }?.let { index?.findById(it) }
        coroutineScope.launch {
            isAiThinking = true
            aiStatusText = "Thinking…"
            try {
                val reply = geminiService.ask(
                    question = question,
                    history = historySnapshot,
                    spatialIndex = index,
                    selectedStructure = currentSelectedEntry,
                    onStatusUpdate = { status -> aiStatusText = status },
                )

                // Refine 3D zoom using Gemini's semantic resolution (handles indirect questions).
                val primaryEntry = reply.primaryStructureId.takeIf { it >= 0 }?.let { index?.findById(it) }
                val focusPart = primaryEntry?.bodyPart ?: reply.bodyPart
                if (primaryEntry != null || focusPart != null) {
                    applyFocus(
                        AnatomyFocusCalculator.computeFocus(
                            entry = primaryEntry,
                            bodyPart = focusPart ?: BodyPart.UPPER_ARM,
                            viewWidth = vw,
                            viewHeight = vh,
                            targetCenterY = if (chatMinimized) 0.45f else 0.27f,
                        )
                    )
                }

                // Build clickable structure chips: primary structure first, then related IDs.
                val chipEntries = buildList {
                    if (primaryEntry != null) add(primaryEntry)
                    for (rid in reply.relatedStructureIds) {
                        val entry = index?.findById(rid)
                        if (entry != null && entry.name.isNotEmpty() && none { it.id == entry.id }) {
                            add(entry)
                        }
                    }
                }

                messages = messages + ChatMessage(
                    id = nextMessageId++,
                    isUser = false,
                    text = reply.answer,
                    source = reply.source,
                    focusedStructureId = primaryEntry?.id ?: -1,
                    focusedBodyPart = focusPart,
                    relatedStructures = chipEntries,
                    followUps = reply.followUpSuggestions,
                    needsApiKeyHint = reply.needsApiKeyHint,
                )
            } finally {
                isAiThinking = false
                aiStatusText = ""
            }
        }
    }
    
    val onTap: (Offset) -> Unit = { at ->
        if (use3D && useFilament) {
            val id = picker.pick(at.x, at.y)
            // Highlight the structure
            settings = settings.copy(selectedStructure = if (id < 0 || id == settings.selectedStructure) -1 else id)
            
            // Show info panel if a structure was tapped
            if (id >= 0) {
                selectedStructureId = id
            } else {
                selectedStructureId = -1
            }
        } else {
            selectedStructureId = -1
        }
    }

    LaunchedEffect(manual) { tracker.enabled = !manual }

    val forcedView = when (viewChoice) {
        ViewChoice.AUTO -> null
        ViewChoice.FRONT -> BodyView.FRONT
        ViewChoice.BACK -> BodyView.BACK
    }
    val parts: List<TrackedPart> = when {
        viewSize == IntSize.Zero -> emptyList()
        manual -> listOf(
            placement.toPart(manualPart, manualSide, forcedView ?: BodyView.FRONT, viewSize.width.toFloat(), viewSize.height.toFloat())
        )
        else -> {
            val (scale, offset) = imageToViewTransform(frame, viewSize)
            frame.parts.map { p ->
                val t = p.transformed(scale, offset)
                if (forcedView != null) t.copy(view = forcedView) else t
            }
        }
    }

    // 3D rig poses in view px: from tracking, or flat ones for a manually placed part.
    val skeleton: Skeleton3D? = when {
        !use3D || viewSize == IntSize.Zero -> null
        manual -> SkeletonBuilder.fromParts(parts).let { flat ->
            val f = parts.firstOrNull()?.frame
            if (f == null || f.length < 1f || (spin == 0f && tilt == 0f)) flat
            else {
                val mid = (f.start + f.end) / 2f
                val u = (f.end - f.start) / f.length
                flat.spun(Vec3(mid.x, mid.y, 0f), Vec3(u.x, u.y, 0f), spin, tilt)
            }
        }
        else -> frame.skeleton?.let {
            val (scale, offset) = imageToViewTransform(frame, viewSize)
            it.transformed(scale, offset.x, offset.y)
        }
    }

    // Offer the manual fallback once tracking has found nothing for a moment.
    var showFallbackHint by remember { mutableStateOf(false) }
    val nothingTracked = !manual && parts.isEmpty()
    LaunchedEffect(nothingTracked) {
        showFallbackHint = false
        if (nothingTracked) {
            delay(4000)
            showFallbackHint = true
        }
    }

    // Wrap main content with SnackbarHost rendered on top of the camera/3D viewport.
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().onSizeChanged { viewSize = it }) {
            val sceneColor = if (manual) null else frame.sceneColor
            when (arState) {
            // The GL surface doubles as the camera view, so it stays even in 2D mode.
            is ArState.Ready -> MeshOverlay(
                skeleton, settings, Modifier.fillMaxSize(), sceneColor, ar,
                onArLost = { arState = ArState.Unavailable.DEFAULT },
                filament = use3D && useFilament,
                picker = picker,
            )
            is ArState.Unavailable -> {
                CameraPreview(tracker, executor, Modifier.fillMaxSize())
                if (use3D) MeshOverlay(skeleton, settings, Modifier.fillMaxSize(), sceneColor, filament = useFilament, picker = picker)
            }
            ArState.Pending -> {}
        }
        if (!use3D) renderer.Render(parts, settings, Modifier.fillMaxSize())
        // Taps reach the anatomy; in manual mode the gesture layer below takes them instead.
        if (!manual && use3D && useFilament) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap(it) } })

        if (manual) {
            // Hide the dashed alignment guide during AI Focus so zoomed 3D anatomy stays clean.
            if (!aiFocusActive || controlsOpen) {
                parts.firstOrNull()?.let { AlignmentGuide(it, Modifier.fillMaxSize()) }
            }
            // Drag to move/spin, pinch to resize, twist to rotate.
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap(it) } }.pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, rotation ->
                        userDraggedSinceFocus = true
                        val p = placement
                        val spinning = spinMode && use3D
                        if (spinning) {
                            // The part's long axis on screen (see ManualPlacement.toPart).
                            val a = if (manualPart == BodyPart.TORSO) p.angle + Math.PI.toFloat() else p.angle
                            val ux = sin(a); val uy = -cos(a)
                            // Dragging across the part spins it (a full turn per ~0.8 of the view
                            // width, any number of turns); dragging along it tilts it.
                            val perTurn = 0.8f * size.width
                            spin += (pan.x * -uy + pan.y * ux) / perTurn * 2f * Math.PI.toFloat()
                            tilt = (tilt + (pan.x * ux + pan.y * uy) / perTurn * 2f * Math.PI.toFloat()).coerceIn(-1.4f, 1.4f)
                        }
                        placement = p.copy(
                            // Allow wider pan/zoom limits so focused zoomed-in structures do not snap back.
                            center = if (spinning) p.center else Offset(
                                (p.center.x + pan.x / size.width).coerceIn(-0.6f, 1.6f),
                                (p.center.y + pan.y / size.height).coerceIn(-0.6f, 1.6f),
                            ),
                            length = (p.length * zoom).coerceIn(0.1f, 2.2f),
                            angle = p.angle + Math.toRadians(rotation.toDouble()).toFloat(),
                        )
                    }
                }
            )
        }

        if (!hideChromeForCapture) {
            StatusPill(
                text = when {
                    aiFocusActive && spinMode && use3D -> "AI Focus: drag to spin 3D • pinch to zoom"
                    manual && spinMode && use3D -> "Spin: drag across to turn it round, along to tilt"
                    manual -> "Manual: drag, pinch and twist to line the guide up"
                    parts.isEmpty() -> "Looking for a body…"
                    else -> "Tracking " + parts.map { it.part.label.lowercase() }.distinct().joinToString(", ")
                },
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp),
            )

            // Top-right quick actions: quick screenshot camera button + optional Live AR return pill.
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 52.dp, end = 12.dp),
            ) {
                if (aiFocusActive) {
                    Surface(
                        color = Color(0xD9101418),
                        contentColor = Color(0xFF7FDBFF),
                        shape = RoundedCornerShape(50),
                        onClick = exitAiFocus,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Videocam,
                                contentDescription = "Back to Live AR",
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Live AR", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                // Quick shutter button stays accessible even when controls are hidden or chat is open.
                Surface(
                    color = Color(0xD9101418),
                    contentColor = Color.White,
                    shape = RoundedCornerShape(50),
                    onClick = takeScreenshot,
                ) {
                    Icon(
                        imageVector = Icons.Default.PhotoCamera,
                        contentDescription = "Take Screenshot",
                        modifier = Modifier.padding(8.dp).size(18.dp),
                    )
                }
            }
        }

        structureNames.getOrNull(settings.selectedStructure)?.takeIf { use3D && useFilament }?.let { name ->
            // Place the highlighted structure pill at TopStart when top-end action pills are visible.
            StatusPill(
                text = name,
                modifier = if (aiFocusActive) {
                    Modifier.align(Alignment.TopStart).statusBarsPadding()
                        .padding(top = 52.dp, start = 12.dp, end = 156.dp)
                } else {
                    Modifier.align(Alignment.TopCenter).statusBarsPadding()
                        .padding(top = if (showFallbackHint && nothingTracked) 104.dp else 52.dp)
                },
            )
        }

        // Non-blocking fallback offer; never switches mode by itself.
        if (!hideChromeForCapture && showFallbackHint && nothingTracked) {
            Surface(
                color = Color(0xD9101418), contentColor = Color.White, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 52.dp, start = 24.dp, end = 24.dp),
            ) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Show a hand, or both joints of a limb. Too close?",
                        Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { manual = true; controlsOpen = true }) { Text("Align manually") }
                }
            }
        }

        // Structure info panel - shown when a structure is tapped (hidden while expanded chat is open or capturing)
        if (!hideChromeForCapture && (!chatOpen || chatMinimized)) {
            selectedStructureId.takeIf { it >= 0 }?.let { id ->
                getStructureInfoById(structureInfoList, id)?.let { structureInfo ->
                    StructureInfoPanel(
                        structure = structureInfo,
                        onDismiss = { selectedStructureId = -1 },
                        onAskGemini = { info ->
                            selectedStructureId = -1
                            chatOpen = true
                            chatMinimized = false
                            spatialIndex?.findById(info.id)?.let { focusOnEntry(it) }
                            sendChatQuestion("Explain the ${info.name}: its anatomy, function, and clinical significance.")
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth(0.9f)
                            .padding(bottom = if (chatOpen) 72.dp else if (controlsOpen) 150.dp else 20.dp)
                    )
                }
            }
        }

        // Show manual controls sheet when chat is closed; otherwise show the Gemini chat overlay.
        if (!hideChromeForCapture && !chatOpen) {
            ExtendedFloatingActionButton(
                onClick = {
                    chatOpen = true
                    chatMinimized = false
                },
                icon = {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = "Ask Gemini AI",
                    )
                },
                text = { Text("Ask Gemini") },
                containerColor = Color(0xFF173649),
                contentColor = Color(0xFF9BE7FF),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 16.dp, bottom = if (controlsOpen) 260.dp else 64.dp),
            )

            Surface(
                color = Color(0xD9101418), contentColor = Color.White,
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            ) {
            Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp)) {
                TextButton(onClick = { controlsOpen = !controlsOpen }, Modifier.align(Alignment.CenterHorizontally)) {
                    Text(if (controlsOpen) "Hide controls" else "Show controls", color = Color.White)
                }
                if (controlsOpen) {
                    Choice(listOf("Auto-track", "Manual"), if (manual) 1 else 0) { manual = it == 1 }

                    if (manual) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BodyPart.entries.forEach { part ->
                                FilterChip(selected = manualPart == part, onClick = { manualPart = part }, label = { Text(part.label) })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (manualPart != BodyPart.TORSO) {
                                Choice(listOf("Left", "Right"), if (manualSide == Side.LEFT) 0 else 1, Modifier.weight(1f)) {
                                    manualSide = if (it == 0) Side.LEFT else Side.RIGHT
                                }
                            }
                            TextButton(onClick = { placement = placement.copy(angle = placement.angle + Math.PI.toFloat()) }) {
                                Text("Flip ends", color = Color.White)
                            }
                            TextButton(onClick = { placement = ManualPlacement(); spin = 0f; tilt = 0f }) { Text("Reset", color = Color.White) }
                        }
                        if (use3D) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Drag to", Modifier.padding(end = 12.dp), style = MaterialTheme.typography.labelLarge)
                            Choice(listOf("Move", "Spin 3D"), if (spinMode) 1 else 0, Modifier.weight(1f)) { spinMode = it == 1 }
                        }
                    }

                    val views = if (manual) listOf(ViewChoice.FRONT, ViewChoice.BACK) else ViewChoice.entries
                    val shownView = if (manual && viewChoice == ViewChoice.AUTO) ViewChoice.FRONT else viewChoice
                    // In tracked 3D the visible side follows from the body's real orientation.
                    if (manual || !use3D) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Side shown", Modifier.padding(end = 12.dp), style = MaterialTheme.typography.labelLarge)
                        Choice(views.map { it.label }, views.indexOf(shownView), Modifier.weight(1f)) { viewChoice = views[it] }
                    }

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(use3D, { use3D = !use3D }, { Text("3D") })
                        if (use3D) FilterChip(useFilament, { useFilament = !useFilament }, { Text("Filament") })
                        FilterChip(settings.showBones, { settings = settings.copy(showBones = !settings.showBones) }, { Text("Bones") })
                        FilterChip(settings.showMuscles, { settings = settings.copy(showMuscles = !settings.showMuscles) }, { Text("Muscles") })
                        FilterChip(settings.showTendons, { settings = settings.copy(showTendons = !settings.showTendons) }, { Text("Tendons") })
                        FilterChip(settings.showLabels, { settings = settings.copy(showLabels = !settings.showLabels) }, { Text("Labels") })
                        if (use3D && !useFilament) FilterChip(settings.showShadow, { settings = settings.copy(showShadow = !settings.showShadow) }, { Text("Shadow") })
                        if (use3D && !useFilament && ar != null) FilterChip(settings.occlusion, { settings = settings.copy(occlusion = !settings.occlusion) }, { Text("Occlusion") })
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Opacity", Modifier.padding(end = 12.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(
                            value = settings.opacity,
                            onValueChange = { settings = settings.copy(opacity = it) },
                            valueRange = 0.15f..1f,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    
                    // Screenshot button: captures camera + 3D/2D anatomy + labels and saves to Photos.
                    Button(
                        onClick = takeScreenshot,
                        enabled = !isTakingScreenshot,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoCamera,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (isTakingScreenshot) "Saving…" else "Take Screenshot")
                    }
                }
            }
        }
        } else if (!hideChromeForCapture) {
            GeminiChatSheet(
                messages = messages,
                isThinking = isAiThinking,
                statusText = aiStatusText,
                minimized = chatMinimized,
                hasApiKey = hasApiKey,
                onToggleMinimized = { chatMinimized = !chatMinimized },
                onClose = { chatOpen = false },
                onSendQuestion = sendChatQuestion,
                onFocusStructure = focusOnEntry,
                onOpenKeySettings = { showKeyDialog = true },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        if (showKeyDialog) {
            GeminiApiKeyDialog(
                onDismiss = { showKeyDialog = false },
                onSaved = { hasApiKey = GeminiKeyStore.hasApiKey(context) },
            )
        }
        }

        // Camera shutter flash overlay shown briefly after a screenshot completes.
        if (shutterFlashAlpha.value > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White.copy(alpha = shutterFlashAlpha.value))
            )
        }

        // Rendered last so ARCore notices and Screenshot "Saved / Share" banners stay on top.
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 8.dp),
        )
    }
}

/**
 * Computes the signed shortest angular distance in radians (`-PI..PI`) from [from] to [to]
 * so 3D spin animations always rotate the shortest way round.
 */
private fun shortestAngleDelta(from: Float, to: Float): Float {
    val twoPi = (2.0 * Math.PI).toFloat()
    var delta = (to - from) % twoPi
    if (delta > Math.PI.toFloat()) delta -= twoPi
    if (delta < -Math.PI.toFloat()) delta += twoPi
    return delta
}

/**
 * Maps upright-image pixels to view pixels: as ARCore reports it, or else for a centre-cropped
 * (FILL_CENTER) preview.
 */
private fun imageToViewTransform(frame: TrackingFrame, view: IntSize): Pair<Float, Offset> {
    if (frame.imageWidth == 0 || frame.imageHeight == 0) return 1f to Offset.Zero
    frame.toView?.let { return it.scale to Offset(it.dx, it.dy) }
    val scale = max(view.width / frame.imageWidth.toFloat(), view.height / frame.imageHeight.toFloat())
    return scale to Offset(
        (view.width - frame.imageWidth * scale) / 2f,
        (view.height - frame.imageHeight * scale) / 2f,
    )
}

@Composable
private fun StatusPill(text: String, modifier: Modifier = Modifier) {
    Surface(color = Color(0xD9101418), contentColor = Color.White, shape = RoundedCornerShape(50), modifier = modifier) {
        Text(text, Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Choice(options: List<String>, selected: Int, modifier: Modifier = Modifier.fillMaxWidth(), onSelect: (Int) -> Unit) {
    SingleChoiceSegmentedButtonRow(modifier) {
        options.forEachIndexed { i, label ->
            SegmentedButton(
                selected = i == selected,
                onClick = { onSelect(i) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
            ) { Text(label) }
        }
    }
}
