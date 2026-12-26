package com.liveerase.app.ui

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liveerase.app.media.ExportFormat
import com.liveerase.app.media.ExportResult
import com.liveerase.app.media.InpaintMode
import com.liveerase.app.media.MediaType
import com.liveerase.app.media.NormalizedPoint
import com.liveerase.app.media.ProcessingProgress
import com.liveerase.app.ui.theme.AccentCyan
import com.liveerase.app.ui.theme.BgDark
import com.liveerase.app.ui.theme.LiveEmerald
import com.liveerase.app.ui.theme.MaskOverlayRed
import com.liveerase.app.ui.theme.MaskStrokeRed
import com.liveerase.app.ui.theme.SurfaceDark
import com.liveerase.app.ui.theme.SurfaceElevated
import com.liveerase.app.ui.theme.TextPrimary
import com.liveerase.app.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun EditorScreen(
    state: EditorUiState,
    viewModel: EditorViewModel
) {
    val media = state.media ?: return
    val context = LocalContext.current
    var showExportDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { viewModel.closeMedia() }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = TextPrimary)
                }
                Spacer(Modifier.width(4.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val badgeColor = if (media.mediaType == MediaType.LIVE_PHOTO) LiveEmerald else AccentCyan
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(badgeColor.copy(alpha = 0.2f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(media.mediaType.badge, color = badgeColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(6.dp))
                        val titleText = if (media.mediaType == MediaType.LIVE_PHOTO && media.isDualFileLivePhoto) {
                            "实况图 (vivo 双轨已配对)"
                        } else {
                            media.mediaType.label
                        }
                        Text(
                            text = titleText,
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "${media.width}×${media.height} · ${media.frameCount} 帧",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            Button(
                onClick = { showExportDialog = true },
                enabled = !state.maskSpec.isEmpty && state.processingProgress == null,
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF082F49)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("导出", fontWeight = FontWeight.Bold)
            }
        }

        // Interactive Media Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF07090D)),
            contentAlignment = Alignment.Center
        ) {
            val activeBitmap = if (state.showPreviewRepaired && state.previewRepairedBitmap != null) {
                state.previewRepairedBitmap
            } else {
                media.previewFrames.getOrNull(state.currentFrameIndex)
            }

            if (activeBitmap != null) {
                MaskEditorCanvas(
                    bitmap = activeBitmap,
                    state = state,
                    onRectFinished = { l, t, r, b -> viewModel.addRect(l, t, r, b) },
                    onStrokeFinished = { pts -> viewModel.addStroke(pts) }
                )
            }

            if (state.isGeneratingPreview) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = AccentCyan)
                        Spacer(Modifier.width(10.dp))
                        Text("正在生成修复预览...", color = TextPrimary, fontSize = 13.sp)
                    }
                }
            }

            if (state.showPreviewRepaired) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(50))
                        .background(LiveEmerald.copy(alpha = 0.9f))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("单帧修复效果预览中（再次点击「预览」返回编辑）", color = Color.White, fontSize = 12.sp)
                }
            }
        }

        // Timeline playback bar (for animated / Live media)
        if (media.previewFrames.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { viewModel.togglePlayback() },
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(SurfaceElevated)
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "播放/暂停",
                        tint = AccentCyan
                    )
                }
                Spacer(Modifier.width(10.dp))
                Slider(
                    value = state.currentFrameIndex.toFloat(),
                    onValueChange = { viewModel.seekFrame(it.toInt()) },
                    valueRange = 0f..(media.previewFrames.size - 1).toFloat(),
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${state.currentFrameIndex + 1}/${media.previewFrames.size}",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
        }

        // Bottom Control Dock
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .background(SurfaceDark)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Primary tools row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ToolButton(
                    icon = Icons.Rounded.CropFree,
                    label = "框选",
                    selected = state.activeTool == MaskTool.RECT && !state.showPreviewRepaired,
                    onClick = { viewModel.setActiveTool(MaskTool.RECT) }
                )
                ToolButton(
                    icon = Icons.Rounded.Brush,
                    label = "涂抹",
                    selected = state.activeTool == MaskTool.BRUSH && !state.showPreviewRepaired,
                    onClick = { viewModel.setActiveTool(MaskTool.BRUSH) }
                )
                ToolButton(
                    icon = Icons.Rounded.Visibility,
                    label = if (state.showPreviewRepaired) "看原图" else "预览",
                    selected = state.showPreviewRepaired,
                    onClick = { viewModel.toggleSingleFramePreview() }
                )
                ToolButton(
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    label = "撤销",
                    selected = false,
                    onClick = { viewModel.undo() }
                )
                ToolButton(
                    icon = Icons.Rounded.DeleteOutline,
                    label = "清空",
                    selected = false,
                    onClick = { viewModel.clearMask() }
                )
            }

            // Brush width slider when brush is active
            if (state.activeTool == MaskTool.BRUSH) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("画笔粗细", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.width(64.dp))
                    Slider(
                        value = state.brushWidthFraction,
                        onValueChange = { viewModel.setBrushWidth(it) },
                        valueRange = 0.015f..0.12f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = MaskStrokeRed, activeTrackColor = MaskStrokeRed)
                    )
                }
            }

            // Inpaint mode selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                InpaintMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.inpaintMode == mode,
                        onClick = { viewModel.setInpaintMode(mode) },
                        label = { Text(mode.label, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                            selectedLabelColor = AccentCyan
                        )
                    )
                }
            }

            // Edge feather / expansion slider
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("边缘融合", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.width(64.dp))
                Slider(
                    value = state.radiusPx,
                    onValueChange = { viewModel.setRadiusPx(it) },
                    valueRange = 3f..15f,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
                )
                Text("${state.radiusPx.toInt()}px", color = TextSecondary, fontSize = 12.sp)
            }
        }
    }

    if (showExportDialog) {
        ExportFormatDialog(
            supportedFormats = media.supportedExportFormats(),
            selectedFormat = state.selectedExportFormat,
            onSelectFormat = { viewModel.setExportFormat(it) },
            onDismiss = { showExportDialog = false },
            onConfirm = {
                showExportDialog = false
                viewModel.startExport()
            }
        )
    }

    state.processingProgress?.let { progress ->
        ProcessingDialog(progress)
    }

    state.exportResult?.let { result ->
        ExportSuccessDialog(
            result = result,
            onShare = {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = result.format.mimeType
                    putExtra(Intent.EXTRA_STREAM, result.outputUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(shareIntent, "分享去水印作品"))
            },
            onDismiss = { viewModel.dismissExportResult() }
        )
    }
}

