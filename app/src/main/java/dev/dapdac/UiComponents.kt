package dev.dapdac

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun humanize(status: String): String {
    return when {
        status.startsWith("Connection lost") -> "Connection lost. Retrying automatically…"
        status.startsWith("Giving up") -> "Gave up reconnecting. Tap Start streaming again."
        status.contains("Connection refused") -> "The Receiver isn't listening. Start the receiver first."
        status.contains("Screen capture failed") -> "Screen capture permission was denied or expired. Tap Start streaming again."
        status.contains("no controller") -> "No media player is active. Play something first."
        else -> status
    }
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0L) "%d:%02d:%02d".format(hrs, mins, secs) else "%d:%02d".format(mins, secs)
}

enum class ConnTone { CONNECTED, LISTENING, WAITING, OFF }

data class TransportConnRow(
    val name: String,
    val stateLabel: String,
    val tone: ConnTone
)

private enum class StatusTone { ACTIVE, WAITING, PAUSED, WARNING, IDLE }

private fun classifyStatus(status: String): Pair<String, StatusTone> = when {
    status.startsWith("Playing") || status.startsWith("Streaming") ||
        status.startsWith("Mixing") || status.startsWith("Hotspot ON") ||
        status.contains("Source playing") ->
        "Active" to StatusTone.ACTIVE
    status.contains("paused", ignoreCase = true) ->
        "Paused" to StatusTone.PAUSED
    status.contains("failed", ignoreCase = true) ||
        status.contains("denied", ignoreCase = true) ||
        status.contains("required", ignoreCase = true) ||
        status.contains("Giving up") ||
        status.contains("refused") ||
        status.contains("Could not") ||
        status.contains("not connected") ->
        "Attention" to StatusTone.WARNING
    status.startsWith("Waiting") || status.startsWith("Connecting") ||
        status.startsWith("Reconnecting") || status.startsWith("Binding") ||
        status.startsWith("Preparing") || status.startsWith("Bluetooth SPP listening") ||
        status.startsWith("Bluetooth & Network") || status.startsWith("Sender disconnected") ||
        status.startsWith("USB open") || status.startsWith("USB accessory") ||
        status.startsWith("Switching to USB") ->
        "Waiting" to StatusTone.WAITING
    else -> "Idle" to StatusTone.IDLE
}

