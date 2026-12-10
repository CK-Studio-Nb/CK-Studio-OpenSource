package com.agentpad.workspace

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.launch
import java.io.File

/** Owns attachment picking for ChatActivity. The preview strip is Compose
 *  (AgentComposer chips); this class only holds the selection and feeds it back
 *  through [onChanged]. */
class ChatAttachment(private val activity: Activity) {
    data class Item(val uri: Uri, val name: String, val image: Boolean, val size: Long = 0L)
    private val items = mutableListOf<Item>()
    private val selectedUris = mutableListOf<Uri>()
    /** uri → 已落盘路径。同一轮发送只拷贝一次，clear() 时清空。 */
    private val staged = mutableMapOf<Uri, String>()
    private var imageRequest: ((List<Item>) -> Unit)? = null
    private var fileRequest: ((List<Item>) -> Unit)? = null

    /** Fired whenever the selection changes so the Compose composer can mirror it. */
    var onChanged: (() -> Unit)? = null

    /** Drop one attachment (Compose strip chip)。staged 一起清掉，重新添加才会重新落盘。 */
    fun remove(item: Item) {
        items.removeAll { it.uri == item.uri }
        staged.remove(item.uri)
        onChanged?.invoke()
    }

    fun setCallbacks(onImages: (List<Item>) -> Unit, onFiles: (List<Item>) -> Unit) {
        imageRequest = onImages; fileRequest = onFiles
    }