@Composable
private fun MaskEditorCanvas(
    bitmap: android.graphics.Bitmap,
    state: EditorUiState,
    onRectFinished: (Float, Float, Float, Float) -> Unit,
    onStrokeFinished: (List<NormalizedPoint>) -> Unit
) {
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragCurrent by remember { mutableStateOf<Offset?>(null) }
    val activeStrokePoints = remember { mutableStateListOf<NormalizedPoint>() }

    fun imageDisplayRect(): FloatArray {
        val cw = containerSize.width.toFloat().coerceAtLeast(1f)
        val ch = containerSize.height.toFloat().coerceAtLeast(1f)
        val bw = bitmap.width.toFloat().coerceAtLeast(1f)
        val bh = bitmap.height.toFloat().coerceAtLeast(1f)
        val scale = minOf(cw / bw, ch / bh)
        val dispW = bw * scale
        val dispH = bh * scale
        val offsetX = (cw - dispW) / 2f
        val offsetY = (ch - dispH) / 2f
        return floatArrayOf(offsetX, offsetY, dispW, dispH)
    }

    fun toNormalized(offset: Offset): NormalizedPoint {
        val r = imageDisplayRect()
        val nx = ((offset.x - r[0]) / r[2]).coerceIn(0f, 1f)
        val ny = ((offset.y - r[1]) / r[3]).coerceIn(0f, 1f)
        return NormalizedPoint(nx, ny)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(state.activeTool, state.showPreviewRepaired, containerSize) {
                if (state.showPreviewRepaired) return@pointerInput
                detectDragGestures(
                    onDragStart = { offset ->
                        if (state.activeTool == MaskTool.RECT) {
                            dragStart = offset
                            dragCurrent = offset
                        } else {
                            activeStrokePoints.clear()
                            activeStrokePoints.add(toNormalized(offset))
                        }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        if (state.activeTool == MaskTool.RECT) {
                            dragCurrent = change.position
                        } else {
                            activeStrokePoints.add(toNormalized(change.position))
                        }
                    },
                    onDragEnd = {
                        if (state.activeTool == MaskTool.RECT) {
                            val s = dragStart
                            val e = dragCurrent
                            if (s != null && e != null) {
                                val p1 = toNormalized(s)
                                val p2 = toNormalized(e)
                                onRectFinished(p1.x, p1.y, p2.x, p2.y)
                            }
                            dragStart = null
                            dragCurrent = null
                        } else {
                            if (activeStrokePoints.isNotEmpty()) {
                                onStrokeFinished(activeStrokePoints.toList())
                            }
                            activeStrokePoints.clear()
                        }
                    },
                    onDragCancel = {
                        dragStart = null
                        dragCurrent = null
                        activeStrokePoints.clear()
                    }
                )
            }
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "编辑画布",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )

        if (!state.showPreviewRepaired && containerSize.width > 0 && containerSize.height > 0) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val r = imageDisplayRect()
                val ox = r[0]
                val oy = r[1]
                val dw = r[2]
                val dh = r[3]
                val minDim = minOf(dw, dh)

                for (rect in state.maskSpec.rects) {
                    val left = ox + rect.left * dw
                    val top = oy + rect.top * dh
                    val w = (rect.right - rect.left) * dw
                    val h = (rect.bottom - rect.top) * dh
                    drawRect(color = MaskOverlayRed, topLeft = Offset(left, top), size = Size(w, h))
                    drawRect(
                        color = MaskStrokeRed,
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }

                val s = dragStart
                val e = dragCurrent
                if (s != null && e != null) {
                    val left = minOf(s.x, e.x).coerceIn(ox, ox + dw)
                    val top = minOf(s.y, e.y).coerceIn(oy, oy + dh)
                    val right = maxOf(s.x, e.x).coerceIn(ox, ox + dw)
                    val bottom = maxOf(s.y, e.y).coerceIn(oy, oy + dh)
                    drawRect(
                        color = MaskOverlayRed,
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top)
                    )
                    drawRect(
                        color = AccentCyan,
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }

                for (stroke in state.maskSpec.strokes) {
                    if (stroke.points.isEmpty()) continue
                    val strokePx = (stroke.strokeWidthFraction * minDim).coerceAtLeast(6f)
                    if (stroke.points.size == 1) {
                        val p = stroke.points.first()
                        drawCircle(
                            color = MaskOverlayRed,
                            radius = strokePx / 2f,
                            center = Offset(ox + p.x * dw, oy + p.y * dh)
                        )
                    } else {
                        val path = Path().apply {
                            val first = stroke.points.first()
                            moveTo(ox + first.x * dw, oy + first.y * dh)
                            for (i in 1 until stroke.points.size) {
                                val pt = stroke.points[i]
                                lineTo(ox + pt.x * dw, oy + pt.y * dh)
                            }
                        }
                        drawPath(
                            path = path,
                            color = MaskOverlayRed,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }
                }

                if (activeStrokePoints.size > 1) {
                    val strokePx = (state.brushWidthFraction * minDim).coerceAtLeast(6f)
                    val path = Path().apply {
                        val first = activeStrokePoints.first()
                        moveTo(ox + first.x * dw, oy + first.y * dh)
                        for (i in 1 until activeStrokePoints.size) {
                            val pt = activeStrokePoints[i]
                            lineTo(ox + pt.x * dw, oy + pt.y * dh)
                        }
                    }
                    drawPath(
                        path = path,
                        color = MaskOverlayRed,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) AccentCyan.copy(alpha = 0.16f) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected) AccentCyan else TextSecondary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            color = if (selected) AccentCyan else TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun ExportFormatDialog(
    supportedFormats: List<ExportFormat>,
    selectedFormat: ExportFormat,
    onSelectFormat: (ExportFormat) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        title = { Text("选择导出格式", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                supportedFormats.forEach { format ->
                    val isSelected = format == selectedFormat
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) AccentCyan.copy(alpha = 0.16f) else SurfaceElevated)
                            .border(
                                width = 1.dp,
                                color = if (isSelected) AccentCyan else Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { onSelectFormat(format) }
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(format.label, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            val hint = when (format) {
                                ExportFormat.VIVO_DUAL_LIVE -> "保存同名 JPG+MP4 至相机相册并保留 vivo 实况标识，iQOO/vivo 原生相册长按直接播放"
                                ExportFormat.LIVE_PHOTO_JPG -> "合并为单文件 Motion Photo (含 GCamera/VCamera XMP)，适合跨品牌与小红书发布"
                                ExportFormat.GIF -> "无限循环动图，适合微信表情/社交分享"
                                ExportFormat.MP4 -> "高画质 H.264 视频并保留原声"
                            }
                            Text(hint, color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
                        }
                        if (isSelected) {
                            Spacer(Modifier.width(8.dp))
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = AccentCyan)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF082F49))
            ) {
                Text("开始去水印", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = TextSecondary) }
        }
    )
}

@Composable
private fun ProcessingDialog(progress: ProcessingProgress) {
    AlertDialog(
        onDismissRequest = {},
        containerColor = SurfaceDark,
        title = { Text("正在本地处理中", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(progress.stage, color = TextSecondary, fontSize = 14.sp)
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = AccentCyan,
                    trackColor = SurfaceElevated
                )
                Text(
                    text = "${(progress.fraction * 100).toInt()}%",
                    color = AccentCyan,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun ExportSuccessDialog(
    result: ExportResult,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    val sizeKb = (result.fileSizeBytes / 1024.0)
    val sizeText = if (sizeKb >= 1024) {
        String.format(Locale.US, "%.2f MB", sizeKb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f KB", sizeKb)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        icon = { Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = LiveEmerald, modifier = Modifier.size(40.dp)) },
        title = { Text("已保存到手机相册", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("文件名：${result.displayName}", color = TextPrimary, fontSize = 13.sp)
                Text("格式：${result.format.label} · $sizeText", color = TextSecondary, fontSize = 13.sp)
                Text("保存位置：${result.savedPathHint}", color = TextSecondary, fontSize = 12.sp)
            }
        },
        confirmButton = {
            Button(
                onClick = onShare,
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF082F49))
            ) {
                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("立即分享", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("继续编辑", color = TextPrimary)
            }
        }
    )
}
