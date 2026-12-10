package com.squigeq.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.squigeq.data.BrandGroup
import com.squigeq.data.FLAT_TARGET
import com.squigeq.data.PhoneEntry
import com.squigeq.data.SquigSource
import com.squigeq.ui.theme.Palette
import com.squigeq.ui.theme.mono
import java.util.Locale

@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, style = mono(10.sp, FontWeight.Normal, Palette.TextFaint)) },
        leadingIcon = {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = Palette.TextFaint, modifier = Modifier.size(16.dp))
        },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Palette.Cyan,
            unfocusedBorderColor = Palette.Border,
            focusedTextColor = Palette.TextPrimary,
            unfocusedTextColor = Palette.TextPrimary,
            cursorColor = Palette.Cyan,
            focusedContainerColor = Palette.CardElevated,
            unfocusedContainerColor = Palette.CardElevated,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcePickerSheet(
    sources: List<SquigSource>,
    current: SquigSource,
    onSelect: (SquigSource) -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, sources) {
        if (query.isBlank()) sources
        else sources.filter {
            it.name.contains(query, ignoreCase = true) ||
                it.dbType.contains(query, ignoreCase = true) ||
                it.baseUrl.contains(query, ignoreCase = true)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.Border) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 20.dp)) {
            Text("Database", style = mono(15.sp, FontWeight.SemiBold, Palette.TextPrimary))
            Spacer(Modifier.height(2.dp))
            Text(
                "${sources.size} Squiglink databases · cached for offline use",
                style = mono(8.sp, FontWeight.Normal, Palette.TextFaint),
            )
            Spacer(Modifier.height(12.dp))
            SearchField(query, { query = it }, "Search databases")

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Cyan.copy(alpha = 0.07f))
                    .border(1.dp, Palette.Cyan.copy(alpha = 0.30f), RoundedCornerShape(10.dp))
                    .clickable(onClick = onCustom)
                    .padding(11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Language, contentDescription = null, tint = Palette.Cyan, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(9.dp))
                Column {
                    Text("Custom Squiglink URL", style = mono(11.sp, FontWeight.Medium, Palette.Cyan))
                    Text("Paste any *.squig.link database", style = mono(8.sp, FontWeight.Normal, Palette.TextFaint))
                }
            }

            Spacer(Modifier.height(6.dp))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                items(filtered, key = { it.id }) { source ->
                    SourceRow(source, source.id == current.id) { onSelect(source) }
                }
            }
        }
    }
}

@Composable
private fun SourceRow(source: SquigSource, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Palette.Cyan.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                source.name,
                style = mono(11.sp, FontWeight.Medium, if (selected) Palette.Cyan else Palette.TextPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${source.dbType} · ${source.baseUrl.removePrefix("https://")}${source.folder}",
                style = mono(7.5.sp, FontWeight.Normal, Palette.TextFaint),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = Palette.Cyan, modifier = Modifier.size(15.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPickerSheet(
    groups: List<BrandGroup>,
    current: PhoneEntry?,
    onSelect: (PhoneEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, groups) {
        if (query.isBlank()) groups
        else groups.mapNotNull { group ->
            val matches = group.phones.filter {
                it.name.contains(query, ignoreCase = true) ||
                    group.brand.contains(query, ignoreCase = true)
            }
            if (matches.isEmpty()) null else group.copy(phones = matches)
        }
    }
    val count = filtered.sumOf { it.phones.size }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.Border) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 20.dp)) {
            Text("Headphone model", style = mono(15.sp, FontWeight.SemiBold, Palette.TextPrimary))
            Spacer(Modifier.height(2.dp))
            Text("$count models", style = mono(8.sp, FontWeight.Normal, Palette.TextFaint))
            Spacer(Modifier.height(12.dp))
            SearchField(query, { query = it }, "Search brand or model")

            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
                filtered.forEachIndexed { groupIndex, group ->
                    item(key = "brand:$groupIndex") {
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp)) {
                            Text(
                                group.brand.ifBlank { "OTHER" }.uppercase(Locale.US),
                                style = mono(8.sp, FontWeight.SemiBold, Palette.TextFaint),
                                letterSpacing = 1.2.sp,
                            )
                        }
                    }
                    items(
                        items = group.phones,
                        key = { "$groupIndex:${it.fileBase}:${it.name}" },
                    ) { phone ->
                        ModelRow(phone, phone == current) { onSelect(phone) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelRow(phone: PhoneEntry, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Palette.Cyan.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                phone.name,
                style = mono(11.sp, FontWeight.Medium, if (selected) Palette.Cyan else Palette.TextPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                phone.fileBase,
                style = mono(7.5.sp, FontWeight.Normal, Palette.TextFaint),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = Palette.Cyan, modifier = Modifier.size(15.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TargetPickerSheet(
    targets: List<String>,
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Palette.Border) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text("Target curve", style = mono(15.sp, FontWeight.SemiBold, Palette.TextPrimary))
            Spacer(Modifier.height(2.dp))
            Text(
                "Read from the database's config.js · Flat is a 0 dB reference",
                style = mono(8.sp, FontWeight.Normal, Palette.TextFaint),
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                items(targets, key = { it }) { target ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (target == current) Palette.Cyan.copy(alpha = 0.08f) else Color.Transparent)
                            .clickable { onSelect(target) }
                            .padding(horizontal = 9.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                target,
                                style = mono(11.sp, FontWeight.Medium, if (target == current) Palette.Cyan else Palette.TextPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (target == FLAT_TARGET) "Synthetic 0 dB" else "data/$target Target.txt",
                                style = mono(7.5.sp, FontWeight.Normal, Palette.TextFaint),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (target == current) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Palette.Cyan, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CustomSourceDialog(onDismiss: () -> Unit, onAdd: (SquigSource) -> Unit) {
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        title = { Text("Custom database", style = mono(14.sp, FontWeight.SemiBold, Palette.TextPrimary)) },
        text = {
            Column {
                Text(
                    "Paste a Squiglink site URL, for example https://precog.squig.link",
                    style = mono(9.sp, FontWeight.Normal, Palette.TextSecondary),
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; error = null },
                    placeholder = { Text("https://…", style = mono(11.sp, FontWeight.Normal, Palette.TextFaint)) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Palette.Cyan,
                        unfocusedBorderColor = Palette.Border,
                        focusedTextColor = Palette.TextPrimary,
                        unfocusedTextColor = Palette.TextPrimary,
                        cursorColor = Palette.Cyan,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error!!, style = mono(9.sp, FontWeight.Medium, Palette.Red))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val source = runCatching { SquigSource.custom(url) }.getOrElse { throwable ->
                        error = throwable.message ?: "That URL could not be parsed"
                        null
                    }
                    if (source != null) onAdd(source)
                },
            ) {
                Text("Open", style = mono(11.sp, FontWeight.SemiBold, Palette.Cyan))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", style = mono(11.sp, FontWeight.Medium, Palette.TextSecondary))
            }
        },
    )
}
