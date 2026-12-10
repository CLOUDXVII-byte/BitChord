package com.squigeq.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.squigeq.model.Band
import com.squigeq.model.BandLimits
import com.squigeq.ui.components.LegendItem
import com.squigeq.ui.components.LogoMark
import com.squigeq.ui.components.MetricPill
import com.squigeq.ui.components.SelectorPill
import com.squigeq.ui.components.StudioCard
import com.squigeq.ui.theme.Palette
import com.squigeq.ui.theme.mono
import kotlinx.coroutines.launch

private data class ExportPayload(val fileName: String, val content: String)

@Composable
fun StudioRoute(vm: StudioViewModel = viewModel()) {
    val state = vm.state
    val solveProgress by vm.solveProgress.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var showSource by remember { mutableStateOf(false) }
    var showModel by remember { mutableStateOf(false) }
    var showTarget by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showCustomSource by remember { mutableStateOf(false) }
    var showLimit by remember { mutableStateOf(false) }
    var editingBand by remember { mutableStateOf<Band?>(null) }
    var pendingSave by remember { mutableStateOf<ExportPayload?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val payload = pendingSave
        pendingSave = null
        if (uri != null && payload != null) {
            val saved = runCatching { writeToUri(context, uri, payload.content) }.isSuccess
            scope.launch {
                snackbar.showSnackbar(if (saved) "Saved ${payload.fileName}" else "Could not save the file")
            }
        }
    }

    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            vm.clearError()
        }
    }

    LaunchedEffect(state.solving) {
        if (state.solving) editingBand = null
    }

    Scaffold(
        containerColor = Palette.Background,
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Palette.Background)
                .systemBarsPadding(),
        ) {
            TopBar(
                state = state,
                onSource = { showSource = true },
                onModel = { showModel = true },
                onTarget = { showTarget = true },
                onExport = { showExport = true },
            )
            GraphCard(
                state = state,
                vm = vm,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.45f)
                    .padding(horizontal = 12.dp),
            )
            ActionStrip(state = state, vm = vm, solveProgress = solveProgress)
            StatusLine(state, onLimit = { showLimit = true })
            BandList(
                state = state,
                vm = vm,
                onEdit = { editingBand = it },
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (showSource) {
        SourcePickerSheet(
            sources = state.sources,
            current = state.source,
            onSelect = { source ->
                showSource = false
                vm.selectSource(source)
            },
            onCustom = {
                showSource = false
                showCustomSource = true
            },
            onDismiss = { showSource = false },
        )
    }

    if (showModel) {
        ModelPickerSheet(
            groups = state.groups,
            current = state.model,
            onSelect = { phone ->
                showModel = false
                vm.selectModel(phone)
            },
            onDismiss = { showModel = false },
        )
    }

    if (showTarget) {
        TargetPickerSheet(
            targets = state.targets,
            current = state.target,
            onSelect = { target ->
                showTarget = false
                vm.selectTarget(target)
            },
            onDismiss = { showTarget = false },
        )
    }

    if (showCustomSource) {
        CustomSourceDialog(
            onDismiss = { showCustomSource = false },
            onAdd = { source ->
                showCustomSource = false
                vm.selectSource(source)
            },
        )
    }

    if (showLimit) {
        CorrectionLimitDialog(
            current = state.correctionLimitHz,
            onDismiss = { showLimit = false },
            onApply = { hz ->
                showLimit = false
                vm.setCorrectionLimit(hz)
            },
        )
    }

    if (showExport) {
        ExportSheet(
            presetName = vm.presetName(),
            preamp = state.preamp,
            bandCount = state.bands.count { it.freq <= state.correctionLimitHz },
            forceMode = state.forceMode,
            limitHz = state.correctionLimitHz,
            powerampContent = vm.powerampExport(),
            apoContent = vm.apoExport(),
            jsonFileName = vm.exportFileName("json"),
            txtFileName = vm.exportFileName("txt"),
            onCopy = { content ->
                clipboard.setText(AnnotatedString(content))
                scope.launch { snackbar.showSnackbar("Preset copied to clipboard") }
            },
            onSave = { fileName, content ->
                pendingSave = ExportPayload(fileName, content)
                saveLauncher.launch(fileName)
            },
            onDismiss = { showExport = false },
        )
    }

    val band = editingBand
    if (band != null) {
        BandEditDialog(
            index = state.bands.indexOfFirst { it.id == band.id }.coerceAtLeast(0),
            band = band,
            onDismiss = { editingBand = null },
            onApply = { updated ->
                vm.updateBand(band.id) { updated }
                editingBand = null
            },
        )
    }
}

