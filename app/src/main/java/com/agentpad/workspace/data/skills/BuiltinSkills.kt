package com.agentpad.workspace.data.skills

import android.content.Context
import android.content.res.AssetManager
import java.io.File
import java.io.FileNotFoundException

/**
 * 照抄 RikkaHub 3.2.0：
 * app/src/main/java/me/rerere/rikkahub/data/skills/BuiltinSkills.kt
 *
 * 内置技能：以 `assets/builtin_skills/<name>/` 随 APK 发布，目录结构与用户技能相同（SKILL.md + 附属文件）。
 * 安装/更新后解压到 `filesDir/builtin_skills/`。内置技能只读，与用户技能同名时以用户技能为准。
 *
 * 注意：aapt 默认会忽略以 `.` 开头的文件和以 `_` 开头的目录，不要用这类名称。
 *
 * 当前 assets/builtin_skills 里内置了 63 个技能包（约 6.3 MB / 347 个文件）。
 * 因为体积不小，[extractIfNeeded] 在 AgentApplication.onCreate 里已经用后台线程预热过一次，
 * SkillManager 侧另有懒加载兜底，两处都靠 `.version` 戳保证幂等。
 *
 * 与用户技能同名时以用户技能为准（见文件末尾的 [mergeWithBuiltinSkills]）。
 */
internal object BuiltinSkills {
    private const val ASSETS_ROOT = "builtin_skills"
    private const val VERSION_FILE = ".version"

    /**
     * 当 App 安装/更新时间变化时，将 assets 中的内置技能完整解压到 [targetDir]，替换旧内容。
     * 用 lastUpdateTime 而非 versionCode 判断，保证开发时每次重新安装都会刷新。
     */
    fun extractIfNeeded(context: Context, targetDir: File) {
        val stamp = context.packageManager
            .getPackageInfo(context.packageName, 0)
            .lastUpdateTime
            .toString()
        val versionFile = targetDir.resolve(VERSION_FILE)
        if (versionFile.exists() && versionFile.readText() == stamp) return

        // 先完整解压到临时目录再替换，避免中途失败留下半套文件
        val staging = targetDir.resolveSibling(".${targetDir.name}.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        val assets = context.assets
        assets.list(ASSETS_ROOT).orEmpty().forEach { name ->
            assets.copyTree("$ASSETS_ROOT/$name", staging.resolve(name))
        }
        staging.resolve(VERSION_FILE).writeText(stamp)

        targetDir.deleteRecursively()
        if (!staging.renameTo(targetDir)) {
            staging.deleteRecursively()
            error("Failed to move builtin skills into ${targetDir.absolutePath}")
        }
    }

    // ── manifest 索引（2026-12-06 摄自 Melon Code 1.0.6 的 assets/内置技能结构） ──
    //
    // 参考实现里每个内置技能在 manifest.json 中都有一条元数据：
    //   id / name / description / assetPath / hasScripts / hasReferences / hasAssets
    // 作用有两个：① 技能列表即使 SKILL.md 解析失败也能拿到描述；② 打包完整性可校验。
    // 这里只取只读的子集，不引入 zip 分发（本工程的技能直接以目录形式随 assets 打包）。

    /** manifest.json 里的一条内置技能元数据。 */
    data class ManifestEntry(
        val id: String,
        val name: String,
        val description: String,
        val hasScripts: Boolean,
        val hasReferences: Boolean,
        /** 分区名（办公与文档 / 逆向工程 / 渗透与红队 …），来自 manifest.json。 */
        val category: String,
        /**
         * 常驻技能：每一轮都必须注入（pojia / x-ops 这类总控）。
         * 靠关键词打分的自动路由命中率太低，总控技能必须“永远在场”，
         * 否则模型根本不知道有这套规则，也就永远不会调用与遵循。
         */
        val alwaysOn: Boolean,
    )

    fun readManifest(context: Context): List<ManifestEntry> = runCatching {
        val raw = context.assets.open("$ASSETS_ROOT/manifest.json")
            .bufferedReader().use { it.readText() }
        val arr = org.json.JSONObject(raw).optJSONArray("skills") ?: return@runCatching emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name")
            if (name.isBlank()) return@mapNotNull null
            ManifestEntry(
                id = o.optString("id", name),
                name = name,
                description = o.optString("description"),
                hasScripts = o.optBoolean("hasScripts", false),
                hasReferences = o.optBoolean("hasReferences", false),
                category = o.optString("category", "其他"),
                alwaysOn = o.optBoolean("alwaysOn", false),
            )
        }
    }.getOrDefault(emptyList())

    /**
     * 校验解压结果：manifest 里声明了、但磁盘上没有对应目录的技能名。
     * 返回空表示完整。调用方只记日志，不阻断启动。
     */
    fun missingSkills(context: Context, targetDir: File): List<String> =
        readManifest(context).map { it.name }.filter { !targetDir.resolve(it).isDirectory }

    private fun AssetManager.copyTree(assetPath: String, target: File) {
        val children = list(assetPath).orEmpty()
        if (children.isNotEmpty()) {
            target.mkdirs()
            children.forEach { copyTree("$assetPath/$it", target.resolve(it)) }
            return
        }
        // AssetManager 无法区分文件和空目录：list 为空时先按文件打开，打不开则视为空目录
        try {
            open(assetPath).use { input ->
                target.parentFile?.mkdirs()
                target.outputStream().use { input.copyTo(it) }
            }
        } catch (_: FileNotFoundException) {
            target.mkdirs()
            return
        }
        // assets 不保留可执行位，带 shebang 的脚本需要手动恢复
        if (target.startsWithShebang()) {
            target.setExecutable(true, false)
        }
    }

    private fun File.startsWithShebang(): Boolean = inputStream().use { input ->
        input.read() == '#'.code && input.read() == '!'.code
    }
}

/**
 * 合并用户技能与内置技能，用户技能在前；与用户技能同名的内置技能会被隐藏。
 */
internal fun mergeWithBuiltinSkills(
    local: List<SkillMetadata>,
    builtin: List<SkillMetadata>,
): List<SkillMetadata> {
    val localNames = local.mapTo(HashSet()) { it.name }
    return local + builtin.filter { it.name !in localNames }
}
