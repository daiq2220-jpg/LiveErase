package com.liveerase.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.GifBox
import androidx.compose.material.icons.rounded.MergeType
import androidx.compose.material.icons.rounded.MotionPhotosOn
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liveerase.app.LiveEraseApp
import com.liveerase.app.media.ScannedLivePhotoItem
import com.liveerase.app.ui.theme.AccentCyan
import com.liveerase.app.ui.theme.AccentIndigo
import com.liveerase.app.ui.theme.BgDark
import com.liveerase.app.ui.theme.LiveEmerald
import com.liveerase.app.ui.theme.SurfaceDark
import com.liveerase.app.ui.theme.SurfaceElevated
import com.liveerase.app.ui.theme.TextPrimary
import com.liveerase.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    isLoading: Boolean,
    isScanningLivePhotos: Boolean,
    showLivePhotoPicker: Boolean,
    scannedLivePhotos: List<ScannedLivePhotoItem>,
    onScanLivePhotos: () -> Unit,
    onSelectScannedItem: (ScannedLivePhotoItem) -> Unit,
    onDismissLivePhotoPicker: () -> Unit,
    onPickMedia: () -> Unit,
    onManualPairPick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Text(
                    text = "灵动去印",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
                Text(
                    text = "Live 实况图 & 动图逐帧无痕去水印",
                    fontSize = 14.sp,
                    color = TextSecondary
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (LiveEraseApp.isOpenCvReady) LiveEmerald.copy(alpha = 0.16f) else SurfaceElevated)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (LiveEraseApp.isOpenCvReady) "OpenCV 就绪" else "轻量引擎",
                    color = if (LiveEraseApp.isOpenCvReady) LiveEmerald else TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // Format pills
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            FormatBadge("vivo/iQOO 实况", LiveEmerald)
            FormatBadge("GIF 动图", AccentCyan)
            FormatBadge("WebP", AccentIndigo)
            FormatBadge("MP4", Color(0xFFF59E0B))
        }

        // Dedicated vivo / iQOO / Android Live Photo Album Scanner Card (Recommended for Live Photos!)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF064E3B),
                            Color(0xFF0F3D3E),
                            Color(0xFF0F172A)
                        )
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(listOf(LiveEmerald.copy(alpha = 0.7f), AccentCyan.copy(alpha = 0.4f))),
                    shape = RoundedCornerShape(22.dp)
                )
                .clickable(enabled = !isLoading) { onScanLivePhotos() }
                .padding(20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(LiveEmerald.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MotionPhotosOn,
                        contentDescription = "扫描实况图",
                        tint = LiveEmerald,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "一键扫描手机实况图",
                            color = TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(LiveEmerald)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text("推荐", color = Color(0xFF022C22), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "专为 iQOO / vivo 双文件动态照片及小米/OPPO/三星实况打造，自动配对隐藏视频流",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }

        // General Media Picker Card (GIF / WebP / MP4 / File Picker)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(165.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF172554),
                            Color(0xFF1E1B4B),
                            Color(0xFF0F172A)
                        )
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(listOf(AccentCyan.copy(alpha = 0.6f), AccentIndigo.copy(alpha = 0.4f))),
                    shape = RoundedCornerShape(22.dp)
                )
                .clickable(enabled = !isLoading) { onPickMedia() }
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isLoading) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = AccentCyan)
                    Spacer(Modifier.height(12.dp))
                    Text("正在解析媒体与配对动态帧...", color = TextPrimary, fontSize = 14.sp)
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(AccentCyan.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AddPhotoAlternate,
                            contentDescription = "选择媒体",
                            tint = AccentCyan,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "从相册 / 文件选择 GIF · WebP · 视频 · 实况",
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "选照片时也会自动查找同名伴生 .mp4 实况视频",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Manual Dual-File Pair Fallback Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceDark)
                .clickable(enabled = !isLoading) { onManualPairPick() }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Rounded.MergeType, contentDescription = null, tint = AccentIndigo, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("手动合并「封面照片 + 视频」作为实况图", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text("适用于改过文件名或从微信/电脑传过来的分离实况文件", color = TextSecondary, fontSize = 11.sp)
            }
        }

        // Feature cards
        Text(
            text = "核心能力",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary,
            fontWeight = FontWeight.SemiBold
        )

        FeatureItemCard(
            icon = Icons.Rounded.MotionPhotosOn,
            iconTint = LiveEmerald,
            title = "深度适配 vivo / iQOO 双文件与多品牌实况图",
            description = "自动识别 OriginOS 同名 JPG+MP4 双文件实况并保留 lpex / vivoMediaExtInfo 元数据，导出到系统相机相册依然支持直接长按播放。"
        )
        FeatureItemCard(
            icon = Icons.Rounded.GifBox,
            iconTint = AccentCyan,
            title = "GIF / WebP 动图逐帧修复",
            description = "支持自定义矩形框选与画笔自由涂抹，一键对所有帧批量修复并保留原始帧率，也可互转为 GIF 或 MP4。"
        )
        FeatureItemCard(
            icon = Icons.Rounded.AutoFixHigh,
            iconTint = AccentIndigo,
            title = "PatchMatch 环境纹理自适应 + 智能消字",
            description = "采用多尺度金字塔 PatchMatch 内容识别填充与字迹分离算法，自动克隆周围真实环境纹理与噪点，告别糊成一团的马赛克痕迹。"
        )
        FeatureItemCard(
            icon = Icons.Rounded.Shield,
            iconTint = Color(0xFFF59E0B),
            title = "100% 本地离线处理",
            description = "所有图像与视频修复均在手机本地完成，无需联网、不上传云端，彻底保护你的个人相册隐私。"
        )
    }

    if (showLivePhotoPicker) {
        LivePhotoScannerDialog(
            isScanning = isScanningLivePhotos,
            items = scannedLivePhotos,
            onSelect = onSelectScannedItem,
            onDismiss = onDismissLivePhotoPicker
        )
    }
}