@Composable
fun DacCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
        content = content
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatusCard(
    title: String,
    status: String,
    connections: List<TransportConnRow> = emptyList()
) {
    val cleanStatus = humanize(status)
    val (badgeLabel, tone) = classifyStatus(cleanStatus)
    val (badgeContainer, badgeContent) = when (tone) {
        StatusTone.ACTIVE -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        StatusTone.WAITING -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        StatusTone.PAUSED -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        StatusTone.WARNING -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        StatusTone.IDLE -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }
    DacCard(modifier = Modifier.testTag("status_card")) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(999.dp), color = badgeContainer) {
                    Text(
                        badgeLabel,
                        style = MonoMetricStyle,
                        color = badgeContent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
            }
            Text(cleanStatus, style = MaterialTheme.typography.titleLarge)

            if (connections.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                FlowRow(
                    modifier = Modifier.fillMaxWidth().testTag("transport_connections_row"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    connections.forEach { row ->
                        val (bg, fg, dot) = when (row.tone) {
                            ConnTone.CONNECTED -> Triple(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer,
                                MaterialTheme.colorScheme.primary
                            )
                            ConnTone.LISTENING -> Triple(
                                MaterialTheme.colorScheme.secondaryContainer,
                                MaterialTheme.colorScheme.onSecondaryContainer,
                                MaterialTheme.colorScheme.secondary
                            )
                            ConnTone.WAITING -> Triple(
                                MaterialTheme.colorScheme.tertiaryContainer,
                                MaterialTheme.colorScheme.onTertiaryContainer,
                                MaterialTheme.colorScheme.tertiary
                            )
                            ConnTone.OFF -> Triple(
                                MaterialTheme.colorScheme.surfaceContainer,
                                MaterialTheme.colorScheme.onSurfaceVariant,
                                MaterialTheme.colorScheme.outline
                            )
                        }
                        Surface(shape = RoundedCornerShape(10.dp), color = bg) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(dot, RoundedCornerShape(999.dp))
                                )
                                Text(
                                    "${row.name}: ${row.stateLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = fg,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun NowPlayingHeroCard(
    snapshot: NowPlayingSnapshot,
    headerLabel: String,
    isPaused: Boolean,
    showControls: Boolean,
    onSeekToMs: (Long) -> Unit,
    onPrevTap: () -> Unit,
    onPlayPauseTap: () -> Unit,
    onNextTap: () -> Unit,
    onSeekStep: (forward: Boolean, stepSec: Int) -> Unit,
    onSeekEnd: () -> Unit,
    onVolDown: () -> Unit = {},
    onVolUp: () -> Unit = {},
    showVolumeButtons: Boolean = true
) {
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var livePosMs by remember(snapshot.title, snapshot.positionMs, snapshot.positionUpdatedElapsedMs) {
        mutableLongStateOf(snapshot.estimatedPositionMs())
    }

    LaunchedEffect(snapshot.isPlaying, snapshot.durationMs, snapshot.title, snapshot.positionMs) {
        if (snapshot.isPlaying && snapshot.durationMs > 0L) {
            while (true) {
                if (!dragging) {
                    livePosMs = snapshot.estimatedPositionMs()
                }
                delay(350L)
            }
        } else {
            livePosMs = snapshot.estimatedPositionMs()
        }
    }

    val accentColor = remember(snapshot.accentArgb) {
        if (snapshot.accentArgb != 0) Color(snapshot.accentArgb).copy(alpha = 0.24f) else Color.Transparent
    }
    val hasDur = snapshot.durationMs > 0L
    val currentMs = if (dragging && hasDur) {
        (dragFraction * snapshot.durationMs).toLong().coerceIn(0L, snapshot.durationMs)
    } else {
        livePosMs.coerceAtLeast(0L)
    }
    val sliderFraction = if (hasDur) {
        if (dragging) dragFraction else (currentMs.toFloat() / snapshot.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    DacCard(
        modifier = Modifier.testTag("now_playing_hero_card"),
        borderColor = if (snapshot.accentArgb != 0) {
            Color(snapshot.accentArgb).copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        listOf(accentColor, Color.Transparent)
                    )
                )
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(headerLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (snapshot.sourceLabel.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                snapshot.sourceLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val bmp = snapshot.artBitmap
                    Box(
                        modifier = Modifier
                            .size(68.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center
                    ) {
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Album artwork",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                painterResource(R.drawable.ic_music_note),
                                contentDescription = "No album artwork",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            snapshot.title.ifBlank { "No track metadata yet" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val artistAlbum = listOf(snapshot.artist, snapshot.album)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                        Text(
                            artistAlbum.ifBlank { "Playback metadata syncs automatically" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (hasDur) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Slider(
                            value = sliderFraction,
                            onValueChange = { f ->
                                dragging = true
                                dragFraction = f.coerceIn(0f, 1f)
                            },
                            onValueChangeFinished = {
                                val seekTarget = (dragFraction * snapshot.durationMs).toLong().coerceIn(0L, snapshot.durationMs)
                                dragging = false
                                livePosMs = seekTarget
                                onSeekToMs(seekTarget)
                            },
                            modifier = Modifier.fillMaxWidth().testTag("now_playing_scrubber")
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(formatDurationMs(currentMs), style = MonoMetricStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatDurationMs(snapshot.durationMs), style = MonoMetricStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                if (showControls) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MediaStepHoldButton(
                            iconRes = R.drawable.ic_prev,
                            contentDescriptionText = "Previous or hold to rewind",
                            testTag = "media_prev_button",
                            modifier = Modifier.weight(1f),
                            onTap = onPrevTap,
                            onSeekStep = { sec -> onSeekStep(false, sec) },
                            onSeekEnd = onSeekEnd
                        )
                        Button(
                            onClick = onPlayPauseTap,
                            modifier = Modifier.weight(1.15f).heightIn(min = 48.dp).testTag("media_play_pause_button")
                        ) {
                            Icon(
                                painterResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause),
                                contentDescription = if (isPaused) "Play" else "Pause",
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (isPaused) "Play" else "Pause", maxLines = 1, softWrap = false)
                        }
                        MediaStepHoldButton(
                            iconRes = R.drawable.ic_next,
                            contentDescriptionText = "Next or hold to fast-forward",
                            testTag = "media_next_button",
                            modifier = Modifier.weight(1f),
                            onTap = onNextTap,
                            onSeekStep = { sec -> onSeekStep(true, sec) },
                            onSeekEnd = onSeekEnd
                        )
                    }
                    if (showVolumeButtons) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onVolDown,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("media_vol_down_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_vol_down), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Vol −", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = onVolUp,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("media_vol_up_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_vol_up), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Vol +", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MediaStepHoldButton(
    @DrawableRes iconRes: Int,
    contentDescriptionText: String,
    testTag: String,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
    onSeekStep: (stepSec: Int) -> Unit,
    onSeekEnd: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val interactionSource = remember { MutableInteractionSource() }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnSeekStep by rememberUpdatedState(onSeekStep)
    val currentOnSeekEnd by rememberUpdatedState(onSeekEnd)
    var isHolding by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isHolding) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = if (isHolding) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier
            .heightIn(min = 48.dp)
            .minimumInteractiveComponentSize()
            .semantics {
                role = Role.Button
                contentDescription = contentDescriptionText
            }
            .testTag(testTag)
            .indication(interactionSource, LocalIndication.current)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val press = PressInteraction.Press(down.position)
                    scope.launch { interactionSource.emit(press) }
                    var holdStarted = false
                    val holdJob = scope.launch {
                        delay(380L)
                        holdStarted = true
                        isHolding = true
                        val startMs = System.currentTimeMillis()
                        while (true) {
                            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                            val step = SeekCurve.stepForElapsed(elapsed)
                            currentOnSeekStep(step)
                            delay(Bus.seekRepeatMs.toLong().coerceIn(50L, 1500L))
                        }
                    }
                    try {
                        val up = waitForUpOrCancellation()
                        holdJob.cancel()
                        if (up != null) {
                            scope.launch { interactionSource.emit(PressInteraction.Release(press)) }
                            if (!holdStarted) {
                                currentOnTap()
                            }
                        } else {
                            scope.launch { interactionSource.emit(PressInteraction.Cancel(press)) }
                        }
                    } finally {
                        holdJob.cancel()
                        if (holdStarted) {
                            isHolding = false
                            currentOnSeekEnd()
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(painterResource(iconRes), contentDescription = null)
        }
    }
}

@Composable
fun AudioLevelMeter(
    level: Float,
    modifier: Modifier = Modifier
) {
    val animated by animateFloatAsState(
        targetValue = level.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 70),
        label = "vu_level"
    )
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val lowColor = MaterialTheme.colorScheme.primary
    val midColor = MaterialTheme.colorScheme.secondary
    val peakColor = MaterialTheme.colorScheme.error

    Canvas(modifier = modifier.fillMaxWidth().height(8.dp)) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius, size = size)
        val w = size.width * animated
        if (w > 1f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    0f to lowColor,
                    0.72f to midColor,
                    1f to peakColor
                ),
                topLeft = Offset.Zero,
                size = Size(w, size.height),
                cornerRadius = radius
            )
        }
    }
}

@Composable
fun WaveformVisualizer(
    waveform: FloatArray,
    modifier: Modifier = Modifier
) {
    val barColor = MaterialTheme.colorScheme.primary
    val peakColor = MaterialTheme.colorScheme.tertiary
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val bars = remember(waveform) { waveform.copyOf() }

    Canvas(modifier = modifier.fillMaxWidth().height(36.dp).testTag("audio_waveform_canvas")) {
        val count = bars.size.coerceAtLeast(1)
        val slotW = size.width / count
        val barW = (slotW * 0.62f).coerceAtLeast(2f)
        val centerY = size.height / 2f
        val radius = CornerRadius(barW / 2f, barW / 2f)
        drawRoundRect(
            color = trackColor,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
        )
        for (i in 0 until count) {
            val amp = bars[i].coerceIn(0f, 1f)
            val h = maxOf(3.dp.toPx(), amp * (size.height - 6.dp.toPx()))
            val x = i * slotW + (slotW - barW) / 2f
            val y = centerY - h / 2f
            drawRoundRect(
                color = if (amp > 0.78f) peakColor else barColor,
                topLeft = Offset(x, y),
                size = Size(barW, h),
                cornerRadius = radius
            )
        }
    }
}

@Composable
fun RxAudioTelemetryCard(title: String = "Audio stream") {
    val snap by TelemetryStore.rxTelemetry.collectAsState()
    AudioInfoCard(
        title = title,
        info = snap.info.ifBlank { Bus.audioInfo },
        level = snap.level,
        waveform = snap.waveform,
        kbps = snap.kbps,
        packetLossPct = snap.packetLossPct,
        bitPerfectTier = snap.bitPerfectTier,
        bitPerfectReason = snap.bitPerfectReason,
        bufferMs = snap.bufferMs,
        underrunCount = snap.underrunCount,
        jitterMs = snap.jitterMs,
        targetBufferMs = snap.targetBufferMs,
        rttMs = snap.rttMs,
        reorderedCount = snap.reorderedCount,
        concealedFrames = snap.concealedFrames,
        isTx = false
    )
}

@Composable
fun TxAudioTelemetryCard(title: String = "Audio stream") {
    val snap by TelemetryStore.txTelemetry.collectAsState()
    AudioInfoCard(
        title = title,
        info = snap.info.ifBlank { Bus.senderInfo },
        level = snap.level,
        waveform = snap.waveform,
        kbps = snap.kbps,
        packetLossPct = null,
        bitPerfectTier = snap.bitPerfectTier,
        bitPerfectReason = snap.bitPerfectReason,
        bufferMs = snap.bufferMs,
        underrunCount = snap.underrunCount,
        isTx = true
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioInfoCard(
    title: String = "Audio info",
    info: String,
    level: Float = 0f,
    waveform: FloatArray? = null,
    kbps: Int = 0,
    packetLossPct: Float? = null,
    bitPerfectTier: BitPerfectTier = BitPerfectTier.NON_BIT_PERFECT,
    bitPerfectReason: String = "",
    bufferMs: Int = 0,
    underrunCount: Int = 0,
    jitterMs: Float = 0f,
    targetBufferMs: Int = 0,
    rttMs: Float = 0f,
    reorderedCount: Int = 0,
    concealedFrames: Int = 0,
    isTx: Boolean = false
) = DacCard {
    val hasActive = info.isNotBlank() || kbps > 0 || (packetLossPct != null && packetLossPct > 0f) || jitterMs > 0f || rttMs > 0f
    val hasWave = waveform != null && waveform.any { it > 0.005f }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (hasActive) {
                val (badgeLabel, badgeBg, badgeFg) = when (bitPerfectTier) {
                    BitPerfectTier.BIT_PERFECT_HAL -> Triple(
                        if (isTx) "BIT-PERFECT SRC" else "BIT-PERFECT",
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    BitPerfectTier.DIRECT_HAL -> Triple(
                        "DIRECT HAL",
                        MaterialTheme.colorScheme.tertiaryContainer,
                        MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    BitPerfectTier.NON_BIT_PERFECT -> Triple(
                        if (isTx) "RESAMPLED / DSP" else "OS MIX / DSP",
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg,
                    modifier = Modifier.testTag(if (isTx) "tx_bit_perfect_pill" else "rx_bit_perfect_pill")
                ) {
                    Text(
                        badgeLabel,
                        style = MonoMetricStyle,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }
        }
        if (hasActive) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (kbps > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            "$kbps kbps",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (bufferMs > 0 || underrunCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            "Buf ${bufferMs} ms · $underrunCount drops",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (packetLossPct != null && packetLossPct > 0f) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            "Loss ${"%.1f".format(packetLossPct)}%",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (rttMs > 0f) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            "RTT ${"%.1f".format(rttMs)} ms",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (jitterMs > 0f || targetBufferMs > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            "Jitter ${"%.1f".format(jitterMs)} ms · Target $targetBufferMs ms",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (reorderedCount > 0 || concealedFrames > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Text(
                            "Reord $reorderedCount · PLC $concealedFrames",
                            style = MonoMetricStyle,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
        Text(
            info.ifBlank { "Idle" },
            style = MaterialTheme.typography.bodyMedium,
            color = if (info.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
        )
        if (bitPerfectReason.isNotBlank() && hasActive) {
            Text(
                bitPerfectReason,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (info.isNotBlank() || level > 0.01f || hasWave) {
            AudioLevelMeter(level = level)
            if (waveform != null) {
                WaveformVisualizer(waveform = waveform)
            }
        }
    }
}

@Composable
fun ToggleButton(
    on: Boolean,
    onLabel: String,
    offLabel: String,
    enabled: Boolean = true,
    testTag: String = "",
    onClick: () -> Unit
) {
    val mod = Modifier.fillMaxWidth().height(54.dp).let { if (testTag.isNotBlank()) it.testTag(testTag) else it }
    if (on) Button(onClick, mod, shape = RoundedCornerShape(14.dp)) { Text("● $onLabel") }
    else OutlinedButton(onClick, mod, enabled = enabled, shape = RoundedCornerShape(14.dp)) { Text(offLabel) }
}

@Composable
fun TransportChip(
    label: String,
    selected: Boolean,
    @DrawableRes iconRes: Int? = null,
    testTag: String = "",
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = if (testTag.isNotBlank()) Modifier.testTag(testTag) else Modifier,
        leadingIcon = if (iconRes != null) {
            {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else null,
        label = { Text(label, maxLines = 1, softWrap = false) }
    )
}

@Composable
fun PermissionRecoveryBanner(act: MainActivity) {
    val needAudio = act.activeTab == 1 && Bus.streamSourceMode == StreamSourceMode.SystemAudio
    val missingLabels = remember(needAudio, Bus.hasAudioPerm, Bus.hasNotifPerm, Bus.hasNearbyPerm) {
        buildList {
            if (needAudio && !Bus.hasAudioPerm) add("Audio capture")
            if (!Bus.hasNotifPerm) add("Notifications")
            if (!Bus.hasNearbyPerm) add("Wi-Fi / Location")
        }
    }
    AnimatedVisibility(visible = missingLabels.isNotEmpty()) {
        Card(
            modifier = Modifier.fillMaxWidth().testTag("permission_recovery_banner"),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = "Permissions missing",
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        "Permissions needed: ${missingLabels.joinToString(", ")}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
                Text(
                    if (needAudio) "Grant the missing permissions so DACIt can capture audio, show status controls, and stream."
                    else "Grant the missing permissions so DACIt can show receiver controls and start Hotspot.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { act.requestPermissionsNow() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("grant_permissions_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.onErrorContainer,
                            contentColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) { Text("Grant") }
                    OutlinedButton(
                        onClick = { act.openAppInfo() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("permission_settings_button")
                    ) { Text("App settings", color = MaterialTheme.colorScheme.onErrorContainer) }
                }
            }
        }
    }
}
