// 移植自 RikkaHub 3.1.1 (AGPL-3.0-only):
//   ui/components/ai/AttachmentChips.kt
//   ui/modifier/Shimmer.kt
//   ui/components/ui/ImagePreviewDialog.kt
//
// 适配点：RikkaHub 用 coil3 + HugeIcons + Koin + ZoomablePager。
// 本项目无这些依赖，改为：原生 Bitmap 解码缩略图、Material Icons、
// 手写双指缩放 Pager。视觉规格（圆角/尺寸/间距/颜色角色）保持一致。

package com.agentpad.workspace.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.agentpad.workspace.ChatAttachment
import kotlin.math.sqrt

// ─────────────────────────────────────────────────────────────
// 1. 缩略图加载（替代 coil3 AsyncImage）
// ─────────────────────────────────────────────────────────────

/**
 * 从 Uri 解码小尺寸 Bitmap。用 inSampleSize 抽采样，避免整张大图进内存。
 * RikkaHub 用 coil3 自动做这件事，这里手写等价逻辑。
 */
@Composable
internal fun rememberUriThumbnail(uri: Uri, targetPx: Int = 128): Bitmap? {
    val context = LocalContext.current
    val bmp by produceState<Bitmap?>(initialValue = null, uri, targetPx) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val cr = context.contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > targetPx * 2) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }.getOrNull()
        }
    }
    return bmp
}

/** 字节数转人类可读大小。0 或负数返回空串，由调用方决定占位文案。 */
fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
    return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
}

// ─────────────────────────────────────────────────────────────
// 2. 附件芯片行（移植 AttachmentChips.kt）
// ─────────────────────────────────────────────────────────────

/** 附件瓦片统一边长：图片缩略图与文件卡片同高，横排不错位。 */
internal val AttachmentTile = 72.dp

/**
 * 附件预览行（输入框上方）。图片 → 缩略图瓦片，文件 → 文件卡片。
 *
 * 文件不再用「表情包 + 文件名」，改为参考图的卡片形态：
 * 左侧图标块 + 右侧文件名 / 大小两行。
 */
@Composable
fun AttachmentChipRow(
    attachments: List<Pair<ChatAttachment.Item, String>>,
    onRemove: (Int) -> Unit,
    onPreview: (Int) -> Unit = {},
    tile: androidx.compose.ui.unit.Dp = AttachmentTile,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 2.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        attachments.forEachIndexed { index, (item, name) ->
            if (item.image) {
                ImageAttachmentCard(
                    uri = item.uri,
                    tile = tile,
                    onRemove = { onRemove(index) },
                    onPreview = { onPreview(index) },
                )
            } else {
                AttachmentFileCard(
                    name = name.ifBlank { item.name.ifBlank { "附件" } },
                    size = item.size,
                    tileHeight = tile,
                    onRemove = { onRemove(index) },
                )
            }
        }
    }
}

/**
 * 文件卡片：参考图样式。
 *
 * 外层圆角 20dp + 1dp 淡描边，内层左侧 44dp 图标块（按扩展名取色），
 * 右侧两行：文件名（单行省略）/ 大小。
 * 右上角移除钮只在 [onRemove] 非空时出现（消息气泡里不需要）。
 */
