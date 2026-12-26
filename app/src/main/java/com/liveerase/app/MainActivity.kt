package com.liveerase.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.liveerase.app.ui.EditorScreen
import com.liveerase.app.ui.EditorViewModel
import com.liveerase.app.ui.HomeScreen
import com.liveerase.app.ui.theme.AccentCyan
import com.liveerase.app.ui.theme.LiveEraseTheme
import com.liveerase.app.ui.theme.SurfaceDark
import com.liveerase.app.ui.theme.TextPrimary
import com.liveerase.app.ui.theme.TextSecondary

class MainActivity : ComponentActivity() {

    private fun requiredMediaPermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.ACCESS_MEDIA_LOCATION
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.ACCESS_MEDIA_LOCATION
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasMediaPermissions(): Boolean {
        val corePerms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return corePerms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            LiveEraseTheme {
                val vm: EditorViewModel = viewModel()
                val state by vm.uiState.collectAsState()

                var pendingActionAfterPerm by remember { mutableStateOf<(() -> Unit)?>(null) }
                var pendingManualCoverUri by remember { mutableStateOf<Uri?>(null) }

                val mediaPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        vm.loadMedia(uri)
                    }
                }

                val manualVideoPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { videoUri ->
                    val coverUri = pendingManualCoverUri
                    pendingManualCoverUri = null
                    if (coverUri != null && videoUri != null) {
                        vm.loadPairedLivePhoto(coverUri, videoUri)
                    }
                }

                val manualCoverPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { coverUri ->
                    if (coverUri != null) {
                        pendingManualCoverUri = coverUri
                        Toast.makeText(this, "第 2 步：请选择对应的动态视频 (.mp4/.mov)", Toast.LENGTH_LONG).show()
                        manualVideoPicker.launch(arrayOf("video/*"))
                    }
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    val action = pendingActionAfterPerm
                    pendingActionAfterPerm = null
                    action?.invoke()
                }

                fun runWithMediaPermissions(action: () -> Unit) {
                    if (hasMediaPermissions()) {
                        action()
                    } else {
                        pendingActionAfterPerm = action
                        permissionLauncher.launch(requiredMediaPermissions())
                    }
                }

                if (state.media == null) {
                    HomeScreen(
                        isLoading = state.isLoadingMedia,
                        isScanningLivePhotos = state.isScanningLivePhotos,
                        showLivePhotoPicker = state.showLivePhotoPicker,
                        scannedLivePhotos = state.scannedLivePhotos,
                        onScanLivePhotos = {
                            runWithMediaPermissions {
                                vm.scanDeviceLivePhotos()
                            }
                        },
                        onSelectScannedItem = { item ->
                            vm.selectScannedLivePhoto(item)
                        },
                        onDismissLivePhotoPicker = {
                            vm.dismissLivePhotoPicker()
                        },
                        onPickMedia = {
                            runWithMediaPermissions {
                                mediaPicker.launch(arrayOf("image/*", "video/mp4", "video/quicktime"))
                            }
                        },
                        onManualPairPick = {
                            Toast.makeText(this, "第 1 步：请先选择实况图的封面照片", Toast.LENGTH_SHORT).show()
                            manualCoverPicker.launch(arrayOf("image/*"))
                        }
                    )
                } else {
                    EditorScreen(
                        state = state,
                        viewModel = vm
                    )
                }

                state.errorMessage?.let { msg ->
                    AlertDialog(
                        onDismissRequest = { vm.dismissError() },
                        containerColor = SurfaceDark,
                        title = { Text("提示", color = TextPrimary) },
                        text = { Text(msg, color = TextSecondary) },
                        confirmButton = {
                            TextButton(onClick = { vm.dismissError() }) {
                                Text("知道了", color = AccentCyan)
                            }
                        }
                    )
                }
            }
        }
    }
}
