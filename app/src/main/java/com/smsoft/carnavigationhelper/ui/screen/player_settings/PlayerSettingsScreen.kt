package com.smsoft.carnavigationhelper.ui.screen.player_settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.smsoft.carnavigationhelper.ui.composable.PlayerSettings
import com.smsoft.carnavigationhelper.ui.composable.PlayerSettingsPart

/**
 * The player settings inside the settings screen: [PlayerSettingsPart.LIBRARY] is the "Music" tab (library only,
 * the sync block is not repeated there), [PlayerSettingsPart.SYNC] the sync rows of the "Home Assistant sync" tab
 * ([afterSync] is shown between the music sync and the second sync server: trips and EV settings).
 */
@Composable
fun PlayerSettingsContent(
    part: PlayerSettingsPart,
    onBlacklistAction: () -> Unit,
    modifier: Modifier = Modifier,
    afterSync: @Composable () -> Unit = {},
) {
    val viewModel: PlayerSettingsViewModel = hiltViewModel()
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
        onResult = { uri ->
            uri?.let {
                try {
                    // Read and write: content sync copies files into this folder. Read only if the provider refuses write
                    try {
                        context.contentResolver.takePersistableUriPermission(
                            it,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    } catch (_: SecurityException) {
                        context.contentResolver.takePersistableUriPermission(
                            it,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    viewModel.saveFolder(context, it.toString())
                } catch (_: SecurityException) {
                    // Without a persisted grant the folder can not be read later, so the old one is kept
                }
            }
        }
    )
    PlayerSettings(
        modifier = modifier,
        viewModel = viewModel,
        onPickFolder = {
            // A scan reads the folder it started with, so changing it now would leave the old one in the list
            if (!viewModel.isPlaylistUpdating.value) launcher.launch(null)
        },
        onBlacklistAction = onBlacklistAction,
        part = part,
        afterSync = afterSync,
    )
}
