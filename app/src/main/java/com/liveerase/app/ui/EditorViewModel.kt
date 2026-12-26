package com.liveerase.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.liveerase.app.engine.WatermarkInpainter
import com.liveerase.app.media.ExportFormat
import com.liveerase.app.media.ExportResult
import com.liveerase.app.media.InpaintMode
import com.liveerase.app.media.LoadedMedia
import com.liveerase.app.media.MediaRepository
import com.liveerase.app.media.NormalizedPoint
import com.liveerase.app.media.NormalizedRect
import com.liveerase.app.media.NormalizedStroke
import com.liveerase.app.media.ProcessingProgress
import com.liveerase.app.media.ScannedLivePhotoItem
import com.liveerase.app.media.VivoLivePhotoCodec
import com.liveerase.app.media.WatermarkMaskSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MaskTool {
    RECT,
    BRUSH
}

data class EditorUiState(
    val media: LoadedMedia? = null,
    val isLoadingMedia: Boolean = false,
    val isScanningLivePhotos: Boolean = false,
    val showLivePhotoPicker: Boolean = false,
    val scannedLivePhotos: List<ScannedLivePhotoItem> = emptyList(),
    val errorMessage: String? = null,
    val activeTool: MaskTool = MaskTool.RECT,
    val brushWidthFraction: Float = 0.045f,
    val maskSpec: WatermarkMaskSpec = WatermarkMaskSpec(),
    val inpaintMode: InpaintMode = InpaintMode.TEXTURE_ADAPT,
    val radiusPx: Float = 6f,
    val currentFrameIndex: Int = 0,
    val isPlaying: Boolean = false,
    val showPreviewRepaired: Boolean = false,
    val previewRepairedBitmap: Bitmap? = null,
    val isGeneratingPreview: Boolean = false,
    val selectedExportFormat: ExportFormat = ExportFormat.VIVO_DUAL_LIVE,
    val processingProgress: ProcessingProgress? = null,
    val exportResult: ExportResult? = null
)

class EditorViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val undoStack = ArrayDeque<WatermarkMaskSpec>()
    private var nextId = 1L
    private var playbackJob: Job? = null

    fun scanDeviceLivePhotos() {
        _uiState.update {
            it.copy(
                isScanningLivePhotos = true,
                showLivePhotoPicker = true,
                errorMessage = null
            )
        }
        viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    VivoLivePhotoCodec.scanDeviceLivePhotos(getApplication())
                }
                _uiState.update {
                    it.copy(
                        isScanningLivePhotos = false,
                        scannedLivePhotos = list
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isScanningLivePhotos = false,
                        showLivePhotoPicker = false,
                        errorMessage = "扫描实况图失败：${e.message ?: "请检查相册权限"}"
                    )
                }
            }
        }
    }

    fun dismissLivePhotoPicker() {
        _uiState.update { it.copy(showLivePhotoPicker = false) }
    }

    fun selectScannedLivePhoto(item: ScannedLivePhotoItem) {
        _uiState.update { it.copy(showLivePhotoPicker = false) }
        if (item.isDualFile && item.videoUri != null) {
            loadPairedLivePhoto(item.imageUri, item.videoUri, item.displayName)
        } else {
            loadMedia(item.imageUri)
        }
    }

    fun loadPairedLivePhoto(imageUri: Uri, videoUri: Uri, displayName: String? = null) {
        stopPlayback()
        _uiState.update {
            it.copy(
                isLoadingMedia = true,
                errorMessage = null,
                exportResult = null,
                showPreviewRepaired = false,
                previewRepairedBitmap = null
            )
        }

        viewModelScope.launch {
            try {
                val loaded = MediaRepository.loadPairedLivePhoto(
                    context = getApplication(),
                    imageUri = imageUri,
                    videoUri = videoUri,
                    displayNameOverride = displayName
                )
                undoStack.clear()
                _uiState.update {
                    it.copy(
                        media = loaded,
                        isLoadingMedia = false,
                        maskSpec = WatermarkMaskSpec(),
                        currentFrameIndex = 0,
                        selectedExportFormat = loaded.supportedExportFormats().first()
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoadingMedia = false,
                        errorMessage = e.message ?: "合并加载实况图失败"
                    )
                }
            }
        }
    }

    fun loadMedia(uri: Uri) {
        stopPlayback()
        _uiState.update {
            it.copy(
                isLoadingMedia = true,
                errorMessage = null,
                exportResult = null,
                showPreviewRepaired = false,
                previewRepairedBitmap = null
            )
        }

        viewModelScope.launch {
            try {
                val loaded = MediaRepository.loadMedia(getApplication(), uri)
                undoStack.clear()
                _uiState.update {
                    it.copy(
                        media = loaded,
                        isLoadingMedia = false,
                        maskSpec = WatermarkMaskSpec(),
                        currentFrameIndex = 0,
                        selectedExportFormat = loaded.supportedExportFormats().first()
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoadingMedia = false,
                        errorMessage = e.message ?: "加载文件失败"
                    )
                }
            }
        }
    }

    fun closeMedia() {
        stopPlayback()
        _uiState.value.media?.previewFrames?.forEach { if (!it.isRecycled) it.recycle() }
        _uiState.value.previewRepairedBitmap?.let { if (!it.isRecycled) it.recycle() }
        undoStack.clear()
        _uiState.value = EditorUiState()
    }

    fun showErrorMessage(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissExportResult() {
        _uiState.update { it.copy(exportResult = null) }
    }

    fun setActiveTool(tool: MaskTool) {
        _uiState.update { it.copy(activeTool = tool, showPreviewRepaired = false) }
    }

    fun setBrushWidth(fraction: Float) {
        _uiState.update { it.copy(brushWidthFraction = fraction.coerceIn(0.015f, 0.14f)) }
    }

    fun setInpaintMode(mode: InpaintMode) {
        _uiState.update { it.copy(inpaintMode = mode) }
        if (_uiState.value.showPreviewRepaired) {
            refreshSingleFramePreview()
        }
    }

    fun setRadiusPx(radius: Float) {
        _uiState.update { it.copy(radiusPx = radius.coerceIn(3f, 15f)) }
    }

    fun setExportFormat(format: ExportFormat) {
        _uiState.update { it.copy(selectedExportFormat = format) }
    }

    fun addRect(left: Float, top: Float, right: Float, bottom: Float) {
        val norm = NormalizedRect(nextId++, left, top, right, bottom).normalized()
        if ((norm.right - norm.left) < 0.01f || (norm.bottom - norm.top) < 0.01f) return
        pushUndo()
        _uiState.update { state ->
            state.copy(
                maskSpec = state.maskSpec.copy(rects = state.maskSpec.rects + norm),
                showPreviewRepaired = false
            )
        }
    }

    fun removeRect(id: Long) {
        pushUndo()
        _uiState.update { state ->
            state.copy(
                maskSpec = state.maskSpec.copy(rects = state.maskSpec.rects.filterNot { it.id == id }),
                showPreviewRepaired = false
            )
        }
    }

    fun addStroke(points: List<NormalizedPoint>) {
        if (points.isEmpty()) return
        pushUndo()
        val stroke = NormalizedStroke(
            id = nextId++,
            points = points,
            strokeWidthFraction = _uiState.value.brushWidthFraction
        )
        _uiState.update { state ->
            state.copy(
                maskSpec = state.maskSpec.copy(strokes = state.maskSpec.strokes + stroke),
                showPreviewRepaired = false
            )
        }
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        _uiState.update { it.copy(maskSpec = prev, showPreviewRepaired = false) }
    }

    fun clearMask() {
        if (_uiState.value.maskSpec.isEmpty) return
        pushUndo()
        _uiState.update { it.copy(maskSpec = WatermarkMaskSpec(), showPreviewRepaired = false) }
    }

    fun seekFrame(index: Int) {
        val media = _uiState.value.media ?: return
        val clamped = index.coerceIn(0, (media.previewFrames.size - 1).coerceAtLeast(0))
        _uiState.update { it.copy(currentFrameIndex = clamped, showPreviewRepaired = false) }
    }

    fun togglePlayback() {
        if (_uiState.value.isPlaying) {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    private fun startPlayback() {
        val media = _uiState.value.media ?: return
        if (media.previewFrames.size <= 1) return
        _uiState.update { it.copy(isPlaying = true, showPreviewRepaired = false) }
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            while (true) {
                val state = _uiState.value
                val frames = state.media?.previewFrames ?: break
                val delays = state.media.previewDelaysMs
                val cur = state.currentFrameIndex
                val waitMs = delays.getOrElse(cur) { 80 }.toLong().coerceIn(30L, 300L)
                delay(waitMs)
                val next = (cur + 1) % frames.size
                _uiState.update { it.copy(currentFrameIndex = next) }
            }
        }
    }

    private fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        _uiState.update { it.copy(isPlaying = false) }
    }

    fun toggleSingleFramePreview() {
        val state = _uiState.value
        if (state.showPreviewRepaired) {
            _uiState.update { it.copy(showPreviewRepaired = false) }
            return
        }
        if (state.maskSpec.isEmpty) {
            _uiState.update { it.copy(errorMessage = "请先框选或涂抹需要去除的水印区域") }
            return
        }
        stopPlayback()
        refreshSingleFramePreview()
    }

    private fun refreshSingleFramePreview() {
        val state = _uiState.value
        val media = state.media ?: return
        val frame = media.previewFrames.getOrNull(state.currentFrameIndex) ?: return
        _uiState.update { it.copy(isGeneratingPreview = true) }

        viewModelScope.launch {
            val repaired = withContext(Dispatchers.Default) {
                WatermarkInpainter.inpaint(frame, state.maskSpec, state.inpaintMode, state.radiusPx)
            }
            _uiState.update { prev ->
                prev.previewRepairedBitmap?.let { if (!it.isRecycled) it.recycle() }
                prev.copy(
                    isGeneratingPreview = false,
                    showPreviewRepaired = true,
                    previewRepairedBitmap = repaired
                )
            }
        }
    }

    fun startExport() {
        val state = _uiState.value
        val media = state.media ?: return
        if (state.maskSpec.isEmpty) {
            _uiState.update { it.copy(errorMessage = "请先框选或涂抹需要去除的水印区域") }
            return
        }
        stopPlayback()
        _uiState.update {
            it.copy(
                processingProgress = ProcessingProgress("准备处理...", 0, 100),
                errorMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val result = MediaRepository.processAndExport(
                    context = getApplication(),
                    media = media,
                    maskSpec = state.maskSpec,
                    mode = state.inpaintMode,
                    radiusPx = state.radiusPx,
                    exportFormat = state.selectedExportFormat,
                    onProgress = { progress ->
                        _uiState.update { it.copy(processingProgress = progress) }
                    }
                )
                _uiState.update {
                    it.copy(
                        processingProgress = null,
                        exportResult = result
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        processingProgress = null,
                        errorMessage = "导出失败：${e.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun pushUndo() {
        undoStack.addLast(_uiState.value.maskSpec)
        if (undoStack.size > 25) undoStack.removeFirst()
    }
}