@Composable
fun AttachmentFileCard(
    name: String,
    size: Long,
    modifier: Modifier = Modifier,
    tileHeight: androidx.compose.ui.unit.Dp = AttachmentTile,
    maxWidth: androidx.compose.ui.unit.Dp = 208.dp,
    onRemove: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val style = fileStyleOf(name)
    Surface(
        modifier = modifier
            .height(tileHeight)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
        shape = RoundedCornerShape(20.dp),
        color = AColors.Surface,
        border = BorderStroke(1.dp, AColors.Line.copy(alpha = 0.45f)),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = maxWidth)
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AttachmentLeadingIcon(style.icon, style.tint, size = 44.dp, iconSize = 22.dp, corner = 14.dp)
            Column(Modifier.widthIn(min = 56.dp, max = 148.dp)) {
                Text(
                    text = name.ifBlank { "附件" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 13.sp,
                    color = ChatBody,
                )
                Text(
                    text = formatFileSize(size).ifBlank { "大小未知" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 11.sp,
                    color = AColors.Muted,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (onRemove != null) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { onRemove() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = "移除",
                        tint = AColors.Muted,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

/** 图片附件卡片：直接显示缩略图（72dp 方图，与文件卡片同高），右上角悬浮移除钮。 */
@Composable
private fun ImageAttachmentCard(
    uri: Uri,
    onRemove: () -> Unit,
    onPreview: () -> Unit,
    tile: androidx.compose.ui.unit.Dp = AttachmentTile,
) {
    val bmp = rememberUriThumbnail(uri, targetPx = 256)
    Box(
        modifier = Modifier
            .size(tile)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPreview),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(12.dp),
            color = AColors.SurfaceAlt,
            border = BorderStroke(1.dp, AColors.Line.copy(alpha = 0.35f)),
        ) {
            val image = bmp
            if (image != null) {
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Outlined.Image,
                        contentDescription = null,
                        tint = AColors.Faint,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(3.dp)
                .clip(CircleShape)
                .size(20.dp)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = "移除",
                tint = Color.White,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

private data class FileStyle(val icon: ImageVector, val tint: Color)

private fun fileStyleOf(name: String): FileStyle {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> FileStyle(Icons.Outlined.Description, Color(0xFFE53935))
        "doc", "docx", "rtf", "odt" -> FileStyle(Icons.Outlined.Description, Color(0xFF1E88E5))
        "xls", "xlsx", "csv", "ods" -> FileStyle(Icons.Outlined.Storage, Color(0xFF2E7D32))
        "ppt", "pptx", "odp" -> FileStyle(Icons.Outlined.PlayCircleOutline, Color(0xFFEF6C00))
        "txt", "md", "log", "ini", "conf" -> FileStyle(Icons.Outlined.Description, Color(0xFF546E7A))
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "svg" ->
            FileStyle(Icons.Outlined.Image, Color(0xFF43A047))
        "mp3", "wav", "flac", "aac", "ogg", "m4a", "opus" ->
            FileStyle(Icons.Outlined.AudioFile, Color(0xFF8E24AA))
        "mp4", "mkv", "avi", "mov", "webm", "flv", "m4v" ->
            FileStyle(Icons.Outlined.VideoFile, Color(0xFFF4511E))
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz" ->
            FileStyle(Icons.Outlined.Archive, Color(0xFFF9A825))
        "kt", "java", "py", "js", "ts", "c", "cpp", "h", "go", "rs", "sh",
        "json", "xml", "html", "css", "yml", "yaml", "gradle", "toml" ->
            FileStyle(Icons.Outlined.Code, Color(0xFF00897B))
        "apk", "aab", "jar", "dex", "so" -> FileStyle(Icons.Outlined.Android, Color(0xFF3DDC84))
        "ttf", "otf", "woff", "woff2" -> FileStyle(Icons.Outlined.Language, Color(0xFF6D4C41))
        "epub", "mobi", "azw3" -> FileStyle(Icons.Outlined.Lightbulb, Color(0xFF00838F))
        "db", "sqlite", "sql" -> FileStyle(Icons.Outlined.Storage, Color(0xFF5E35B1))
        else -> FileStyle(Icons.Outlined.InsertDriveFile, Color(0xFF78909C))
    }
}

@Composable
private fun AttachmentLeadingIcon(
    icon: ImageVector,
    tint: Color = AColors.Muted,
    size: androidx.compose.ui.unit.Dp = 44.dp,
    iconSize: androidx.compose.ui.unit.Dp = 22.dp,
    corner: androidx.compose.ui.unit.Dp = 14.dp,
) {
    Surface(
        modifier = Modifier.size(size),
        shape = RoundedCornerShape(corner),
        color = tint.copy(alpha = 0.12f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(iconSize))
        }
    }
}

// ─────────────────────────────────────────────────────────────
// 3. 图片预览（移植 ImagePreviewDialog.kt）
// ─────────────────────────────────────────────────────────────

/**
 * 全屏图片预览。RikkaHub 用 ZoomablePager 实现，这里手写：
 * HorizontalPager 翻页 + detectTransformGestures 双指缩放/拖动。
 * 底部有保存按钮和外部 actions 槽（原版用于「在图上涂鸦」）。
 */
@Composable
fun ImagePreviewDialog(
    images: List<Uri>,
    initialPage: Int = 0,
    actions: @Composable (page: Int) -> Unit = {},
    onDismissRequest: () -> Unit,
) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, images.lastIndex),
    ) { images.size }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                ZoomableImage(images[page])
            }

            // 页码指示（多图时）
            if (images.size > 1) {
                Text(
                    text = "${pagerState.currentPage + 1} / ${images.size}",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = 6.dp),
                )
            }

            // 关闭
            IconButton(
                onClick = onDismissRequest,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(8.dp)
                    .zIndex(1f),
            ) {
                Icon(Icons.Outlined.Close, "关闭", tint = Color.White)
            }

            // 底部操作栏
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(1f)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = { saveUriToGallery(context, images[pagerState.currentPage]) }) {
                    Icon(Icons.Outlined.Download, "保存到相册", tint = Color.White)
                }
                actions(pagerState.currentPage)
            }
        }
    }
}