@Composable
private fun TopBar(
    state: StudioState,
    onSource: () -> Unit,
    onModel: () -> Unit,
    onTarget: () -> Unit,
    onExport: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LogoMark(Modifier.size(28.dp))
        Spacer(Modifier.width(10.dp))
        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item {
                SelectorPill(
                    text = state.source.name + if (state.source.folder.isNotEmpty()) " · ${state.source.dbType}" else "",
                    onClick = onSource,
                )
            }
            item {
                SelectorPill(
                    text = state.model?.name ?: "Select model",
                    onClick = onModel,
                    accent = if (state.model != null) Palette.TextPrimary else Palette.TextSecondary,
                )
            }
            item {
                SelectorPill(
                    text = state.target,
                    onClick = onTarget,
                    accent = Palette.Cyan,
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.CardElevated)
                .border(1.dp, Palette.Border, RoundedCornerShape(12.dp))
                .clickable(onClick = onExport),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.FileDownload,
                contentDescription = "Export preset",
                tint = Palette.Cyan,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun GraphCard(state: StudioState, vm: StudioViewModel, modifier: Modifier) {
    StudioCard(modifier) {
        Box(Modifier.fillMaxSize()) {
            FrGraph(
                raw = state.rawRel,
                target = state.targetRel,
                eq = state.eqResponse,
                bands = state.bands,
                referenceSpl = state.referenceSpl,
                splView = state.splView,
                limitHz = state.correctionLimitHz,
                selectedBandId = state.selectedBandId,
                onSelectBand = vm::selectBand,
                onBandChange = { id, freq, gain ->
                    vm.updateBand(id) { it.copy(freq = freq, gain = gain) }
                },
                modifier = Modifier.fillMaxSize(),
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 12.dp, top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LegendItem(Palette.Silver, "RAW")
                LegendItem(Palette.Cyan, "TARGET", dashed = true)
                LegendItem(Palette.Crimson, "EQ'D")
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 10.dp, top = 8.dp),
                horizontalAlignment = Alignment.End,
            ) {
                MetricPill(
                    "${state.bands.count { it.freq <= state.correctionLimitHz }} / 31 BANDS",
                    Palette.TextSecondary,
                )
                Spacer(Modifier.height(4.dp))
                if (state.forceMode) {
                    MetricPill("UNCONSTRAINED", Palette.Crimson)
                } else {
                    MetricPill("STANDARD", Palette.Cyan)
                }
            }

            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 8.dp, bottom = 26.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ViewToggle("±15 dB", !state.splView) { vm.setSplView(false) }
                ViewToggle("40–100", state.splView) { vm.setSplView(true) }
            }

            if (state.cached) {
                MetricPill(
                    text = "CACHED",
                    color = Palette.Amber,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 10.dp, bottom = 26.dp),
                )
            }

            if (state.loading && state.rawRel == null) {
                CircularProgressIndicator(
                    color = Palette.Cyan,
                    strokeWidth = 2.dp,
                    modifier = Modifier.align(Alignment.Center).size(26.dp),
                )
            }
        }
    }
}