    fun showSheet() {
        val p = com.agentpad.workspace.ui.ThemeStore.palette.value
        val dialog = android.app.Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBackground(p.surface, p.line, topOnly = true)
            setPadding(dp(30), dp(18), dp(30), dp(24))
        }
        sheet.addView(
            View(activity).apply { background = activity.getDrawable(R.drawable.bg_reasoning_handle) },
            LinearLayout.LayoutParams(dp(54), dp(6)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(28) },
        )
        sheet.addView(
            TextView(activity).apply {
                text = "添加附件"
                textSize = 20f
                setTextColor(p.ink.toArgb())
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(0, 0, 0, dp(18))
            },
        )
        fun option(text: String, click: () -> Unit) = TextView(activity).apply {
            this.text = text
            textSize = 16f
            setTextColor(p.inkSoft.toArgb())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            background = optionBackground(p.surface, p.line)
            setOnClickListener { dialog.dismiss(); click() }
        }
        sheet.addView(option("▧  选择图片（可多选）") { pickImagesInternal() }, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(10) })
        sheet.addView(option("＋  选择文件（可多选）") { pick(false) }, LinearLayout.LayoutParams(-1, dp(52)))
        dialog.setContentView(sheet)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.show()
        dialog.window?.setLayout(-1, (activity.resources.displayMetrics.heightPixels * .42f).toInt())
    }

    /** 跟主题走的面板底：亮色/暗色都不糊。 */
    private fun sheetBackground(fill: androidx.compose.ui.graphics.Color, line: androidx.compose.ui.graphics.Color, topOnly: Boolean): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(fill.toArgb())
            if (topOnly) cornerRadii = floatArrayOf(dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), 0f, 0f, 0f, 0f)
            else cornerRadius = dp(20).toFloat()
            setStroke(dp(1).coerceAtLeast(1), line.toArgb())
        }

    /** 面板内的可点选项底。 */
    private fun optionBackground(fill: androidx.compose.ui.graphics.Color, line: androidx.compose.ui.graphics.Color): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(fill.toArgb())
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1).coerceAtLeast(1), line.toArgb())
        }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) return
        val image = requestCode == IMAGE_REQUEST
        val selected = mutableListOf<Item>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) selected += item(clip.getItemAt(i).uri, image) } ?: data.data?.let { selected += item(it, image) }
        selected.forEach { if (items.none { old -> old.uri == it.uri }) items += it }
        onChanged?.invoke(); if (image) imageRequest?.invoke(selected) else fileRequest?.invoke(selected)
    }

    fun current(): List<Item> = items.toList()

    /** Builds OpenAI-compatible content. Files are copied into the session workspace. */
    fun buildContent(workspace: File, prompt: String): org.json.JSONArray {
        val content = org.json.JSONArray()
        val textParts = buildString {
            append(prompt)
            items.filter { !it.image }.forEach { item ->
                append("\n[附件] ${item.name}")
                append("\n路径：${stageToWorkspace(item, workspace)}")
                if (item.size > 0) append("\n大小：${item.size} 字节")
            }
            items.filter { it.image }.forEach { item ->
                append("\n[图片] ${item.name}")
                append("\n路径：${stageToWorkspace(item, workspace)}")
            }
        }
        content.put(org.json.JSONObject().put("type", "text").put("text", textParts))
        items.filter { it.image }.forEach { item ->
            val bytes = runCatching {
                activity.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
            }.getOrNull() ?: return@forEach
            if (bytes.isEmpty()) return@forEach
            val mime = activity.contentResolver.getType(item.uri) ?: "image/jpeg"
            content.put(
                org.json.JSONObject().put("type", "image_url").put(
                    "image_url",
                    org.json.JSONObject().put("url", "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"),
                ),
            )
        }
        return content
    }

    /**
     * 附件复制到会话工作区。返回落盘绝对路径。
     *
     * 修掉的三处：
     *  1. 同名文件互相覆盖 → 重名自动加 -1/-2 后缀
     *  2. 目标已存在时重复读整份文件 → 直接复用
     *  3. 一次发送里同一附件被 buildContent 和 persistAll 各拷一遍 → 用 staged 缓存命中
     */
    private fun stageToWorkspace(item: Item, workspace: File): String {
        staged[item.uri]?.let { cached ->
            if (File(cached).isFile) return cached
        }
        val dir = File(workspace, "attachments").apply { mkdirs() }
        val out = uniqueFile(dir, item.name)
        runCatching {
            activity.contentResolver.openInputStream(item.uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        staged[item.uri] = out.absolutePath
        return out.absolutePath
    }

    /** 目录内不重名的落点：a.pdf → a.pdf / a-1.pdf / a-2.pdf。 */
    private fun uniqueFile(dir: File, rawName: String): File {
        val safe = rawName.replace(Regex("[/\\\\]"), "_").ifBlank { "attachment" }
        val base = safe.substringBeforeLast('.', safe)
        val ext = safe.substringAfterLast('.', "")
        val suffix = if (ext.isEmpty()) "" else ".$ext"
        var candidate = File(dir, safe)
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base-$n$suffix")
            n++
        }
        return candidate
    }

    fun clear() {
        items.clear()
        staged.clear()
        onChanged?.invoke()
    }

    /** 把所有附件复制进会话工作区，返回 (本地路径, 是否图片) 列表，供消息气泡渲染缩略图/文件卡片。 */
    fun persistAll(workspace: File): List<Pair<String, Boolean>> = items.map { item ->
        stageToWorkspace(item, workspace) to item.image
    }

    /**
     * 内部图片选择装置：扫描系统相册（MediaStore），网格缩略图多选，不依赖系统文件选择器。
     *
     * 修掉的点：
     *  1. Android 13+ 没拿 READ_MEDIA_IMAGES 时 query 返回空 → 之前一律报「相册里没有图片」，
     *     现在先申请权限，拒绝后才提示，并给出「改用系统选择器」的退路。
     *  2. 选中态之前只给 cell 换背景，被缩略图完全盖住看不见 → 改成勾选角标 + 描边。
     *  3. 网格格子之前固定 dp(96) 不随宽度自适应 → 按列宽算方形格。
     */
    fun pickImagesInternal() {
        if (!hasImagePermission()) {
            requestImagePermission()
            return
        }
        openImageGrid()
    }

    private fun hasImagePermission(): Boolean {
        val perm = if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return androidx.core.content.ContextCompat.checkSelfPermission(activity, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun requestImagePermission() {
        if (pendingImagePermission) return
        val perm = if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        pendingImagePermission = true
        androidx.core.app.ActivityCompat.requestPermissions(activity, arrayOf(perm), PERMISSION_REQUEST)
    }

    /** ChatActivity 的 onRequestPermissionsResult 转进来；返回 true 表示已处理。 */
    fun onPermissionResult(requestCode: Int, granted: Boolean): Boolean {
        if (requestCode != PERMISSION_REQUEST) return false
        pendingImagePermission = false
        if (granted) openImageGrid()
        else {
            android.widget.Toast.makeText(activity, "没有相册权限，改用系统选择器", android.widget.Toast.LENGTH_SHORT).show()
            pick(true)
        }
        return true
    }

    private fun openImageGrid() {
        val images = queryImages()
        if (images.isEmpty()) {
            android.widget.Toast.makeText(activity, "相册里没有图片，改用系统选择器", android.widget.Toast.LENGTH_SHORT).show()
            pick(true)
            return
        }
        val p = com.agentpad.workspace.ui.ThemeStore.palette.value
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBackground(p.surface, p.line, topOnly = true)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val header = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(activity).apply {
            text = "选择图片（已选 0 张）"
            textSize = 17f
            setTextColor(p.ink.toArgb())
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val confirm = TextView(activity).apply {
            text = "确定"
            textSize = 15f
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(p.accent.toArgb())
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener {
                val selected = selectedUris.map { uri -> item(uri, true) }
                selected.forEach { if (items.none { old -> old.uri == it.uri }) items += it }
                onChanged?.invoke(); imageRequest?.invoke(selected)
                selectedUris.clear()
                dialog.dismiss()
            }
        }
        header.addView(confirm)
        root.addView(header, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        val screenWidth = activity.resources.displayMetrics.widthPixels
        val cellPx = ((screenWidth - dp(40) - dp(6) * 2) / 3).coerceAtLeast(dp(72))
        val grid = GridView(activity).apply {
            numColumns = 3
            verticalSpacing = dp(6)
            horizontalSpacing = dp(6)
            isClickable = true
            adapter = object : BaseAdapter() {
                override fun getCount() = images.size
                override fun getItem(position: Int) = images[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val cell: android.widget.FrameLayout
                    val holder: ImageView
                    val badge: TextView
                    if (convertView is android.widget.FrameLayout) {
                        cell = convertView
                        holder = cell.getChildAt(0) as ImageView
                        badge = cell.getChildAt(1) as TextView
                    } else {
                        cell = android.widget.FrameLayout(activity)
                        holder = ImageView(activity).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
                            setPadding(dp(2), dp(2), dp(2), dp(2))
                        }
                        badge = TextView(activity).apply {
                            textSize = 12f
                            setTextColor(Color.WHITE)
                            gravity = Gravity.CENTER
                            layoutParams = android.widget.FrameLayout.LayoutParams(dp(22), dp(22)).apply {
                                gravity = Gravity.TOP or Gravity.END
                                setMargins(0, dp(5), dp(5), 0)
                            }
                        }
                        cell.addView(holder)
                        cell.addView(badge)
                        cell.layoutParams = android.widget.AbsListView.LayoutParams(-1, cellPx)
                    }
                    val uri = images[position]
                    holder.setImageResource(android.R.drawable.ic_menu_gallery)
                    holder.setBackgroundColor(p.surfaceAlt.toArgb())
                    holder.tag = uri
                    val selected = selectedUris.contains(uri)
                    cell.background = if (selected) {
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(p.accent.copy(alpha = 0.18f).toArgb())
                            cornerRadius = dp(12).toFloat()
                        }
                    } else null
                    badge.visibility = if (selected) View.VISIBLE else View.GONE
                    badge.text = (selectedUris.indexOf(uri) + 1).toString()
                    badge.background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(p.accent.toArgb())
                    }
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val bitmap = runCatching {
                            if (android.os.Build.VERSION.SDK_INT >= 29) {
                                activity.contentResolver.loadThumbnail(uri, android.util.Size(cellPx * 2, cellPx * 2), null)
                            } else {
                                android.provider.MediaStore.Images.Thumbnails.getThumbnail(
                                    activity.contentResolver, java.lang.Long.parseLong(uri.lastPathSegment ?: "0"),
                                    android.provider.MediaStore.Images.Thumbnails.MINI_KIND, null
                                )
                            }
                        }.getOrNull()
                        if (bitmap != null && holder.tag == uri) {
                            activity.runOnUiThread { holder.setImageBitmap(bitmap) }
                        }
                    }
                    cell.setOnClickListener {
                        if (selectedUris.contains(uri)) selectedUris.remove(uri) else selectedUris.add(uri)
                        title.text = "选择图片（已选 ${selectedUris.size} 张）"
                        notifyDataSetChanged()
                    }
                    return cell
                }
            }
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.setOnDismissListener { selectedUris.clear() }
        dialog.show()
        dialog.window?.setLayout(-1, (activity.resources.displayMetrics.heightPixels * .78f).toInt())
    }

    private fun queryImages(): List<Uri> {
        val result = mutableListOf<Uri>()
        val projection = arrayOf(MediaStore.Images.Media._ID)
        runCatching {
            activity.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, null, null,
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    result += Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                }
            }
        }
        return result
    }

    fun pick(image: Boolean) = activity.startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (image) "image/*" else "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        },
        if (image) IMAGE_REQUEST else FILE_REQUEST,
    )

    private fun item(uri: Uri, image: Boolean): Item {
        val meta = queryMeta(uri)
        return Item(
            uri = uri,
            name = meta.first ?: if (image) "图片" else "附件",
            image = image,
            size = meta.second,
        )
    }

    /** 一次查询拿显示名与字节大小；系统不给大小时按 0 处理，UI 显示「大小未知」。 */
    private fun queryMeta(uri: Uri): Pair<String?, Long> = runCatching {
        activity.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null to 0L
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null
            val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
            name to size
        } ?: (null to 0L)
    }.getOrDefault(null to 0L)


    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    /** 权限结果还在路上时，避免重复弹授权框。 */
    private var pendingImagePermission = false

    companion object {
        const val IMAGE_REQUEST = 8201
        const val FILE_REQUEST = 8202
        const val PERMISSION_REQUEST = 8203
    }
}