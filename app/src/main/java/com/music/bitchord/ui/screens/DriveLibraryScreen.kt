package com.music.bitchord.ui.screens

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.music.bitchord.R
import com.music.bitchord.data.backup.DriveAuth
import com.music.bitchord.data.drive.DriveLibrary
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Settings → Sources → Google Drive: the account, the folders indexed out of
 * it, whether their subfolders count, and the scan that turns those files
 * into the Library's Drive tracks.
 *
 * The account is separate from Google Drive backup's. This page asks for
 * `drive.readonly`; backup asks for its own hidden app folder, and neither
 * connection depends on the other.
 */
@Composable
fun DriveLibraryScreen(
    contentPadding: PaddingValues,
    /** Opens [DriveFolderPickerScreen]. */
    onOpenFolders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by DriveLibrary.settings.collectAsStateWithLifecycle()
    val tracks by DriveLibrary.tracks.collectAsStateWithLifecycle()
    val scan by DriveLibrary.scan.collectAsStateWithLifecycle()
    val available = remember { DriveAuth.available(context) }

    var connectError by remember { mutableStateOf<String?>(null) }
    var afterSignIn by remember { mutableStateOf<(() -> Unit)?>(null) }

    val consent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { answer ->
        val then = afterSignIn
        afterSignIn = null
        if (answer.resultCode != Activity.RESULT_OK && answer.data == null) {
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                val outcome = DriveLibrary.finishSignIn(context, answer.data)
                if (outcome is DriveAuth.Outcome.NeedsConsent) {
                    connectError = context.getString(R.string.drive_consent_incomplete)
                } else {
                    then?.invoke()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (e.statusCode != CommonStatusCodes.CANCELED) {
                    connectError = e.message ?: context.getString(R.string.unknown_error)
                }
            } catch (e: Exception) {
                connectError = e.message ?: context.getString(R.string.unknown_error)
            }
        }
    }

    fun signIn(then: () -> Unit = {}) {
        connectError = null
        scope.launch {
            try {
                when (val outcome = DriveLibrary.beginSignIn(context)) {
                    is DriveAuth.Outcome.Granted -> {
                        DriveLibrary.adopt(context, outcome.accessToken)
                        then()
                    }
                    is DriveAuth.Outcome.NeedsConsent -> {
                        afterSignIn = then
                        consent.launch(IntentSenderRequest.Builder(outcome.intent.intentSender).build())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectError = e.message ?: context.getString(R.string.unknown_error)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.drive_library_title))

        if (!available) {
            SettingsGroup(topSpacing = 0.dp) {
                SettingsRow(
                    icon = SfIcons.CloudOff,
                    title = stringResource(R.string.drive_library_unavailable),
                )
            }
            return@Column
        }

        val signedIn = settings.connected && !settings.needsSignIn
        SettingsGroup(
            header = stringResource(R.string.drive_account_header),
            footer = if (signedIn) stringResource(R.string.drive_library_footer) else null,
        ) {
            if (signedIn) {
                SettingsRow(
                    icon = SfIcons.Cloud,
                    title = settings.displayName,
                    subtitle = settings.account,
                    value = stringResource(R.string.drive_library_remove),
                    onClick = { DriveLibrary.disconnect(context) },
                )
            } else {
                SettingsRow(
                    icon = SfIcons.Cloud,
                    title = if (settings.needsSignIn) {
                        stringResource(R.string.drive_sign_in_again)
                    } else {
                        stringResource(R.string.drive_connect)
                    },
                    subtitle = if (settings.needsSignIn) {
                        stringResource(R.string.drive_library_sign_in_again_subtitle)
                    } else {
                        stringResource(R.string.drive_library_connect_subtitle)
                    },
                    onClick = { signIn() },
                )
            }
        }

        connectError?.let { error ->
            SettingsGroup(topSpacing = 12.dp) {
                SettingsRow(
                    icon = SfIcons.ErrorOutline,
                    title = stringResource(R.string.drive_connect_failed, error),
                )
            }
        }

        if (signedIn) {
            SettingsGroup(header = stringResource(R.string.drive_library_folders_header)) {
                settings.folders.forEach { folder ->
                    SettingsRow(
                        icon = SfIcons.Folder,
                        title = folder.name,
                        value = stringResource(R.string.drive_library_remove),
                        onClick = { DriveLibrary.removeFolder(folder.id) },
                    )
                    RowDivider()
                }
                SettingsRow(
                    icon = SfIcons.Folder,
                    title = stringResource(R.string.drive_library_add_folder),
                    subtitle = stringResource(R.string.drive_library_add_folder_subtitle),
                    onClick = onOpenFolders,
                )
                RowDivider()
                SettingsRow(
                    icon = SfIcons.Cloud,
                    title = stringResource(R.string.drive_library_include_subfolders),
                    subtitle = stringResource(R.string.drive_library_include_subfolders_subtitle),
                    trailing = {
                        IosSwitch(
                            checked = settings.includeSubfolders,
                            onCheckedChange = DriveLibrary::setIncludeSubfolders,
                        )
                    },
                    onClick = {
                        DriveLibrary.setIncludeSubfolders(!settings.includeSubfolders)
                    },
                )
            }

            val running = scan is DriveLibrary.Scan.Listing || scan is DriveLibrary.Scan.Reading
            SettingsGroup(
                header = stringResource(R.string.drive_library_scan),
                topSpacing = 26.dp,
            ) {
                SettingsRow(
                    icon = SfIcons.CloudDone,
                    title = if (running) {
                        stringResource(R.string.drive_library_scanning)
                    } else {
                        stringResource(R.string.drive_library_scan)
                    },
                    subtitle = scanMessage(scan),
                    enabled = settings.folders.isNotEmpty() && !running,
                    onClick = { DriveLibrary.scan(context) },
                )
                if (running) {
                    DriveProgressBar(scanFraction(scan))
                }
                RowDivider()
                SettingsRow(
                    icon = SfIcons.Clock,
                    title = stringResource(R.string.drive_library_last_scan),
                    value = if (settings.lastScanAt > 0L) {
                        formatWhen(context, settings.lastScanAt)
                    } else {
                        stringResource(R.string.drive_library_never_scanned)
                    },
                )
                RowDivider()
                SettingsRow(
                    icon = SfIcons.LibraryMusic,
                    title = stringResource(R.string.drive_library_subtitle),
                    value = stringResource(R.string.drive_library_track_count, tracks.size),
                )
            }

            val error = settings.lastError
            if (error != null && scan !is DriveLibrary.Scan.Failed) {
                Text(
                    text = stringResource(R.string.drive_library_scan_failed, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun scanMessage(scan: DriveLibrary.Scan): String = when (scan) {
    DriveLibrary.Scan.Idle -> stringResource(R.string.drive_library_scan)
    is DriveLibrary.Scan.Listing ->
        stringResource(R.string.drive_library_scan_listing, scan.folders)
    is DriveLibrary.Scan.Reading ->
        stringResource(R.string.drive_library_scan_reading, scan.done, scan.total)
    is DriveLibrary.Scan.Done ->
        stringResource(R.string.drive_library_scan_done, scan.tracks)
    is DriveLibrary.Scan.Failed ->
        if (scan.needsSignIn) {
            stringResource(R.string.drive_library_scan_needs_sign_in)
        } else {
            stringResource(R.string.drive_library_scan_failed, scan.message)
        }
}

private fun scanFraction(scan: DriveLibrary.Scan): Float? = when (scan) {
    is DriveLibrary.Scan.Reading ->
        if (scan.total > 0) scan.done.toFloat() / scan.total else null
    else -> null
}
