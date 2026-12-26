package com.liveerase.app

import android.os.Bundle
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            LiveEraseTheme {
                val vm: EditorViewModel = viewModel()
                val state by vm.uiState.collectAsState()

                // Use OpenDocument so original Motion Photo bytes (JPEG + embedded MP4)
                // are preserved verbatim without photo-picker transcoding.
                val mediaPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        vm.loadMedia(uri)
                    }
                }

                if (state.media == null) {
                    HomeScreen(
                        isLoading = state.isLoadingMedia,
                        onPickMedia = {
                            mediaPicker.launch(arrayOf("image/*", "video/mp4"))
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