@Composable
private fun ViewToggle(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        style = mono(8.sp, FontWeight.SemiBold, if (active) Palette.Background else Palette.TextSecondary),
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(if (active) Palette.Cyan else Palette.CardElevated)
            .border(1.dp, if (active) Palette.Cyan else Palette.Border, RoundedCornerShape(5.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

@Composable
private fun ActionStrip(state: StudioState, vm: StudioViewModel, solveProgress: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.widthIn(min = 62.dp)) {
            Text(
                "PREAMP",
                style = mono(7.5.sp, FontWeight.Medium, Palette.TextFaint),
                letterSpacing = 1.2.sp,
            )
            Text(formatPreamp(state.preamp), style = mono(15.sp, FontWeight.SemiBold, Palette.Amber))
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = { vm.autoEq(false) },
            enabled = !state.solving && state.rawRel != null,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.Cyan,
                contentColor = Palette.Background,
                disabledContainerColor = Palette.CardElevated,
                disabledContentColor = Palette.TextFaint,
            ),
            contentPadding = PaddingValues(horizontal = 12.dp),
            modifier = Modifier.height(40.dp),
        ) {
            if (state.solving) {
                CircularProgressIndicator(
                    color = Palette.Cyan,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "${solveProgress.coerceAtLeast(1)}/31",
                    style = mono(10.sp, FontWeight.SemiBold, Palette.Cyan),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.AutoFixHigh,
                    contentDescription = null,
                    tint = Palette.Background,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("AutoEQ", style = mono(10.sp, FontWeight.SemiBold, Palette.Background))
            }
        }
        Spacer(Modifier.width(6.dp))
        ForceToggle(active = state.forceMode, enabled = !state.solving) {
            val next = !state.forceMode
            vm.setForceMode(next)
            vm.autoEq(next)
        }
        Spacer(Modifier.weight(1f))
        IconAction(Icons.Rounded.Add, "Add band", enabled = state.bands.size < 31) { vm.addBand() }
        Spacer(Modifier.width(6.dp))
        IconAction(Icons.Rounded.RestartAlt, "Reset") { vm.reset() }
    }
}

@Composable
private fun ForceToggle(active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Palette.Crimson.copy(alpha = 0.14f) else Palette.CardElevated)
            .border(
                width = 1.dp,
                color = if (active) Palette.Crimson.copy(alpha = 0.60f) else Palette.Border,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = if (active) Palette.Crimson else Palette.TextSecondary,
            modifier = Modifier.size(13.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            "FORCE",
            style = mono(8.sp, FontWeight.SemiBold, if (active) Palette.Crimson else Palette.TextSecondary),
        )
    }
}

@Composable
private fun IconAction(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.CardElevated)
            .border(1.dp, Palette.Border, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) Palette.TextPrimary else Palette.TextFaint,
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun StatusLine(state: StudioState, onLimit: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.status,
            style = mono(7.5.sp, FontWeight.Normal, Palette.TextFaint),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val limitActive = state.correctionLimitHz < BandLimits.MAX_FREQ
        Text(
            text = if (limitActive) "≤ ${formatFrequencyShort(state.correctionLimitHz)}" else "LIMIT",
            style = mono(7.5.sp, FontWeight.SemiBold, if (limitActive) Palette.Cyan else Palette.TextFaint),
            modifier = Modifier
                .clip(RoundedCornerShape(5.dp))
                .background(
                    if (limitActive) Palette.Cyan.copy(alpha = 0.10f) else Palette.CardElevated,
                )
                .border(
                    1.dp,
                    if (limitActive) Palette.Cyan.copy(alpha = 0.45f) else Palette.Border,
                    RoundedCornerShape(5.dp),
                )
                .clickable(onClick = onLimit)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        if (state.solverMaxError > 0.0) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = "MAX ±${formatDb(state.solverMaxError, 2)} dB",
                style = mono(7.5.sp, FontWeight.Medium, Palette.Amber),
            )
        }
    }
}

@Composable
private fun BandList(
    state: StudioState,
    vm: StudioViewModel,
    onEdit: (Band) -> Unit,
    modifier: Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "PARAMETRIC EQ",
                style = mono(8.5.sp, FontWeight.SemiBold, Palette.TextSecondary),
                letterSpacing = 1.4.sp,
            )
            Spacer(Modifier.weight(1f))
            val clampedCount = state.bands.count { it.freq > state.correctionLimitHz }
            if (clampedCount > 0) {
                Text(
                    "$clampedCount CLAMPED",
                    style = mono(7.5.sp, FontWeight.Medium, Palette.Crimson),
                )
                Spacer(Modifier.width(8.dp))
            }
            Text("${state.bands.size} / 31", style = mono(8.sp, FontWeight.Medium, Palette.TextFaint))
        }

        if (state.bands.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No bands — run AutoEQ or tap +",
                    style = mono(9.sp, FontWeight.Normal, Palette.TextFaint),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(state.bands, key = { _, band -> band.id }) { index, band ->
                    BandCard(
                        index = index,
                        band = band,
                        clamped = band.freq > state.correctionLimitHz,
                        selected = band.id == state.selectedBandId,
                        onSelect = { vm.selectBand(band.id) },
                        onChange = { transform -> vm.updateBand(band.id, transform) },
                        onRemove = { vm.removeBand(band.id) },
                        onEdit = { onEdit(band) },
                    )
                }
            }
        }
    }
}

private fun writeToUri(context: Context, uri: Uri, content: String) {
    val stream = context.contentResolver.openOutputStream(uri)
        ?: error("Could not open the destination")
    stream.use { it.write(content.toByteArray(Charsets.UTF_8)) }
}
