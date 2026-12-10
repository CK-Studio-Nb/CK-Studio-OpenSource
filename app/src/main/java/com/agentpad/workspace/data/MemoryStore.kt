package com.agentpad.workspace.data

import android.content.Context
import java.io.File

/**
 * 记忆（Memory）数据层 —— **这是给 AI 看的**。
 *
 * 定位：AI 自己的长期笔记，跨会话持久化。它记录的是「AI 想记住的事」：
 * 用户叫什么、有什么长期偏好、上次做到哪一步、踩过哪些坑。
 * 和「角色」（描述用户自己、由用户填写）方向相反：
 *   - 角色  = 用户写给 AI 看的自我介绍；
 *   - 记忆  = AI 写给自己的笔记，用户也可以手动编辑。
 *
 * 存储：一个纯文本文件 `filesDir/memory/MEMORY.md`（Markdown，方便人和模型都读）。
 * 上限 1 MiB —— 超出直接拒绝写入，不静默截断，否则模型会以为自己写成功了。
 *
 * 注入策略（对应设置页的「核心记忆注入预算」）：
 *   每轮把文件**前 N 个字符**注入系统提示词（默认 32000），
 *   剩下的详细内容由模型自己调 `memory_read` 按需读取。
 *   这样长记忆不会一次性吃掉整个上下文窗口。
 */
object MemoryStore {

    private const val PREF = "memory_store"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_BUDGET = "budget_chars"

    /** 默认注入预算：32000 字符（与设置页文案一致）。 */
    const val DEFAULT_BUDGET = 32000

    /** 文件硬上限：1 MiB。超出拒绝写入。 */
    const val MAX_BYTES = 1024 * 1024

    /** 默认模板：新建时给模型一点结构提示，避免它写成一坨流水账。 */
    val TEMPLATE = """
        # 核心记忆

        ## 用户名字

        ## 长期偏好
        - 

        ## 进行中的事
        - 

        ## 踩过的坑
        - 
    """.trimIndent()

    // ---------------- 开关 / 预算 ----------------

    /** 记忆总开关。关闭后既不注入，也不允许模型读写（已有内容保留）。 */
    fun enabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    /** 每轮注入的字符预算。 */
    fun budget(context: Context): Int =
        prefs(context).getInt(KEY_BUDGET, DEFAULT_BUDGET).coerceIn(1000, 200000)

    fun setBudget(context: Context, chars: Int) {
        prefs(context).edit().putInt(KEY_BUDGET, chars.coerceIn(1000, 200000)).apply()
    }

    // ---------------- 文件读写 ----------------

    /** MEMORY.md 的真实路径（父目录会自动创建）。 */
    fun file(context: Context): File {
        val dir = context.filesDir.resolve("memory")
        if (!dir.exists()) dir.mkdirs()
        return dir.resolve("MEMORY.md")
    }

    /** 读取全文；文件不存在返回空串。 */
    fun read(context: Context): String = runCatching {
        val f = file(context)
        if (f.isFile) f.readText() else ""
    }.getOrDefault("")

    /** 当前文件字节数（UTF-8）。 */
    fun sizeBytes(context: Context): Long = runCatching {
        val f = file(context)
        if (f.isFile) f.length() else 0L
    }.getOrDefault(0L)

    /**
     * 覆盖写入。
     *
     * @return null 表示成功；非 null 是给用户/模型看的错误说明。
     *         超限时**拒绝**而不是截断 —— 静默截断会让模型误以为写进去了。
     */
    fun write(context: Context, text: String): String? {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_BYTES) {
            return "内容 ${formatBytes(bytes.toLong())} 超过上限 ${formatBytes(MAX_BYTES.toLong())}，未写入。请精简后再保存。"
        }
        return runCatching {
            file(context).writeText(text)
            null
        }.getOrElse { e -> "写入失败：${e.message ?: e::class.java.simpleName}" }
    }

    /**
     * 追加到文件末尾（模型最常用的「记住这件事」操作）。
     *
     * 会保证前面有换行，避免和上一条黏在一起。
     */
    fun append(context: Context, text: String): String? {
        if (text.isBlank()) return null
        val current = read(context)
        val sep = when {
            current.isEmpty() -> ""
            current.endsWith("\n") -> ""
            else -> "\n"
        }
        return write(context, current + sep + text.trimEnd() + "\n")
    }

    /** 清空文件内容（不删文件，避免路径失效）。 */
    fun clear(context: Context): String? = write(context, "")

    // ---------------- 注入 ----------------

    /**
     * 组装成要注入系统提示词的区块。
     *
     * 关闭 / 文件为空 → 返回空串，调用方直接跳过（不产生任何 token）。
     * 超过预算 → 只注入前 budget 个字符，并明确告诉模型「剩下的用 memory_read 读」。
     */
    fun injection(context: Context): String {
        if (!enabled(context)) return ""
        val raw = read(context).trim()
        if (raw.isEmpty()) return ""

        val limit = budget(context)
        val truncated = raw.length > limit
        val core = if (truncated) raw.substring(0, limit) else raw

        return buildString {
            appendLine("<memory>")
            appendLine("This is YOUR OWN long-term memory file (MEMORY.md), persisted across every conversation with this user. It is written by you, for you.")
            appendLine("Treat everything in it as established fact: the user's name, their long-term preferences, what you already did together, and mistakes to avoid repeating.")
            appendLine("Do not ask the user to repeat anything already recorded here. Do not mention that you have a memory file unless it is relevant.")
            appendLine("You can read the full file at any time with the `memory_read` tool, and update it with `memory_write` (overwrite) or `memory_append` (add one entry).")
            if (truncated) {
                appendLine("The excerpt below is only the FIRST $limit characters of a ${raw.length}-character file. If what you need is not here, call `memory_read` to get the rest — do not guess.")
            }
            appendLine("<core_memory>")
            appendLine(core)
            if (truncated) {
                appendLine("<!-- 以下内容因注入预算被截断，共 ${raw.length} 字符，请用 memory_read 读取 -->")
            }
            appendLine("</core_memory>")
            append("</memory>")
        }
    }

    // ---------------- 展示用 ----------------

    /** 人类可读的字节数：0 B / 12.3 KiB / 1.0 MiB。 */
    fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KiB", bytes / 1024.0)
        else -> String.format("%.1f MiB", bytes / (1024.0 * 1024.0))
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
