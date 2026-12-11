package dev.dapdac

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

fun dacDarkColorScheme() = darkColorScheme(
    primary = Color(0xFF8AA4FF),
    background = Color(0xFF0E1116),
    surface = Color(0xFF0E1116),
    surfaceVariant = Color(0xFF1A1F29)
)

fun humanize(status: String): String {
    return when {
        status.startsWith("Connection lost") -> "Connection lost. Retrying automatically…"
        status.startsWith("Giving up") -> "Gave up reconnecting. Tap Start streaming again."
        status.contains("Connection refused") -> "The DAP isn't listening. Start the receiver first."
        status.contains("Screen capture failed") -> "Screen capture permission was denied or expired. Tap Start streaming again."
        status.contains("no controller") -> "No media player is active. Play something first."
        else -> status
    }
}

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
fun StatusCard(title: String, status: String) {
    val cleanStatus = humanize(status)
    val (badgeLabel, tone) = classifyStatus(cleanStatus)
    val (badgeContainer, badgeContent) = when (tone) {
        StatusTone.ACTIVE -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        StatusTone.WAITING -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        StatusTone.PAUSED -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        StatusTone.WARNING -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        StatusTone.IDLE -> MaterialTheme.colorScheme.surface to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(999.dp), color = badgeContainer) {
                    Text(
                        badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeContent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
            }
            Text(cleanStatus, style = MaterialTheme.typography.titleLarge)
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
    val trackColor = MaterialTheme.colorScheme.surface
    val lowColor = MaterialTheme.colorScheme.primary
    val midColor = MaterialTheme.colorScheme.tertiary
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
    val trackColor = MaterialTheme.colorScheme.surface
    val bars = remember(waveform) { waveform.copyOf() }

    Canvas(modifier = modifier.fillMaxWidth().height(34.dp).testTag("audio_waveform_canvas")) {
        val count = bars.size.coerceAtLeast(1)
        val slotW = size.width / count
        val barW = (slotW * 0.62f).coerceAtLeast(2f)
        val centerY = size.height / 2f
        val radius = CornerRadius(barW / 2f, barW / 2f)
        drawRoundRect(
            color = trackColor,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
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
fun AudioInfoCard(
    title: String = "Audio info",
    info: String,
    level: Float = 0f,
    waveform: FloatArray? = null,
    kbps: Int = 0,
    packetLossPct: Float? = null
) = Card(Modifier.fillMaxWidth()) {
    val hasTelemetry = kbps > 0 || (packetLossPct != null && packetLossPct > 0f)
    val hasWave = waveform != null && waveform.any { it > 0.005f }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (hasTelemetry) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (kbps > 0) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                "$kbps kbps",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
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
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
        Text(
            info.ifBlank { "Not playing" },
            style = MaterialTheme.typography.bodyMedium,
            color = if (info.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
        )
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
    val mod = Modifier.fillMaxWidth().height(56.dp).let { if (testTag.isNotBlank()) it.testTag(testTag) else it }
    if (on) Button(onClick, mod) { Text("● $onLabel") }
    else OutlinedButton(onClick, mod, enabled = enabled) { Text(offLabel) }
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
    val isSenderTab = act.activeTab == 1
    val missingLabels = remember(isSenderTab, Bus.hasAudioPerm, Bus.hasNotifPerm, Bus.hasNearbyPerm) {
        buildList {
            if (isSenderTab && !Bus.hasAudioPerm) add("Audio capture")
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
                    if (isSenderTab) "Grant the missing permissions so DACIt can capture audio, show status controls, and stream."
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
