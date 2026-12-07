package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.music.bitchord.R
import com.music.bitchord.data.drive.DriveLibrary
import com.music.bitchord.data.drive.DriveLibraryClient
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.CancellationException

/**
 * Settings → Sources → Google Drive → Add folder: a browser for the folders
 * in the connected account.
 *
 * Tapping a row walks into that folder; the control on the right ticks it for
 * indexing. The ticks survive walking up and down, so a library can be built
 * from several branches in one visit.
 */
@Composable
fun DriveFolderPickerScreen(
    contentPadding: PaddingValues,
    /** Leaves the page once the selection has been saved. */
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val rootLabel = stringResource(R.string.drive_folders_root)
    var path by remember { mutableStateOf(listOf(DriveLibrary.Folder("root", rootLabel))) }
    var folders by remember { mutableStateOf<List<DriveLibraryClient.Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val selected = remember {
        mutableStateMapOf<String, String>().apply {
            DriveLibrary.settings.value.folders.forEach { put(it.id, it.name) }
        }
    }

    val current = path.last()
    LaunchedEffect(current.id) {
        loading = true
        error = null
        try {
            folders = DriveLibrary.listFolders(context, current.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = e.message ?: context.getString(R.string.unknown_error)
        } finally {
            loading = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.drive_folders_title))

        if (selected.isNotEmpty()) {
            SettingsGroup(
                header = stringResource(R.string.drive_folders_selected_header),
                topSpacing = 0.dp,
            ) {
                selected.entries
                    .sortedBy { it.value.lowercase() }
                    .forEachIndexed { index, folder ->
                        if (index > 0) RowDivider()
                        SettingsRow(
                            icon = SfIcons.Folder,
                            title = folder.value,
                            value = stringResource(R.string.drive_library_remove),
                            onClick = { selected.remove(folder.key) },
                        )
                    }
                RowDivider()
                SettingsRow(
                    icon = SfIcons.Close,
                    title = stringResource(R.string.drive_folders_clear),
                    onClick = { selected.clear() },
                )
            }
        }

        SettingsGroup(header = current.name, topSpacing = 0.dp) {
            if (path.size > 1) {
                SettingsRow(
                    icon = SfIcons.ArrowBack,
                    title = path[path.size - 2].name,
                    onClick = { path = path.dropLast(1) },
                )
                RowDivider()
            }
            when {
                loading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                error != null -> SettingsRow(
                    icon = SfIcons.ErrorOutline,
                    title = stringResource(R.string.drive_folders_error, error.orEmpty()),
                )
                folders.isEmpty() -> SettingsRow(
                    icon = SfIcons.Folder,
                    title = stringResource(R.string.drive_folders_empty),
                )
                else -> folders.forEachIndexed { index, folder ->
                    if (index > 0) RowDivider()
                    val isSelected = selected.containsKey(folder.id)
                    SettingsRow(
                        icon = SfIcons.Folder,
                        title = folder.name,
                        value = if (isSelected) stringResource(R.string.drive_folders_selected) else null,
                        trailing = {
                            IconButton(
                                onClick = {
                                    if (isSelected) selected.remove(folder.id)
                                    else selected[folder.id] = folder.name
                                },
                            ) {
                                Icon(
                                    imageVector = if (isSelected) SfIcons.Check else SfIcons.Add,
                                    contentDescription = stringResource(
                                        if (isSelected) {
                                            R.string.drive_folders_selected
                                        } else {
                                            R.string.drive_library_add_folder
                                        },
                                    ),
                                )
                            }
                        },
                        onClick = { path = path + DriveLibrary.Folder(folder.id, folder.name) },
                    )
                }
            }
        }

        val currentIsSelectable = path.size > 1
        val chosen = buildList {
            addAll(selected.map { DriveLibrary.Folder(it.key, it.value) })
            // The folder the listener is looking at counts as chosen too: tapping
            // the button here should add the folder they opened, not silently
            // re-add whichever folder happened to be ticked earlier.
            if (currentIsSelectable && current.id !in selected) add(current)
        }

        Box(modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
            PrimaryButton(
                text = when {
                    chosen.isEmpty() -> stringResource(R.string.drive_folders_choose)
                    chosen.size == 1 -> stringResource(R.string.drive_folders_add_one)
                    else -> stringResource(R.string.drive_folders_add_many, chosen.size)
                },
                enabled = !loading && chosen.isNotEmpty(),
                onClick = {
                    val before = DriveLibrary.settings.value.folders
                    DriveLibrary.addFolders(chosen)
                    before.filterNot { folder -> chosen.any { it.id == folder.id } }
                        .forEach { DriveLibrary.removeFolder(it.id) }
                    if (DriveLibrary.settings.value.folders.isNotEmpty()) {
                        DriveLibrary.scan(context)
                    }
                    onDone()
                },
            )
        }
    }
}
