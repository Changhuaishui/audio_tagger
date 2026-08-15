package com.example.tagger

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.tagger.ui.privatefiles.PrivateFilesScreen
import com.example.tagger.ui.privatefiles.PrivateFilesViewModel
import com.example.tagger.ui.theme.AudioTaggerTheme

/** Android/data 持久文件管理器：独立全屏，不再依附主界面对话框。 */
class PrivateFilesActivity : ComponentActivity() {
    private val viewModel: PrivateFilesViewModel by viewModels()

    private val destinationPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val persisted = persistDestinationPermission(uri)
        if (persisted) {
            viewModel.onDestinationGranted(uri)
        } else {
            Toast.makeText(this, "该目录没有可持久化写权限，请选择其他目录", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AudioTaggerTheme {
                val state by viewModel.uiState.collectAsState()
                PrivateFilesScreen(
                    state = state,
                    onClose = ::finish,
                    onConnectExisting = viewModel::connectExisting,
                    onFindPairingService = viewModel::findPairingService,
                    onPairingPortChange = viewModel::updatePairingPort,
                    onPairingCodeChange = viewModel::updatePairingCode,
                    onConnectionPortChange = viewModel::updateConnectionPort,
                    onPairAndConnect = viewModel::pairAndConnect,
                    onOpenDirectory = viewModel::openDirectory,
                    onGoToParent = viewModel::goToParentDirectory,
                    onRefresh = viewModel::refreshDirectory,
                    onRecursiveScan = viewModel::scanCurrentDirectory,
                    onCategoryFilter = viewModel::setCategoryFilter,
                    onToggleFile = viewModel::toggleFile,
                    onToggleAllVisible = viewModel::toggleAllVisible,
                    onSelectNewest = viewModel::selectNewestVisible,
                    onChooseDestination = { destinationPicker.launch(null) },
                    onSave = viewModel::saveSelected,
                    onRequestMove = viewModel::requestMoveSelected,
                    onConfirmMove = viewModel::confirmMoveSelected,
                    onDismissMove = viewModel::dismissMoveConfirmation,
                    onCancelOperation = viewModel::cancelCurrentOperation,
                    loadThumbnail = viewModel::loadThumbnail
                )
            }
        }
        viewModel.openScreen()
    }

    private fun persistDestinationPermission(uri: Uri): Boolean = try {
        contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    } catch (_: Exception) {
        false
    }
}
