package com.example.anatomylens.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.anatomylens.ar.Skeleton3D
import com.example.anatomylens.ar.SkeletonBuilder
import com.example.anatomylens.model.BodyPart
import com.example.anatomylens.model.BodyView
import com.example.anatomylens.model.Side
import com.example.anatomylens.model.TrackedPart
import com.example.anatomylens.model.TrackingFrame
import com.example.anatomylens.render.AnatomyRenderer
import com.example.anatomylens.render.Canvas2DAnatomyRenderer
import com.example.anatomylens.render.MeshOverlay
import com.example.anatomylens.render.OverlaySettings
import com.example.anatomylens.tracking.BodyTracker
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import kotlin.math.max

private enum class ViewChoice(val label: String) { AUTO("Auto"), FRONT("Front"), BACK("Back") }

@Composable
fun AnatomyScreen() {
    val context = LocalContext.current
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
    LaunchedEffect(Unit) { if (!hasCamera) launcher.launch(Manifest.permission.CAMERA) }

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

    // --- 2D fallback renderer; the 3D mesh is drawn by MeshOverlay
    val renderer: AnatomyRenderer = remember { Canvas2DAnatomyRenderer() }

    // --- UI state
    var settings by remember { mutableStateOf(OverlaySettings()) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var viewChoice by rememberSaveable { mutableStateOf(ViewChoice.AUTO) }
    var manualPart by rememberSaveable { mutableStateOf(BodyPart.FOREARM) }
    var manualSide by rememberSaveable { mutableStateOf(Side.RIGHT) }
    var placement by remember { mutableStateOf(ManualPlacement()) }
    var controlsOpen by rememberSaveable { mutableStateOf(true) }
    var use3D by rememberSaveable { mutableStateOf(true) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }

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
        manual -> SkeletonBuilder.fromParts(parts)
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

    Box(Modifier.fillMaxSize().onSizeChanged { viewSize = it }) {
        CameraPreview(tracker, executor, Modifier.fillMaxSize())

        if (use3D) MeshOverlay(skeleton, settings, Modifier.fillMaxSize(), if (manual) null else frame.sceneColor)
        else renderer.Render(parts, settings, Modifier.fillMaxSize())

        if (manual) {
            parts.firstOrNull()?.let { AlignmentGuide(it, Modifier.fillMaxSize()) }
            // Drag to move, pinch to resize, twist to rotate the guide.
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, rotation ->
                        val p = placement
                        placement = p.copy(
                            center = Offset(
                                (p.center.x + pan.x / size.width).coerceIn(0f, 1f),
                                (p.center.y + pan.y / size.height).coerceIn(0f, 1f),
                            ),
                            length = (p.length * zoom).coerceIn(0.1f, 1.5f),
                            angle = p.angle + Math.toRadians(rotation.toDouble()).toFloat(),
                        )
                    }
                }
            )
        }

        StatusPill(
            text = when {
                manual -> "Manual: drag, pinch and twist to line the guide up"
                parts.isEmpty() -> "Looking for a body…"
                else -> "Tracking " + parts.map { it.part.label.lowercase() }.distinct().joinToString(", ")
            },
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp),
        )

        // Non-blocking fallback offer; never switches mode by itself.
        if (showFallbackHint && nothingTracked) {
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
                            TextButton(onClick = { placement = ManualPlacement() }) { Text("Reset", color = Color.White) }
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
                        FilterChip(settings.showBones, { settings = settings.copy(showBones = !settings.showBones) }, { Text("Bones") })
                        FilterChip(settings.showMuscles, { settings = settings.copy(showMuscles = !settings.showMuscles) }, { Text("Muscles") })
                        FilterChip(settings.showTendons, { settings = settings.copy(showTendons = !settings.showTendons) }, { Text("Tendons") })
                        FilterChip(settings.showLabels, { settings = settings.copy(showLabels = !settings.showLabels) }, { Text("Labels") })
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
                }
            }
        }
    }
}

/** Maps upright-image pixels to view pixels for a centre-cropped (FILL_CENTER) preview. */
private fun imageToViewTransform(frame: TrackingFrame, view: IntSize): Pair<Float, Offset> {
    if (frame.imageWidth == 0 || frame.imageHeight == 0) return 1f to Offset.Zero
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