@Composable
private fun LivePhotoScannerDialog(
    isScanning: Boolean,
    items: List<ScannedLivePhotoItem>,
    onSelect: (ScannedLivePhotoItem) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Collections, contentDescription = null, tint = LiveEmerald)
                Spacer(Modifier.width(8.dp))
                Text("本机实况图 (${items.size})", color = TextPrimary, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp, max = 440.dp),
                contentAlignment = Alignment.Center
            ) {
                when {
                    isScanning -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = LiveEmerald)
                            Spacer(Modifier.height(12.dp))
                            Text("正在扫描相册中的双文件与单文件实况图...", color = TextSecondary, fontSize = 13.sp)
                        }
                    }
                    items.isEmpty() -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("未扫描到实况图", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "请确认已授予「照片和视频」全部访问权限，或使用首页的「手动合并封面照片+视频」功能。",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 18.sp
                            )
                        }
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            items(items) { item ->
                                LivePhotoGridCell(item = item, onClick = { onSelect(item) })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = AccentCyan)
            }
        }
    )
}

@Composable
private fun LivePhotoGridCell(
    item: ScannedLivePhotoItem,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var thumb by remember(item.imageUri) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(item.imageUri) {
        thumb = withContext(Dispatchers.IO) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(item.imageUri, Size(240, 240), null)
                } else {
                    context.contentResolver.openInputStream(item.imageUri)?.use { input ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        BitmapFactory.decodeStream(input, null, opts)
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(SurfaceElevated)
            .clickable { onClick() }
    ) {
        val bmp = thumb
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Top-left LIVE badge
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(4.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = 0.68f))
                .padding(horizontal = 5.dp, vertical = 2.dp)
        ) {
            Text(
                text = if (item.isDualFile) "LIVE·双轨" else "LIVE",
                color = LiveEmerald,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Bottom filename snippet
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            Text(
                text = item.displayName,
                color = Color.White,
                fontSize = 9.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun FormatBadge(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.14f))
            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = text, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun FeatureItemCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceDark)
            .padding(16.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(iconTint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(description, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}
