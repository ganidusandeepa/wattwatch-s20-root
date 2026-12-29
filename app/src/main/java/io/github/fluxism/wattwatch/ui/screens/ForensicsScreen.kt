package io.github.fluxism.wattwatch.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.NightlightRound
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.fluxism.wattwatch.data.parser.KernelBatteryReportParser
import io.github.fluxism.wattwatch.data.parser.OffenderScorer
import io.github.fluxism.wattwatch.ui.ForensicsSubTab
import io.github.fluxism.wattwatch.ui.WattWatchUiState
import io.github.fluxism.wattwatch.ui.WattWatchViewModel
import io.github.fluxism.wattwatch.ui.components.AppIconBadge
import io.github.fluxism.wattwatch.ui.components.DeepSleepSegmentedBar
import io.github.fluxism.wattwatch.ui.components.HelpHeading
import io.github.fluxism.wattwatch.ui.components.HelpTopic
import io.github.fluxism.wattwatch.ui.components.HorizontalBarRow
import io.github.fluxism.wattwatch.ui.components.MetricWell
import io.github.fluxism.wattwatch.ui.components.SectionHeader
import io.github.fluxism.wattwatch.ui.components.StatusPill
import io.github.fluxism.wattwatch.ui.components.TelemetryCard
import io.github.fluxism.wattwatch.ui.theme.WattColors
import io.github.fluxism.wattwatch.ui.theme.WattType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ForensicsScreen(
    state: WattWatchUiState,
    viewModel: WattWatchViewModel,
    onExportReport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val forensics = state.forensics
    val bs = forensics?.batteryStats

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (bs == null) {
            item(key = "no_data") {
                TelemetryCard(
                    containerColor = WattColors.CobaltSoft,
                    borderColor = WattColors.CobaltBorder,
                ) {
                    Text(
                        text = if (state.isStoppedAll) "Monitoring Stopped to Save Battery" else "Direct Root Access Required",
                        style = MaterialTheme.typography.titleSmall.copy(color = WattColors.CobaltDark),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (state.isStoppedAll) {
                            "All polling and the root shell are stopped for 0% background drain. Tap Resume to capture a fresh forensics report."
                        } else {
                            "Grant root access (Magisk / KernelSU / APatch) to inspect Battery Historian, kernel stats, root modules, and per-app drain."
                        },
                        style = MaterialTheme.typography.bodySmall.copy(color = WattColors.InkPrimary),
                    )
                    Spacer(Modifier.height(10.dp))
                    androidx.compose.material3.Button(
                        onClick = { viewModel.resumeMonitoring() },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = WattColors.Cobalt),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(if (state.isStoppedAll) "Resume & Inspect" else "Connect Root")
                    }
                }
            }
            return@LazyColumn
        }

        // 1. Battery Historian Summary + Deep Sleep Segmented Bar
        item(key = "historian_summary") {
            TelemetryCard {
                SectionHeader(
                    help = HelpTopic.CHARGE,
                    title = "Since Last Charge",
                    subtitle = "On battery ${OffenderScorer.formatCompactDuration(bs.batteryRealtimeMs)} · Screen off ${OffenderScorer.formatCompactDuration(bs.screenOffRealtimeMs)}",
                    trailing = {
                        OutlinedButton(
                            onClick = onExportReport,
                            border = BorderStroke(1.dp, WattColors.BorderHairline),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(15.dp), tint = WattColors.Cobalt)
                            Spacer(Modifier.width(5.dp))
                            Text("Export", style = MaterialTheme.typography.labelMedium.copy(color = WattColors.Cobalt))
                        }
                    }
                )
                Spacer(Modifier.height(14.dp))
                DeepSleepSegmentedBar(
                    deepSleepMs = bs.deepSleepMs,
                    screenOffAwakeMs = bs.screenOffAwakeMs,
                    screenOnMs = bs.screenOnMs,
                )
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MetricWell(
                        help = HelpTopic.CHARGE,
                        label = "Total Drain",
                        value = "${bs.totalDischargeMah} mAh",
                        subtext = "On: ${bs.screenOnDrainMah} mAh",
                        modifier = Modifier.weight(1f),
                    )
                    MetricWell(
                        help = HelpTopic.CHARGE,
                        label = "Screen-Off Drain",
                        value = "${bs.screenOffDischargeMah} mAh",
                        valueColor = if (bs.screenOffDischargeMah > bs.screenOnDrainMah) WattColors.Crimson else WattColors.InkPrimary,
                        subtext = "Doze: ${bs.deepDozeDischargeMah} mAh",
                        modifier = Modifier.weight(1f),
                    )
                    MetricWell(
                        help = HelpTopic.LOCKS,
                        label = "Partial WL",
                        value = OffenderScorer.formatCompactDuration(bs.totalPartialWakeLockMs),
                        valueColor = if (bs.screenOffRealtimeMs >= 600_000L && bs.deepSleepPctOfScreenOff < 45.0)
                            WattColors.Crimson else WattColors.Emerald,
                        subtext = bs.batteryHealthPct?.let { "Cap ${bs.maxLearnedCapacityMah} mAh" } ?: "Cumulative",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 2. Sleep Session Watchdog & Baseline Delta Tracker
        item(key = "sleep_delta") {
            TelemetryCard {
                SectionHeader(
                    help = HelpTopic.BASELINE,
                    title = "Sleep Session & Baseline Deltas",
                    subtitle = "Measure battery drain and sleep quality since a saved checkpoint",
                    trailing = {
                        StatusPill(
                            text = if (state.isWatchdogRunning) "Watchdog ON" else "Manual",
                            fgColor = if (state.isWatchdogRunning) WattColors.Emerald else WattColors.InkMuted,
                            bgColor = if (state.isWatchdogRunning) WattColors.EmeraldSoft else WattColors.SurfaceMuted,
                            icon = Icons.Rounded.NightlightRound,
                        )
                    }
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(WattColors.CanvasBg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        HelpHeading(HelpTopic.TRACKER, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Automatically record checkpoints whenever the screen turns off and back on.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = state.isWatchdogRunning,
                        onCheckedChange = viewModel::toggleWatchdog,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = WattColors.SurfaceCard,
                            checkedTrackColor = WattColors.Cobalt,
                            uncheckedThumbColor = WattColors.SurfaceCard,
                            uncheckedTrackColor = WattColors.SurfaceHover,
                            uncheckedBorderColor = WattColors.BorderStrong,
                        ),
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                            viewModel.captureBaseline("Checkpoint $timeStr")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = WattColors.Cobalt),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Rounded.AddCircleOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Mark Baseline Now")
                    }
                }

                if (state.savedSnapshots.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.savedSnapshots.take(8).forEach { snap ->
                            val selected = snap.id == state.selectedBaselineId
                            FilterChip(
                                selected = selected,
                                onClick = { viewModel.selectBaseline(snap.id) },
                                label = { Text("${snap.label} (${snap.batteryLevelPct}%)", style = MaterialTheme.typography.labelSmall) },
                                trailingIcon = if (selected) {
                                    {
                                        IconButton(
                                            onClick = { viewModel.deleteBaseline(snap.id) },
                                            modifier = Modifier.size(18.dp),
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", modifier = Modifier.size(14.dp))
                                        }
                                    }
                                } else null,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = WattColors.CobaltSoft,
                                    selectedLabelColor = WattColors.CobaltDark,
                                ),
                            )
                        }
                    }
                }

                state.activeDelta?.let { delta ->
                    Spacer(Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(WattColors.CobaltSoft)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Delta since ${delta.fromLabel}",
                                style = MaterialTheme.typography.titleSmall.copy(color = WattColors.CobaltDark),
                            )
                            Text(
                                text = OffenderScorer.formatCompactDuration(delta.wallElapsedMs),
                                style = WattType.CompactMono.copy(color = WattColors.CobaltDark),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MetricWell(
                                help = HelpTopic.BASELINE,
                                label = "Drain Δ",
                                value = "${delta.deltaDischargeMah} mAh",
                                subtext = "-${delta.batteryPctDrop}%",
                                modifier = Modifier.weight(1f),
                            )
                            MetricWell(
                                help = HelpTopic.BASELINE,
                                label = "Deep Sleep",
                                value = "${"%.0f".format(delta.deltaDeepSleepPct)}%",
                                valueColor = if (delta.deltaDeepSleepPct < 55.0) WattColors.Crimson else WattColors.Emerald,
                                modifier = Modifier.weight(1f),
                            )
                            MetricWell(
                                help = HelpTopic.BASELINE,
                                label = "WL Δ",
                                value = OffenderScorer.formatCompactDuration(delta.deltaPartialWakeLockMs),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (delta.topCulprits.isNotEmpty()) {
                            Text(
                                text = "Apps active since the checkpoint",
                                style = MaterialTheme.typography.labelSmall.copy(color = WattColors.CobaltDark),
                            )
                            delta.topCulprits.take(4).forEach { c ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.openAppInspector(c.packageName) },
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = viewModel.resolveName(c.packageName),
                                        style = MaterialTheme.typography.bodySmall.copy(color = WattColors.InkPrimary, fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "+${OffenderScorer.formatCompactDuration(c.deltaWakeLockMs)} · +${"%.1f".format(c.deltaEnergyMah)} mAh",
                                        style = WattType.MicroMono.copy(color = WattColors.CobaltDark),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Hardware Subsystem Energy Breakdown
        val meaningfulSubs = bs.subsystems.filter { it.mah >= 0.5 }.ifEmpty { bs.subsystems.take(5) }
        if (meaningfulSubs.isNotEmpty()) {
            item(key = "subsystems") {
                val topSubs = meaningfulSubs.take(8)
                val maxMah = (topSubs.maxOfOrNull { it.mah } ?: 1.0).coerceAtLeast(0.1)
                val totalSubMah = topSubs.sumOf { it.mah }.coerceAtLeast(0.1)
                TelemetryCard {
                    SectionHeader(
                        help = HelpTopic.SUBSYSTEMS,
                        title = "Subsystem Energy Breakdown",
                        subtitle = "Estimated battery draw by hardware component",
                    )
                    Spacer(Modifier.height(12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        topSubs.forEach { sub ->
                            val pct = (sub.mah / totalSubMah) * 100.0
                            val color = when (sub.key) {
                                "wifi" -> WattColors.Cobalt
                                "cell" -> WattColors.Violet
                                "cpu" -> WattColors.Crimson
                                "scrn" -> WattColors.Amber
                                else -> WattColors.Emerald
                            }
                            val mahText = if (sub.mah >= 10.0) "${"%.0f".format(sub.mah)} mAh"
                            else "${"%.1f".format(sub.mah)} mAh"
                            HorizontalBarRow(
                                label = sub.label,
                                valueText = "$mahText (${"%.0f".format(pct)}%)",
                                fraction = (sub.mah / maxMah).toFloat(),
                                barColor = color,
                            )
                        }
                    }
                }
            }
        }

        // 4. 4-Category Deep Forensics Selector (App Wakelocks / Kernel / Alarms / Jobs)
        item(key = "forensics_tabs") {
            TelemetryCard {
                SectionHeader(
                    help = HelpTopic.ATTRIBUTION,
                    title = "Detailed Attribution",
                    subtitle = "Tap any app entry to inspect & quarantine",
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ForensicsSubTab.entries.forEach { tab ->
                        val selected = tab == state.forensicsSubTab
                        FilterChip(
                            selected = selected,
                            onClick = { viewModel.setForensicsSubTab(tab) },
                            label = { Text(tab.label, style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = WattColors.CobaltSoft,
                                selectedLabelColor = WattColors.CobaltDark,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = WattColors.BorderHairline,
                                selectedBorderColor = WattColors.CobaltBorder,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))

                when (state.forensicsSubTab) {
                    ForensicsSubTab.FULL_REPORT -> {
                        val kr = forensics.kernelReport
                        val bh = kr.batteryHealth

                        // Accuracy & sources banner
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(WattColors.CanvasBg)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (kr.isRootAvailable) "Kernel Root Inspection Active" else "Root Access Required for Kernel Counters",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (kr.isRootAvailable) WattColors.Emerald else WattColors.Amber,
                                ),
                            )
                            Text(
                                text = "CPU time, freq residency, I/O bytes, wakeup counts, and fuel-gauge telemetry are exact kernel counters. Per-app mAh uses batterystats modeling (SM8250 lacks per-app hardware power rails).",
                                style = MaterialTheme.typography.labelSmall.copy(color = WattColors.InkSecondary),
                            )
                            if (kr.sourcesRead.isNotEmpty()) {
                                Text(
                                    text = "Sources: ${kr.sourcesRead.joinToString(" · ")}",
                                    style = WattType.MicroMono.copy(color = WattColors.InkMuted),
                                )
                            }
                        }

                        // Hardware battery health & charger history (Samsung S20 / MinsOS)
                        if (bh.asocPct != null || bh.cycleCount != null || bh.fullCapNomMah != null || bh.chargerPowerBuckets.isNotEmpty() || bh.hvChargerStatus != null) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = "Hardware Battery Health & Charger History",
                                style = MaterialTheme.typography.titleSmall.copy(color = WattColors.InkPrimary),
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MetricWell(
                                    help = HelpTopic.CHARGE,
                                    label = "ASOC Health",
                                    value = bh.asocPct?.let { "$it%" } ?: "—",
                                    subtext = bh.capacityMaxPct?.let { "Max cap $it%" } ?: "Fuel gauge",
                                    modifier = Modifier.weight(1f),
                                )
                                MetricWell(
                                    help = HelpTopic.CHARGE,
                                    label = "Cycles",
                                    value = bh.cycleCount?.toString() ?: "—",
                                    subtext = bh.hvChargerStatus?.let {
                                        io.github.fluxism.wattwatch.data.parser.SysfsPowerSupplyParser.hvChargerLabel(it) ?: "HV: $it"
                                    } ?: "sec-battery",
                                    modifier = Modifier.weight(1f),
                                )
                                MetricWell(
                                    help = HelpTopic.CHARGE,
                                    label = "Nom Cap",
                                    value = bh.fullCapNomMah?.let { "$it" } ?: "—",
                                    subtext = "mAh full",
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (bh.chargerPowerBuckets.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Charger Power Buckets (cisd_power_data): " +
                                        bh.chargerPowerBuckets.take(8).joinToString(" · ") {
                                            "${"%.1f".format(it.powerMw / 1000.0)}W (${it.count}x)"
                                        },
                                    style = WattType.MicroMono.copy(color = WattColors.InkSecondary),
                                )
                            }
                        }

                        // Root Modules & Daemons
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Root Modules & Daemons",
                            style = MaterialTheme.typography.titleSmall.copy(color = WattColors.InkPrimary),
                        )
                        Spacer(Modifier.height(6.dp))
                        if (kr.rootModules.isEmpty()) {
                            Text(
                                text = if (kr.isRootAvailable) {
                                    "No Magisk / KernelSU / APatch modules or active root daemons found."
                                } else {
                                    "Grant direct root access (UID 0) in Magisk / KernelSU / APatch to inspect /data/adb/modules and root daemon /proc stats."
                                },
                                style = MaterialTheme.typography.bodySmall.copy(color = WattColors.InkSecondary),
                            )
                        } else {
                            val maxModCpu = (kr.rootModules.maxOfOrNull { it.totalCpuMs } ?: 1L).coerceAtLeast(1L)
                            kr.rootModules.forEachIndexed { idx, mod ->
                                if (idx > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                val statusText = when {
                                    mod.pendingRemove -> "Pending remove"
                                    !mod.enabled -> "Disabled"
                                    mod.matchedProcesses.isNotEmpty() -> "${mod.matchedProcesses.size} active proc"
                                    else -> "Enabled · in-process/idle"
                                }
                                val rightText = if (mod.totalCpuMs > 0L) {
                                    OffenderScorer.formatCompactDuration(mod.totalCpuMs)
                                } else if (!mod.enabled) {
                                    "OFF"
                                } else {
                                    "0s"
                                }
                                val secondary = buildList {
                                    if (mod.version.isNotEmpty()) add(mod.version)
                                    add(statusText)
                                    if (mod.totalRssMb > 0.1) add("${"%.1f".format(mod.totalRssMb)} MB")
                                    if (mod.totalIoBytes > 0L) add("I/O ${KernelBatteryReportParser.formatBytes(mod.totalIoBytes)}")
                                }.joinToString(" · ")
                                HorizontalBarRow(
                                    label = mod.name,
                                    valueText = rightText,
                                    fraction = if (mod.totalCpuMs > 0L) mod.totalCpuMs.toFloat() / maxModCpu.toFloat() else 0f,
                                    barColor = if (mod.isCoreDaemon) WattColors.Violet else WattColors.Emerald,
                                    secondaryText = secondary,
                                )
                            }
                            Text(
                                text = "Note: In-process hooks (Zygisk/LSPosed) share their host app's UID and appear under the app below.",
                                style = MaterialTheme.typography.labelSmall.copy(color = WattColors.InkMuted),
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }

                        // Full Per-App Battery Usage (Merged)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Per-App Usage (Batterystats + Kernel)",
                            style = MaterialTheme.typography.titleSmall.copy(color = WattColors.InkPrimary),
                        )
                        Spacer(Modifier.height(6.dp))
                        val rankedApps = androidx.compose.runtime.remember(forensics.apps, kr.uidUsageByUid) {
                            forensics.apps
                                .sortedWith(
                                    compareByDescending<io.github.fluxism.wattwatch.data.model.AppForensicsEntry> { it.energyMah }
                                        .thenByDescending { kr.uidUsageByUid[it.uid]?.totalCpuMs ?: 0L }
                                )
                                .take(20)
                        }
                        if (rankedApps.isEmpty()) {
                            Text("No per-app battery usage data yet.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            val maxMah = (rankedApps.maxOfOrNull { it.energyMah } ?: 1.0).coerceAtLeast(0.1)
                            rankedApps.forEachIndexed { idx, app ->
                                if (idx > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                val ku = kr.uidUsageByUid[app.uid]
                                val valueText = if (app.energyMah >= 1.0) "${"%.1f".format(app.energyMah)} mAh"
                                else if (ku != null && ku.totalCpuMs > 0L) OffenderScorer.formatCompactDuration(ku.totalCpuMs)
                                else "${"%.1f".format(app.energyMah)} mAh"
                                val secondary = buildList {
                                    if (ku != null && ku.totalCpuMs > 0L) add("kCPU ${OffenderScorer.formatCompactDuration(ku.totalCpuMs)}")
                                    if (ku != null && ku.freqHighMs > 0L) add("${"%.0f".format(ku.highFreqPct)}% hi-freq")
                                    if (ku != null && ku.totalIoBytes > 0L) add("I/O ${KernelBatteryReportParser.formatBytes(ku.totalIoBytes)}")
                                    if (app.cumulativeWakeLockMs > 0L) add("WL ${OffenderScorer.formatCompactDuration(app.cumulativeWakeLockMs)}")
                                    if (app.alarmWakeups > 0) add("${app.alarmWakeups} wakes")
                                }.joinToString(" · ").ifEmpty { app.packageName }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.openAppInspector(app.packageName) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppIconBadge(
                                        bitmap = viewModel.resolveIcon(app.packageName),
                                        appName = app.appName,
                                        size = 34.dp,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    HorizontalBarRow(
                                        label = app.appName,
                                        valueText = valueText,
                                        fraction = (app.energyMah / maxMah).toFloat().coerceIn(0f, 1f),
                                        barColor = if (app.energyMah >= 150.0) WattColors.Crimson else WattColors.Cobalt,
                                        secondaryText = secondary,
                                    )
                                }
                            }
                        }

                        // Loaded Kernel Modules (/proc/modules)
                        if (kr.kernelModules.isNotEmpty()) {
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = "Loaded Kernel Modules (${kr.kernelModules.size})",
                                style = MaterialTheme.typography.titleSmall.copy(color = WattColors.InkPrimary),
                            )
                            Spacer(Modifier.height(6.dp))
                            kr.kernelModules.take(12).forEach { kmod ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = kmod.name,
                                        style = WattType.MicroMono.copy(color = WattColors.InkPrimary),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "${KernelBatteryReportParser.formatBytes(kmod.sizeBytes)} · ${kmod.refCount} refs",
                                        style = WattType.MicroMono.copy(color = WattColors.InkMuted),
                                    )
                                }
                            }
                        }
                    }

                    ForensicsSubTab.APP_WAKELOCKS -> {
                        val list = bs.cumulativeWakeLocks.take(15)
                        if (list.isEmpty()) {
                            Text("No cumulative partial wakelocks recorded yet.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            val maxMs = (list.maxOfOrNull { it.partialMs } ?: 1L).coerceAtLeast(1L)
                            list.forEachIndexed { i, wl ->
                                val pkg = viewModel.resolvePackageForUid(wl.uid)
                                if (i > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.openAppInspector(pkg) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppIconBadge(bitmap = viewModel.resolveIcon(pkg), appName = viewModel.resolveName(pkg), size = 34.dp)
                                    Spacer(Modifier.width(10.dp))
                                    HorizontalBarRow(
                                        label = viewModel.resolveName(pkg),
                                        valueText = OffenderScorer.formatCompactDuration(wl.partialMs),
                                        fraction = (wl.partialMs.toFloat() / maxMs.toFloat()),
                                        barColor = if (wl.partialMs >= 1_800_000L) WattColors.Crimson else WattColors.Cobalt,
                                        secondaryText = "${wl.tag} · ${wl.partialCount}x acquired",
                                    )
                                }
                            }
                        }
                    }

                    ForensicsSubTab.KERNEL_WAKEUPS -> {
                        val list = if (forensics.rootKernelWakeLocks.isNotEmpty()) {
                            forensics.rootKernelWakeLocks.take(18)
                        } else {
                            bs.kernelWakeLocks.take(18)
                        }
                        if (list.isEmpty()) {
                            Text("No kernel wakeup sources reported.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            val maxMs = (list.maxOfOrNull { it.totalMs } ?: 1L).coerceAtLeast(1L)
                            list.forEachIndexed { i, kwl ->
                                if (i > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                HorizontalBarRow(
                                    label = kwl.name,
                                    valueText = OffenderScorer.formatCompactDuration(kwl.totalMs),
                                    fraction = (kwl.totalMs.toFloat() / maxMs.toFloat()),
                                    barColor = WattColors.Violet,
                                    secondaryText = "${kwl.count} wakeups${if (kwl.activeMs > 0) " · active ${OffenderScorer.formatCompactDuration(kwl.activeMs)}" else ""}",
                                )
                            }
                        }
                    }

                    ForensicsSubTab.ALARMS -> {
                        val list = forensics.alarmStats.filter { it.totalWakeups > 0 }.take(15)
                        if (list.isEmpty()) {
                            Text("No wakeup alarms recorded.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            val maxWakes = (list.maxOfOrNull { it.totalWakeups } ?: 1).coerceAtLeast(1)
                            list.forEachIndexed { i, alarm ->
                                if (i > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.openAppInspector(alarm.packageName) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppIconBadge(
                                        bitmap = viewModel.resolveIcon(alarm.packageName),
                                        appName = viewModel.resolveName(alarm.packageName),
                                        size = 34.dp,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    val topTag = alarm.topAlarmTags.firstOrNull()?.tag?.removePrefix("*walarm*:")?.removePrefix("*alarm*:")
                                    HorizontalBarRow(
                                        label = viewModel.resolveName(alarm.packageName),
                                        valueText = "${alarm.totalWakeups} wakes",
                                        fraction = alarm.totalWakeups.toFloat() / maxWakes.toFloat(),
                                        barColor = if (alarm.totalWakeups >= 80) WattColors.Amber else WattColors.Cobalt,
                                        secondaryText = buildString {
                                            append("${OffenderScorer.formatCompactDuration(alarm.totalRunningMs)} run")
                                            if (alarm.pendingCount > 0) append(" · ${alarm.pendingCount} pending")
                                            if (!topTag.isNullOrBlank()) append(" · $topTag")
                                        },
                                    )
                                }
                            }
                        }
                    }

                    ForensicsSubTab.JOBS -> {
                        val list = forensics.scheduledJobs.take(15)
                        if (list.isEmpty()) {
                            Text("No scheduled background jobs found.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            val maxJobs = (list.maxOfOrNull { it.jobCount } ?: 1).coerceAtLeast(1)
                            list.forEachIndexed { i, job ->
                                if (i > 0) HorizontalDivider(color = WattColors.BorderHairline, modifier = Modifier.padding(vertical = 8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.openAppInspector(job.packageName) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppIconBadge(
                                        bitmap = viewModel.resolveIcon(job.packageName),
                                        appName = viewModel.resolveName(job.packageName),
                                        size = 34.dp,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    HorizontalBarRow(
                                        label = viewModel.resolveName(job.packageName),
                                        valueText = "${job.jobCount} job(s)",
                                        fraction = job.jobCount.toFloat() / maxJobs.toFloat(),
                                        barColor = WattColors.Emerald,
                                        secondaryText = job.sampleServices.firstOrNull()?.substringAfterLast('.') ?: job.packageName,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
