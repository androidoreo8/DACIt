package dev.dapdac

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DspSettingsCard(act: MainActivity) {
    var showPasteDialog by remember { mutableStateOf(false) }

    val dspVer = Bus.rxDspVersion
    val activeSampleRate = 48000
    val curveColor = MaterialTheme.colorScheme.primary
    val zeroLineColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh

    val curvePoints = remember(
        dspVer, Bus.rxDspEnabled, Bus.rxDspBypassTemp, Bus.rxEqMode, Bus.rxPreampDb,
        Bus.rxAutoHeadroom, Bus.rxGeqBandsDb.toList(), Bus.rxPeqFilters.toList()
    ) {
        val freqs = FloatArray(72) { idx ->
            (20.0 * 1000.0.pow(idx / 71.0)).toFloat()
        }
        val bqs = ReceiverDspEngine.currentEffectiveBiquads(activeSampleRate)
        val effPre = ReceiverDspEngine.effectivePreampDb(activeSampleRate)
        SquigLinkParser.evaluateCompositeCurveDb(freqs, activeSampleRate, effPre, bqs)
    }

    DacCard(modifier = Modifier.testTag("settings_dsp_card")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_tune),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text("Receiver EQ, PEQ & Crossfeed", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        when {
                            Bus.rxDspBypassTemp -> "A/B Bypass active · filters preserved"
                            !Bus.rxDspEnabled -> if (Bus.rxCrossfeedPct < 0.5f && Bus.rxDirectHal) "Bypassed (bit-perfect HAL active)" else "EQ off · flat response"
                            else -> {
                                val modeName = if (Bus.rxEqMode == EqMode.GEQ_32) "32-Band GEQ" else "PEQ: ${Bus.rxPeqProfileName}"
                                val effPre = ReceiverDspEngine.effectivePreampDb(activeSampleRate)
                                "$modeName · Preamp ${"%.1f".format(effPre)} dB"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxDspEnabled,
                    onCheckedChange = {
                        Bus.rxDspEnabled = it
                        Bus.rxDspBypassTemp = false
                        Bus.rxDspVersion++
                    },
                    modifier = Modifier.testTag("rx_dsp_enable_switch")
                )
            }

            // A/B Instant Bypass + L/R Channel Check
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.rxDspBypassTemp,
                    onClick = {
                        Bus.rxDspBypassTemp = !Bus.rxDspBypassTemp
                        Bus.rxDspVersion++
                    },
                    modifier = Modifier.testTag("dsp_ab_bypass_chip"),
                    label = { Text(if (Bus.rxDspBypassTemp) "A/B: Bypassed" else "A/B: EQ Active", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.rxTestToneChannel == 1,
                    onClick = {
                        val next = if (Bus.rxTestToneChannel == 1) 0 else 1
                        ReceiverService.triggerTestTone(act, next)
                    },
                    modifier = Modifier.testTag("dsp_test_left_chip"),
                    label = { Text("Test L", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.rxTestToneChannel == 2,
                    onClick = {
                        val next = if (Bus.rxTestToneChannel == 2) 0 else 2
                        ReceiverService.triggerTestTone(act, next)
                    },
                    modifier = Modifier.testTag("dsp_test_right_chip"),
                    label = { Text("Test R", maxLines = 1, softWrap = false) }
                )
                if (Bus.rxTestToneChannel != 0) {
                    TextButton(
                        onClick = { ReceiverService.triggerTestTone(act, 0) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("dsp_test_stop_button")
                    ) { Text("Stop tone") }
                }
            }

            // Live Frequency Response Curve Canvas (20 Hz - 20 kHz log grid, +/- 15 dB)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(112.dp)
                        .background(trackColor, RoundedCornerShape(12.dp))
                        .padding(horizontal = 8.dp, vertical = 8.dp)
                        .testTag("dsp_frequency_graph")
                ) {
                    val w = size.width
                    val h = size.height
                    val midY = h / 2f
                    val dbSpan = 30f // -15 dB .. +15 dB

                    // Horizontal dB lines (+10, 0, -10)
                    for (db in listOf(10f, 0f, -10f)) {
                        val y = midY - (db / (dbSpan / 2f)) * (h / 2f)
                        drawLine(
                            color = if (db == 0f) zeroLineColor else gridColor,
                            start = Offset(0f, y),
                            end = Offset(w, y),
                            strokeWidth = if (db == 0f) 2f else 1f
                        )
                    }

                    // Log frequency decade markers: 50, 100, 500, 1k, 5k, 10k Hz
                    val logMin = ln(20.0)
                    val logRange = ln(20000.0) - logMin
                    for (hz in listOf(50.0, 100.0, 500.0, 1000.0, 5000.0, 10000.0)) {
                        val x = (((ln(hz) - logMin) / logRange) * w).toFloat()
                        drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                    }

                    if (curvePoints.isNotEmpty()) {
                        val path = Path()
                        for (i in curvePoints.indices) {
                            val x = (i.toFloat() / (curvePoints.size - 1).coerceAtLeast(1)) * w
                            val db = curvePoints[i].coerceIn(-15f, 15f)
                            val y = midY - (db / 15f) * (h * 0.46f)
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path = path,
                            color = if (Bus.rxDspEnabled && !Bus.rxDspBypassTemp) curveColor else curveColor.copy(alpha = 0.4f),
                            style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("20 Hz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("100 Hz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("1 kHz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("10 kHz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("20 kHz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // Switchable EQ Mode Chips + Per-DAC Save
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.rxEqMode == EqMode.GEQ_32,
                    onClick = {
                        Bus.rxEqMode = EqMode.GEQ_32
                        Bus.rxDspVersion++
                    },
                    modifier = Modifier.testTag("eq_mode_geq32_chip"),
                    label = { Text("32-Band GEQ", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.rxEqMode == EqMode.PEQ,
                    onClick = {
                        Bus.rxEqMode = EqMode.PEQ
                        Bus.rxDspVersion++
                    },
                    modifier = Modifier.testTag("eq_mode_peq_chip"),
                    label = { Text("Parametric EQ (Squig.link)", maxLines = 1, softWrap = false) }
                )
            }

            if (Bus.rxEqMode == EqMode.GEQ_32) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "16 Hz – 20 kHz third-octave bands (±12 dB)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(
                        onClick = {
                            for (i in 0 until 32) Bus.rxGeqBandsDb[i] = 0f
                            Bus.rxDspVersion++
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("geq32_reset_button")
                    ) { Text("Reset flat") }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (i in 0 until 32) {
                        val bandHz = ReceiverDspConstants.GEQ_32_BANDS_HZ[i]
                        val gain = Bus.rxGeqBandsDb.getOrElse(i) { 0f }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.width(64.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    ReceiverDspConstants.formatBandLabel(bandHz),
                                    style = MonoMetricStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "${if (gain >= 0f) "+" else ""}${"%.1f".format(gain)}",
                                    style = MonoMetricStyle,
                                    color = if (kotlin.math.abs(gain) > 0.1f) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    FilledTonalIconButton(
                                        onClick = {
                                            Bus.rxGeqBandsDb[i] = (gain - 1f).coerceIn(-12f, 12f)
                                            Bus.rxDspVersion++
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) { Text("−") }
                                    FilledTonalIconButton(
                                        onClick = {
                                            Bus.rxGeqBandsDb[i] = (gain + 1f).coerceIn(-12f, 12f)
                                            Bus.rxDspVersion++
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) { Text("+") }
                                }
                            }
                        }
                    }
                }
            } else {
                // PEQ + Squig.link import/export
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { act.pickSquigTxtFile() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("import_squig_file_button")
                    ) { Text("Import .txt", maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = { showPasteDialog = true },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("paste_squig_button")
                    ) { Text("Paste PEQ", maxLines = 1, softWrap = false) }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            if (Bus.rxPeqFilters.size < 32) {
                                Bus.rxPeqFilters.add(PeqFilterSpec(true, "PK", 1000f, 0f, 1.41f))
                                Bus.rxDspVersion++
                            }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("add_peq_band_button")
                    ) { Text("+ Add Band", maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = {
                            val txt = SquigLinkParser.exportText(Bus.rxPreampDb, Bus.rxPeqFilters)
                            val cm = act.getSystemService(ClipboardManager::class.java)
                            cm.setPrimaryClip(ClipData.newPlainText("DACIt PEQ", txt))
                            Toast.makeText(act, "Exported Squig.link PEQ to clipboard", Toast.LENGTH_SHORT).show()
                        },
                        enabled = Bus.rxPeqFilters.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("export_squig_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_copy), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy .txt", maxLines = 1, softWrap = false)
                    }
                }

                if (Bus.rxPeqFilters.isEmpty()) {
                    Text(
                        "No parametric filters loaded yet. Import an AutoEq / Squig.link .txt file or tap + Add Band.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Bus.rxPeqFilters.forEachIndexed { idx, filter ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Checkbox(
                                                checked = filter.enabled,
                                                onCheckedChange = { checked ->
                                                    Bus.rxPeqFilters[idx] = filter.copy(enabled = checked)
                                                    Bus.rxDspVersion++
                                                }
                                            )
                                            Text(
                                                "#${idx + 1} ${filter.type} · ${filter.fcHz.roundToInt()} Hz",
                                                style = MonoMetricStyle
                                            )
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            FilterChip(
                                                selected = false,
                                                onClick = {
                                                    val nextType = when (filter.type) {
                                                        "PK" -> "LSC"
                                                        "LSC" -> "HSC"
                                                        else -> "PK"
                                                    }
                                                    Bus.rxPeqFilters[idx] = filter.copy(type = nextType)
                                                    Bus.rxDspVersion++
                                                },
                                                label = { Text(filter.type, maxLines = 1, softWrap = false) }
                                            )
                                            IconButton(
                                                onClick = {
                                                    Bus.rxPeqFilters.removeAt(idx)
                                                    Bus.rxDspVersion++
                                                },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) {
                                                Icon(
                                                    painterResource(R.drawable.ic_delete),
                                                    contentDescription = "Delete filter ${idx + 1}"
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        "Fc ${filter.fcHz.roundToInt()} Hz · Gain ${"%.1f".format(filter.gainDb)} dB · Q ${"%.2f".format(filter.q)}",
                                        style = MonoMetricStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Slider(
                                        value = filter.gainDb,
                                        onValueChange = { g ->
                                            Bus.rxPeqFilters[idx] = filter.copy(gainDb = g.coerceIn(-15f, 15f))
                                            Bus.rxDspVersion++
                                        },
                                        valueRange = -15f..15f
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Slider(
                                            value = (ln(filter.fcHz.toDouble().coerceIn(20.0, 20000.0)) / ln(20000.0)).toFloat(),
                                            onValueChange = { norm ->
                                                val hz = 20.0 * 1000.0.pow(norm.toDouble().coerceIn(0.0, 1.0))
                                                Bus.rxPeqFilters[idx] = filter.copy(fcHz = hz.toFloat().coerceIn(20f, 20000f))
                                                Bus.rxDspVersion++
                                            },
                                            valueRange = 0.23f..1f,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Slider(
                                            value = filter.q,
                                            onValueChange = { q ->
                                                Bus.rxPeqFilters[idx] = filter.copy(q = q.coerceIn(0.2f, 10f))
                                                Bus.rxDspVersion++
                                            },
                                            valueRange = 0.2f..10f,
                                            modifier = Modifier.weight(0.75f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Preamp gain: ${"%.1f".format(Bus.rxPreampDb)} dB",
                    style = MonoMetricStyle
                )
                Slider(
                    value = Bus.rxPreampDb,
                    onValueChange = {
                        Bus.rxPreampDb = it.coerceIn(-18f, 6f)
                        Bus.rxDspVersion++
                    },
                    valueRange = -18f..6f,
                    modifier = Modifier.testTag("dsp_preamp_slider")
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Auto-headroom anti-clip", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Automatically lowers digital preamp by the peak EQ boost to prevent intersample clipping.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxAutoHeadroom,
                    onCheckedChange = {
                        Bus.rxAutoHeadroom = it
                        Bus.rxDspVersion++
                    },
                    modifier = Modifier.testTag("dsp_auto_headroom_switch")
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Headphone crossfeed: ${Bus.rxCrossfeedPct.roundToInt()}%",
                    style = MonoMetricStyle
                )
                Slider(
                    value = Bus.rxCrossfeedPct,
                    onValueChange = {
                        Bus.rxCrossfeedPct = it.coerceIn(0f, 100f)
                        Bus.rxDspVersion++
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.testTag("dsp_crossfeed_slider")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Auto-recall EQ per USB DAC", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Switches to the saved EQ profile automatically when that DAC or output plugs in.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxAutoDacProfile,
                    onCheckedChange = { Bus.rxAutoDacProfile = it },
                    modifier = Modifier.testTag("dsp_auto_dac_profile_switch")
                )
            }

            OutlinedButton(
                onClick = {
                    DacProfileManager.saveForActiveDevice(act)
                    val label = Bus.rxActiveOutputLabel.ifBlank { "current output" }
                    Toast.makeText(act, "Saved DSP profile for $label", Toast.LENGTH_SHORT).show()
                },
                enabled = Bus.rxActiveOutputKey.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("save_dac_profile_button")
            ) {
                Text(
                    "Save profile for ${Bus.rxActiveOutputLabel.ifBlank { "active output" }}",
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }

    if (showPasteDialog) {
        PasteSquigPeqDialog(
            onDismiss = { showPasteDialog = false },
            onApply = { name, raw ->
                val ok = DacItEngine.importSquigLinkPeq(raw, name.ifBlank { "Custom PEQ" })
                if (ok) {
                    Prefs.scheduleSave(act)
                    Toast.makeText(act, "Applied ${Bus.rxPeqFilters.size} PEQ filters", Toast.LENGTH_SHORT).show()
                    showPasteDialog = false
                } else {
                    Toast.makeText(act, "Could not parse any Filter lines", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

@Composable
private fun PasteSquigPeqDialog(
    onDismiss: () -> Unit,
    onApply: (name: String, rawText: String) -> Unit
) {
    var name by remember { mutableStateOf("Squig.link PEQ") }
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste Squig.link / AutoEq .txt") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Profile name") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 5,
                    maxLines = 8,
                    label = { Text("Preamp / Filter lines") },
                    placeholder = { Text("Preamp: -4.2 dB\nFilter 1: ON PK Fc 105 Hz Gain 3.8 dB Q 0.70") },
                    modifier = Modifier.fillMaxWidth().testTag("paste_squig_textfield")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onApply(name.trim(), text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.testTag("confirm_paste_squig_button")
            ) { Text("Apply") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