/** 把预览中的图片写到系统相册（Pictures/AgentPad）。失败弹提示，不静默。 */
private fun saveUriToGallery(context: android.content.Context, uri: Uri) {
    val bmp = runCatching {
        context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
    }.getOrNull()
    if (bmp == null) {
        android.widget.Toast.makeText(context, "图片读取失败", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val name = "IMG_${System.currentTimeMillis()}.png"
    val values = android.content.ContentValues().apply {
        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/png")
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/AgentPad")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }
    val resolver = context.contentResolver
    val target = runCatching { resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) }.getOrNull()
    if (target == null) {
        android.widget.Toast.makeText(context, "无法写入相册", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val ok = runCatching {
        resolver.openOutputStream(target)?.use { out -> bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) } ?: false
    }.getOrDefault(false)
    if (android.os.Build.VERSION.SDK_INT >= 29) {
        runCatching {
            resolver.update(target, android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
        }
    }
    android.widget.Toast.makeText(
        context,
        if (ok) "已保存到相册 Pictures/AgentPad" else "保存失败",
        android.widget.Toast.LENGTH_SHORT,
    ).show()
}

/** 单张图：双指缩放 + 拖动。双击复位。 */
@Composable
private fun ZoomableImage(uri: Uri) {    val bmp = rememberUriThumbnail(uri, targetPx = 2048)
    var scale by remember(uri) { mutableStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val image = bmp
        if (image == null) {
            Text("加载中…", color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp)
            return@Box
        }
        Image(
            bitmap = image.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y,
                )
                .pointerInput(uri) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 5f)
                        // 缩放回 1 时把偏移归零，避免图跑出屏幕
                        offset = if (scale <= 1.01f) Offset.Zero else offset + pan
                    }
                },
        )
    }
}

// ─────────────────────────────────────────────────────────────
// 4. Shimmer 动画（移植 Shimmer.kt，逻辑原样保留）
// ─────────────────────────────────────────────────────────────

/**
 * Shimmer 加载扫光。算法与原版一致：对角线长度决定渐变宽度，
 * DstIn 混合只保留内容覆盖区，斜 20° 线性渐变从左扫到右。
 */
@Composable
fun Modifier.shimmer(
    isLoading: Boolean,
    shimmerColor: Color = AColors.Faint.copy(alpha = 0.55f),
    backgroundColor: Color = AColors.Faint.copy(alpha = 0.12f),
    durationMillis: Int = 1200,
    angle: Float = 20f,
    gradientWidthRatio: Float = 0.5f,
): Modifier {
    if (!isLoading) return this

    var size by remember { mutableStateOf(IntSize.Zero) }
    val transition = rememberInfiniteTransition(label = "ShimmerTransition")
    val translate by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ShimmerTranslate",
    )
    val angleRad = Math.toRadians(angle.toDouble()).toFloat()
    val colors = remember(shimmerColor, backgroundColor) {
        listOf(backgroundColor, shimmerColor, backgroundColor)
    }

    return this
        .onGloballyPositioned { size = it.size }
        .graphicsLayer { alpha = 0.99f }
        .drawWithContent {
            if (size == IntSize.Zero) {
                drawContent()
                return@drawWithContent
            }
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            val diagonal = sqrt(w * w + h * h)
            val gradientWidth = diagonal * gradientWidthRatio
            val totalDistance = diagonal + gradientWidth
            val currentOffset = translate * totalDistance - gradientWidth
            val startX = currentOffset * kotlin.math.cos(angleRad)
            val startY = currentOffset * kotlin.math.sin(angleRad)
            val endX = (currentOffset + gradientWidth) * kotlin.math.cos(angleRad)
            val endY = (currentOffset + gradientWidth) * kotlin.math.sin(angleRad)
            val brush = Brush.linearGradient(
                colors = colors,
                start = Offset(startX, startY),
                end = Offset(endX, endY),
                tileMode = TileMode.Clamp,
            )
            drawContent()
            drawRect(brush = brush, blendMode = BlendMode.DstIn)
        }
}

// ─────────────────────────────────────────────────────────────
// 5. 呼吸圆点（对齐 RikkaHub DotLoading，带相位差）
// ─────────────────────────────────────────────────────────────

/**
 * 三点呼吸。RikkaHub 的 DotLoading.kt 用每点错开 phase 的 infiniteTransition。
 * 这里保留同款节奏：单点 900ms 上下起伏，点间错开 150ms。
 */
@Composable
fun BreathingDots(
    color: Color = ChatMuted,
    dotSize: androidx.compose.ui.unit.Dp = 6.dp,
    count: Int = 3,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "BreathingDots")
    val t by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "BreathingDotsT",
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dotSize / 2),
    ) {
        repeat(count) { i ->
            // 每点错开 1/6 周期
            val phase = ((t + i * 0.1667f) % 1f)
            // 0→1→0 的三角波，映射成 0.35..1.0 的 alpha
            val tri = 1f - kotlin.math.abs(phase * 2f - 1f)
            val alpha = 0.35f + 0.65f * tri
            Box(
                Modifier
                    .size(dotSize)
                    .clip(CircleShape)
                    .graphicsLayer { this.alpha = alpha }
                    .background(color, CircleShape),
            )
        }
    }
}
