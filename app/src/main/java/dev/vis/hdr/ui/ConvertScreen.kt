package dev.vis.hdr.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.vis.hdr.data.Job
import dev.vis.hdr.data.JobState
import dev.vis.hdr.data.Jobs
import dev.vis.hdr.data.Settings
import dev.vis.hdr.ui.components.ConnectedChoice
import dev.vis.hdr.ui.components.LocalBottomInset
import dev.vis.hdr.ui.components.ShapeBadge
import dev.vis.hdr.ui.components.segmentedShape
import dev.vis.hdr.ui.theme.HdrGradient
import dev.vis.hdr.video.PeakOptions
import dev.vis.hdr.video.Preset
import dev.vis.hdr.video.Quality
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ConvertScreen(vm: HdrViewModel) {
    val selected by vm.selected.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val support by vm.support.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(vm::open) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.convert() }
    fun choose() = pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    fun convert() {
        // Ask once for notifications so progress is visible with the app closed; convert either way.
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else vm.convert()
    }

    val bottom = LocalBottomInset.current
    // Where the live player is while it plays (null when paused), so the slider follows it.
    var livePosition by remember(selected?.info?.uri) { androidx.compose.runtime.mutableStateOf<Long?>(null) }
    // A newly queued job appears at the top; bring it into view instead of leaving the list scrolled down.
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val jobCount = jobs.size
    androidx.compose.runtime.LaunchedEffect(jobCount) { if (jobCount > 0) listState.animateScrollToItem(0) }
    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding(),
        state = listState,
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val m = Modifier.widthIn(max = 720.dp).fillMaxWidth()
        item {
            Row(m.padding(start = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("HDRify", style = MaterialTheme.typography.headlineMediumEmphasized, modifier = Modifier.weight(1f))
                if (selected != null) IconButton(onClick = vm::clearSelection) { Icon(Icons.Rounded.Close, "Close video") }
            }
        }
        val sel = selected
        val problem = when {
            sel?.info?.isImage == true -> support.imageProblem
            sel != null -> support.videoProblem
            else -> support.videoProblem?.let { v -> support.imageProblem?.let { v } ?: "$v Photos still work: they become Ultra HDR." }
        }
        problem?.let { p -> item { ProblemCard(p, m, sel?.info?.isImage == true) } }
        items(jobs.filter { it.state != JobState.CANCELLED }.reversed(), key = { it.id }) { job -> JobCard(job, m.animateItem()) }

        val s = selected
        if (s == null) {
            item { EmptyState(m, onChoose = ::choose) }
        } else {
            item {
                val headroom by vm.screenHeadroom.collectAsStateWithLifecycle()
                PreviewCard(
                    preview, settings.hdrPreview, s.info, settings.look, s.positionUs,
                    hdrScreen = settings.hdrPreview && headroom > 1.5f,
                    onPosition = { livePosition = it },
                    onPaused = vm::seekTo,
                    modifier = m,
                )
            }
            if (!s.info.isImage) item {
                SeekRow((livePosition ?: s.positionUs).toFloat() / s.info.durationUs.coerceAtLeast(1), s.info.durationUs, m, onSeek = vm::seek)
            }
            item {
                FlowRow(m.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoChip(s.info.name, if (s.info.isImage) Icons.Rounded.Image else Icons.Rounded.VideoFile, Modifier.widthIn(max = 260.dp))
                    InfoChip("${s.info.displayWidth}×${s.info.displayHeight}")
                    if (!s.info.isImage) {
                        InfoChip(String.format(Locale.US, "%.0f fps", s.info.frameRate))
                        InfoChip(formatDuration(s.info.durationUs / 1000))
                    }
                    InfoChip(s.info.codecLabel + if (s.info.isHdr) " · HDR" else " · SDR")
                    if (s.info.sizeBytes > 0) InfoChip(formatBytes(s.info.sizeBytes))
                }
            }
            item { LookControls(settings, m) { t -> vm.updateSettings(t) } }
            item {
                val big = ButtonDefaults.MediumContainerHeight
                Button(
                    onClick = ::convert,
                    enabled = problem == null && !s.info.isHdr,
                    shapes = ButtonDefaults.shapesFor(big),
                    contentPadding = ButtonDefaults.contentPaddingFor(big),
                    modifier = m.heightIn(min = big),
                ) {
                    Icon(Icons.Rounded.HdrOn, null, Modifier.size(ButtonDefaults.iconSizeFor(big)))
                    Spacer(Modifier.size(ButtonDefaults.iconSpacingFor(big)))
                    Text(
                        when {
                            jobs.any { it.active } -> "Add to queue"
                            s.info.isImage -> "Make Ultra HDR photo"
                            else -> "Convert to HDR10+"
                        },
                        style = ButtonDefaults.textStyleFor(big),
                    )
                }
            }
            item {
                Text(
                    if (s.info.isImage) "Saved to Pictures/HDRify as an Ultra HDR JPEG: the original for normal screens, plus a gain map that makes it glow on HDR screens."
                    else "Saved to Movies/HDRify as 10-bit HEVC with HDR10+ metadata on every frame. Runs on the GPU; you can leave the app.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = m.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier, onChoose: () -> Unit) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        HeroArt()
        Spacer(Modifier.height(20.dp))
        Text("Make anything HDR", style = MaterialTheme.typography.headlineLargeEmphasized, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            "An AI model on your GPU turns ordinary videos and photos into bright, colourful HDR that lights up HDR screens.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))
        val big = ButtonDefaults.MediumContainerHeight
        Button(
            onClick = onChoose,
            shapes = ButtonDefaults.shapesFor(big),
            contentPadding = ButtonDefaults.contentPaddingFor(big),
            modifier = Modifier.fillMaxWidth().heightIn(min = big),
        ) {
            Icon(Icons.Rounded.VideoFile, null, Modifier.size(ButtonDefaults.iconSizeFor(big)))
            Spacer(Modifier.size(ButtonDefaults.iconSpacingFor(big)))
            Text("Choose a video or photo", style = ButtonDefaults.textStyleFor(big), textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(28.dp))
        val features = listOf(
            Triple(Icons.Rounded.AutoAwesome, "AI inverse tone mapping", "HDRTVNet++ reads each scene and expands it to HDR, frame by frame, with no flicker."),
            Triple(Icons.Rounded.HdrOn, "HDR10+ video, Ultra HDR photos", "Videos get HDR10+ metadata on every frame; photos become Ultra HDR JPEGs that still look right everywhere."),
            Triple(Icons.Rounded.Memory, "All on the GPU", "The neural network, the colour grade and the HDR10+ analysis run as GPU shaders."),
            Triple(Icons.Rounded.WbSunny, "Bright and colourful", "Vivid lifts brightness, makes highlights glow and boosts muted colours without clipping."),
            Triple(Icons.Rounded.Lock, "Private", "Nothing is uploaded. No account, no ads, no tracking."),
        )
        val shapes = listOf(MaterialShapes.Cookie6Sided, MaterialShapes.Gem, MaterialShapes.Clover4Leaf, MaterialShapes.Sunny, MaterialShapes.Arch)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            features.forEachIndexed { i, (icon, title, body) ->
                Surface(shape = segmentedShape(i, features.size), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        ShapeBadge(icon, shapes[i], size = 44.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "Tip: share videos and photos to HDRify from your gallery.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun HeroArt() {
    val t = rememberInfiniteTransition(label = "hero")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(30_000, easing = LinearEasing)), label = "spin")
    val bob by t.animateFloat(-6f, 6f, infiniteRepeatable(tween(2_600), RepeatMode.Reverse), label = "bob")
    val glow by t.animateFloat(0.85f, 1f, infiniteRepeatable(tween(1_800), RepeatMode.Reverse), label = "glow")
    Box(Modifier.size(232.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(200.dp)
                .graphicsLayer { rotationZ = spin; scaleX = glow; scaleY = glow }
                .clip(MaterialShapes.Cookie12Sided.toShape())
                .background(HdrGradient),
        )
        Icon(Icons.Rounded.HdrOn, null, Modifier.size(96.dp), tint = Color.White)
        Surface(
            shape = MaterialShapes.Sunny.toShape(),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            modifier = Modifier.align(Alignment.TopEnd).offset(y = bob.dp).size(64.dp).graphicsLayer { rotationZ = -spin * 2 },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(26.dp).graphicsLayer { rotationZ = spin * 2 }, tint = MaterialTheme.colorScheme.onTertiaryContainer)
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .offset(x = 6.dp, y = (-bob).dp)
                .size(40.dp)
                .clip(MaterialShapes.Pill.toShape())
                .background(MaterialTheme.colorScheme.secondaryContainer),
        )
    }
}

@Composable
private fun ProblemCard(text: String, modifier: Modifier, image: Boolean) {
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, modifier = modifier) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.ErrorOutline, null)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(if (image) "This phone can't make HDR photos" else "This phone can't make HDR video", style = MaterialTheme.typography.titleMedium)
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** SDR frame on the left of the handle, the GPU's HDR10+ result on the right. Drag to compare. */
@Composable
private fun PreviewCard(
    p: PreviewUi,
    hdr: Boolean,
    info: dev.vis.hdr.video.VideoInfo,
    look: dev.vis.hdr.video.Look,
    positionUs: Long,
    hdrScreen: Boolean,
    onPosition: (Long?) -> Unit,
    onPaused: (Long) -> Unit,
    modifier: Modifier,
) {
    val image = info.isImage
    val before = p.before
    val after = p.after
    var split by remember { mutableFloatStateOf(0.5f) }
    val ratio = if (!image && info.displayHeight > 0) info.displayWidth.toFloat() / info.displayHeight
    else before?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
    val context = LocalContext.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    // Live playback through the GPU pipeline (videos only).
    val player = remember(info.uri) { if (image) null else dev.vis.hdr.gpu.VideoPlayer(context.applicationContext, info) }
    var playing by remember(info.uri) { androidx.compose.runtime.mutableStateOf(false) }
    var liveMeta by remember(info.uri) { androidx.compose.runtime.mutableStateOf<dev.vis.hdr.video.Hdr10PlusFrame?>(null) }
    var liveError by remember(info.uri) { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.compose.runtime.DisposableEffect(player) { onDispose { player?.stop() } }
    androidx.compose.runtime.SideEffect { player?.look = look; player?.split = split }
    val background = MaterialTheme.colorScheme.surfaceContainer.toArgb()
    val radiusPx = with(density) { 28.dp.toPx() }
    androidx.compose.runtime.LaunchedEffect(player, positionUs) { player?.resumeFrom(positionUs) }
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier) {
        Column {
            BoxWithConstraints(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(ratio.coerceIn(0.5f, 2.4f))
                    // A SurfaceView punches through the window; a clip or background here would cover it.
                    // While playing, the player's shader draws the rounded corners instead.
                    .then(if (playing) Modifier else Modifier.clip(RoundedCornerShape(28.dp)).background(Color.Black)),
            ) {
                val widthPx = constraints.maxWidth.toFloat()
                if (playing && player != null) {
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            android.view.SurfaceView(ctx).apply {
                                val view = this
                                holder.addCallback(object : android.view.SurfaceHolder.Callback {
                                    override fun surfaceCreated(h: android.view.SurfaceHolder) {}
                                    override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, w: Int, hh: Int) {
                                        val from = player.positionUs
                                        player.start(
                                            h.surface, w, hh, from,
                                            dev.vis.hdr.gpu.VideoPlayer.Style(radiusPx, background, hdrScreen),
                                            onFrame = { pos, meta -> view.post { liveMeta = meta; onPosition(pos) } },
                                            onEnd = { view.post { playing = false } },
                                            onError = { msg -> view.post { liveError = msg; playing = false } },
                                        )
                                    }
                                    override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
                                        val pos = player.stop()
                                        view.post { onPosition(null); onPaused(pos) }
                                    }
                                })
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    if (before != null) {
                        Image(before.asImageBitmap(), "Original", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    }
                    if (after != null) {
                        Image(
                            after.asImageBitmap(), "HDR preview",
                            Modifier.fillMaxSize().drawWithContent { clipRect(left = size.width * split) { this@drawWithContent.drawContent() } },
                            contentScale = ContentScale.Fit,
                        )
                        Box(Modifier.fillMaxHeight().width(3.dp).offset(x = with(density) { (widthPx * split).toDp() } - 1.5.dp).background(Color.White))
                    }
                }
                // Drag anywhere to move the split (works while playing too).
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        detectDragGestures { change, _ -> split = (change.position.x / size.width).coerceIn(0f, 1f) }
                    },
                )
                if (after != null || playing) {
                    // A plain Box, not a Surface: Surface swallows touches, so drags starting on the handle were lost.
                    Box(
                        Modifier.align(Alignment.CenterStart)
                            .offset(x = with(density) { (widthPx * split).toDp() } - 18.dp)
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Color.White),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Rounded.SwapHoriz, "Drag to compare", Modifier.size(22.dp), tint = Color.Black) }
                }
                Tag("SDR", Modifier.align(Alignment.TopStart).padding(12.dp), Color.Black.copy(alpha = 0.55f))
                Tag(if (image) "Ultra HDR" else "HDR10+", Modifier.align(Alignment.TopEnd).padding(12.dp), null)
                if (player != null) {
                    androidx.compose.material3.FilledIconButton(
                        onClick = { liveError = null; if (!playing) liveMeta = null; playing = !playing },
                        shapes = androidx.compose.material3.IconButtonDefaults.shapes(),
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp).size(52.dp),
                    ) {
                        Icon(
                            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            if (playing) "Pause" else "Play",
                            Modifier.size(28.dp),
                        )
                    }
                }
                if ((playing && liveMeta == null) || (!playing && (p.rendering || (after == null && p.error == null)))) {
                    LoadingIndicator(Modifier.align(Alignment.Center).size(56.dp))
                }
            }
            val meta = if (playing) liveMeta ?: p.metadata else p.metadata
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        liveError != null -> "Playback stopped: $liveError"
                        p.error != null && !playing -> p.error
                        playing && meta != null -> "Live · peak ${meta.peakNits.roundToInt()} nits · average ${(meta.averageMaxRgb / 10.0).roundToInt()} nits"
                        playing -> "Starting playback on the GPU…"
                        meta != null -> "Peak ${meta.peakNits.roundToInt()} nits · average ${(meta.averageMaxRgb / 10.0).roundToInt()} nits · GPU ${p.gpuMs} ms"
                        else -> "Running the AI on the GPU…"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (p.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!hdr) {
                Text(
                    "HDR preview is off in Settings, so highlights look clipped here. The file itself is full HDR.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun Tag(text: String, modifier: Modifier, background: Color?) {
    Box(
        modifier
            .clip(CircleShape)
            .then(if (background != null) Modifier.background(background) else Modifier.background(HdrGradient))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) { Text(text, style = MaterialTheme.typography.labelMediumEmphasized, color = Color.White) }
}

@Composable
private fun SeekRow(fraction: Float, durationUs: Long, modifier: Modifier, onSeek: (Float) -> Unit) {
    var value by remember(fraction) { mutableFloatStateOf(fraction) }
    Row(modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(formatDuration((durationUs * value).toLong() / 1000), style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(48.dp))
        Slider(value = value, onValueChange = { value = it }, onValueChangeFinished = { onSeek(value) }, modifier = Modifier.weight(1f))
        Text(formatDuration(durationUs / 1000), style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(48.dp), textAlign = TextAlign.End)
    }
}

@Composable
private fun InfoChip(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, modifier: Modifier = Modifier) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) { Icon(icon, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun LookControls(s: Settings, modifier: Modifier, update: ((Settings) -> Settings) -> Unit) {
    Column(modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Look", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
        val custom = s.preset == Preset.CUSTOM
        val count = if (custom) 6 else 3
        Block(0, count) {
            ConnectedChoice(Preset.entries, s.preset, { it.label }, { p -> update { it.copy(preset = p) } }, Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Text(
                when (s.preset) {
                    Preset.NATURAL -> "Only the AI: an accurate HDR10 grade, as a colourist would master it."
                    Preset.VIVID -> "Brighter, glowing highlights and richer colour. Made for phones and TVs."
                    Preset.PUNCHY -> "Everything turned up. Bold, bright and saturated."
                    Preset.CUSTOM -> "Your own settings."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(custom) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SliderBlock(1, count, "Brightness", String.format(Locale.US, "%+.1f EV", s.exposure), s.exposure, -1f..2f) { v -> update { it.copy(exposure = v) } }
                SliderBlock(2, count, "Highlights", "${(s.highlights * 100).roundToInt()}%", s.highlights, 0f..1f) { v -> update { it.copy(highlights = v) } }
                SliderBlock(3, count, "Colour", "${(s.vibrance * 100).roundToInt()}%", s.vibrance, -0.5f..1f) { v -> update { it.copy(vibrance = v) } }
            }
        }
        Block(count - 2, count) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Peak brightness", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text("${s.peakNits} nits", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(10.dp))
            ConnectedChoice(PeakOptions, s.peakNits, { it.toString() }, { n -> update { it.copy(peakNits = n) } }, Modifier.fillMaxWidth())
        }
        Block(count - 1, count) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Quality", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            ConnectedChoice(Quality.entries, s.quality, { it.label }, { q -> update { it.copy(quality = q) } }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Block(index: Int, count: Int, content: @Composable () -> Unit) {
    Surface(shape = segmentedShape(index, count), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun SliderBlock(index: Int, count: Int, title: String, label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Block(index, count) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = v, onValueChange = { v = it; onChange(it) }, valueRange = range)
    }
}

@Composable
private fun JobCard(job: Job, modifier: Modifier) {
    val context = LocalContext.current
    val running = job.state == JobState.RUNNING
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (icon, shape) = when (job.state) {
                    JobState.DONE -> Icons.Rounded.HdrOn to MaterialShapes.Sunny
                    JobState.FAILED -> Icons.Rounded.ErrorOutline to MaterialShapes.Cookie4Sided
                    else -> Icons.Rounded.AutoAwesome to MaterialShapes.Cookie9Sided
                }
                if (running) {
                    LoadingIndicator(Modifier.size(44.dp))
                } else {
                    ShapeBadge(
                        icon, shape, size = 44.dp,
                        container = if (job.state == JobState.FAILED) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                        content = if (job.state == JobState.FAILED) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(job.result?.displayName ?: job.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val p = job.progress
                    Text(
                        when (job.state) {
                            JobState.QUEUED -> "Waiting in the queue"
                            JobState.RUNNING -> if (p == null) "Starting the GPU…" else if (job.request.isImage) "Running the AI… ${(p.fraction * 100).toInt()}%" else buildString {
                                append("${(p.fraction * 100).toInt()}% · ${String.format(Locale.US, "%.1f", p.fps)} fps")
                                p.etaMs?.let { append(" · ${formatEta(it)} left") }
                            }
                            JobState.DONE -> job.result?.let { r ->
                                if (job.request.isImage) "Ultra HDR · ${r.width}×${r.height} · peak ${r.peakNits} nits" else "${r.width}×${r.height} · peak ${r.peakNits} nits · ${formatDuration(r.elapsedMs)}" + if (!r.audioCopied && job.request.keepAudio) " · no audio" else ""
                            }.orEmpty()
                            JobState.FAILED -> job.error ?: "Failed"
                            JobState.CANCELLED -> "Cancelled"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (job.state == JobState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (job.active) {
                    IconButton(onClick = { Jobs.cancel(job.id) }) { Icon(Icons.Rounded.Close, "Cancel") }
                } else {
                    IconButton(onClick = { Jobs.dismiss(job.id) }) { Icon(Icons.Rounded.Close, "Dismiss") }
                }
            }
            if (running) {
                Spacer(Modifier.height(14.dp))
                val p = job.progress?.fraction
                if (p == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                else LinearWavyProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            }
            val result = job.result
            if (result != null) {
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val mime = if (job.request.isImage) "image/jpeg" else "video/mp4"
                    FilledTonalButton(onClick = { openMedia(context, result.output, mime) }, shapes = ButtonDefaults.shapes()) {
                        Icon(if (job.request.isImage) Icons.Rounded.Image else Icons.Rounded.PlayArrow, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                        Text(if (job.request.isImage) "View" else "Play")
                    }
                    TextButton(onClick = { shareMedia(context, result.output, mime) }) {
                        Icon(Icons.Rounded.Share, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                        Text("Share")
                    }
                }
            }
        }
    }
}

