package com.liveerase.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.GifBox
import androidx.compose.material.icons.rounded.MotionPhotosOn
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liveerase.app.LiveEraseApp
import com.liveerase.app.ui.theme.AccentCyan
import com.liveerase.app.ui.theme.AccentIndigo
import com.liveerase.app.ui.theme.BgDark
import com.liveerase.app.ui.theme.LiveEmerald
import com.liveerase.app.ui.theme.SurfaceDark
import com.liveerase.app.ui.theme.SurfaceElevated
import com.liveerase.app.ui.theme.TextPrimary
import com.liveerase.app.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    isLoading: Boolean,
    onPickMedia: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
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
            FormatBadge("LIVE 实况图", LiveEmerald)
            FormatBadge("GIF 动图", AccentCyan)
            FormatBadge("WebP", AccentIndigo)
            FormatBadge("MP4", Color(0xFFF59E0B))
        }

        // Primary Import Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .clip(RoundedCornerShape(24.dp))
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
                    shape = RoundedCornerShape(24.dp)
                )
                .clickable(enabled = !isLoading) { onPickMedia() }
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isLoading) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = AccentCyan)
                    Spacer(Modifier.height(14.dp))
                    Text("正在解析媒体与帧数据...", color = TextPrimary, fontSize = 15.sp)
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(AccentCyan.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AddPhotoAlternate,
                            contentDescription = "选择媒体",
                            tint = AccentCyan,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = "选择实况图 / 动图 / 短视频",
                        color = TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "自动识别小米/三星/OPPO/vivo/谷歌/小红书实况图",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                }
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
            title = "实况图 (Live Photo) 原格式无损保留",
            description = "自动拆解实况图高清封面与内嵌动态视频，同步逐帧去水印并重新写入双版本 XMP 元数据，导出后相册依然可直接播放实况。"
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
            title = "ROI 局部加速修复引擎",
            description = "内置 OpenCV Telea 与 Navier-Stokes 图像修复算法，仅对水印局部邻域计算，速度提升 10 倍以上。"
        )
        FeatureItemCard(
            icon = Icons.Rounded.Shield,
            iconTint = Color(0xFFF59E0B),
            title = "100% 本地离线处理",
            description = "所有图像与视频修复均在手机本地完成，无需联网、不上传云端，彻底保护你的个人相册隐私。"
        )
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
