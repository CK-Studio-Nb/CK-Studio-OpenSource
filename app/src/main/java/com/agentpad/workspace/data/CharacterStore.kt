package com.agentpad.workspace.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 角色（角色卡 / Character）数据层。
 *
 * ⚠ 语义要点（很容易搞反，别改错）：
 *   **角色卡描述的是「用户自己」，不是让 AI 去演的人。**
 *   注入时用 `<about_user>` 包裹，并明确告诉模型「这是关于用户的背景知识，
 *   不要采用这个身份、不要用这个人的口吻说话、你仍然是你自己」。
 *   它的作用 = 让 AI 认识我（我是谁、怎么说话、什么处境），而不是让 AI 变成我。
 *
 * 与「自定义提示词」（PromptStore）的区别：
 *   - 自定义提示词 = 一段自由文本，描述「我希望 AI 怎么工作」；
 *   - 角色卡       = 结构化的「我是谁」，字段化便于复用与切换。
 *
 * 与「技能」（SkillStore）的区别：
 *   - 技能靠「激活词」按需开启，一个会话可以叠加多个；
 *   - 角色是**全局单选**，同一时刻只用一份身份卡，选中即对所有会话生效。
 *
 * 与「我的人设」（[Persona]）的关系：
 *   - 角色卡 = 一份可切换的完整身份卡（名字 + 设定 + 风格 + 背景资料）；
 *   - 我的人设 = 全局兜底，任何角色卡都没启用时也生效，主要用来定「怎么称呼我」。
 *   两者同时存在时，名字以角色卡为准，人设里的身份描述会补在后面。
 *
 * 存储：SharedPreferences 里的一个 JSON 数组（与 PromptStore 完全同构，不引数据库）。
 * 除名称外所有字段都可选，用户只填名字也能保存 —— 空字段不产生任何 token。
 */
object CharacterStore {

    private const val PREF = "character_store"
    private const val KEY_CARDS = "cards_v1"
    private const val KEY_ACTIVE = "active_id"
    private const val KEY_PERSONA_NAME = "persona_name"
    private const val KEY_PERSONA_DESC = "persona_desc"

    /**
     * 背景资料条目（对应参考截图里的「世界书」）。
     *
     * [keywords] 为空 = 常驻条目，每轮都注入；
     * 非空 = 只有当 [scanText]（本轮用户输入）里出现其中任一关键词时才注入。
     * 多个关键词用逗号 / 顿号 / 空格分隔，大小写不敏感。
     */
    data class WorldEntry(
        val id: String = UUID.randomUUID().toString(),
        val keywords: String = "",
        val content: String = "",
    )

    /** 一张角色卡。所有文本字段都允许为空。 */
    data class CharacterCard(
        val id: String,
        val name: String,
        /** 我的设定：我是谁、外貌性格经历 —— 卡片列表里显示的就是它。 */
        val description: String = "",
        /** 默认开场白。目前只作为「第一轮该怎么开口」的风格参考，不直接塞进历史。 */
        val firstMessage: String = "",
        /** 备用开场白，随机挑一条用（同样只作为风格参考）。 */
        val altFirstMessages: List<String> = emptyList(),
        /** 高级设置 · 性格与说话风格。 */
        val personality: String = "",
        /** 高级设置 · 故事背景。 */
        val scenario: String = "",
        /** 高级设置 · 示例对话。 */
        val exampleDialogue: String = "",
        /** 提示词 · 系统提示词（角色自带的额外系统指令）。 */
        val systemPrompt: String = "",
        /** 提示词 · 对话后置指令（权重最高的收尾约束）。 */
        val postHistory: String = "",
        /** 作者信息 · 作者备注。 */
        val authorNote: String = "",
        /** 作者信息 · 标签（用于搜索）。 */
        val tags: List<String> = emptyList(),
        val author: String = "",
        val version: String = "",
        /** 背景资料条目。 */
        val worldEntries: List<WorldEntry> = emptyList(),
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        /** 搜索：名称 / 设定 / 标签 任一命中即可。 */
        fun matches(query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return true
            return name.contains(q, ignoreCase = true) ||
                description.contains(q, ignoreCase = true) ||
                tags.any { it.contains(q, ignoreCase = true) }
        }

        /** 列表卡片副标题：优先设定，没有就退回系统提示词/示例对话。 */
        fun brief(): String {
            val src = description.ifBlank { personality }.ifBlank { scenario }
                .ifBlank { exampleDialogue }.ifBlank { systemPrompt }
            return src.replace("\n", " ").trim()
        }
    }

    /** 「我的人设」：用户在故事里的身份与称呼。 */
    data class Persona(val name: String = "", val description: String = "")

    // ---------------- 角色卡读写 ----------------

    fun all(context: Context): List<CharacterCard> {
        val raw = prefs(context).getString(KEY_CARDS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<CharacterCard>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            val id = o.optString("id").ifBlank { newId() }
            // 连名字都没有的脏数据直接跳过，避免列表里出现空卡片
            if (name.isBlank()) continue
            out += CharacterCard(
                id = id,
                name = name,
                description = o.optString("description"),
                firstMessage = o.optString("firstMessage"),
                altFirstMessages = readStringList(o.optJSONArray("altFirstMessages")),
                personality = o.optString("personality"),
                scenario = o.optString("scenario"),
                exampleDialogue = o.optString("exampleDialogue"),
                systemPrompt = o.optString("systemPrompt"),
                postHistory = o.optString("postHistory"),
                authorNote = o.optString("authorNote"),
                tags = readStringList(o.optJSONArray("tags")),
                author = o.optString("author"),
                version = o.optString("version"),
                worldEntries = readWorldEntries(o.optJSONArray("worldEntries")),
                createdAt = o.optLong("createdAt", 0L),
            )
        }
        return out
    }

    fun saveAll(context: Context, list: List<CharacterCard>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("description", c.description)
                    .put("firstMessage", c.firstMessage)
                    .put("altFirstMessages", JSONArray().apply { c.altFirstMessages.forEach { put(it) } })
                    .put("personality", c.personality)
                    .put("scenario", c.scenario)
                    .put("exampleDialogue", c.exampleDialogue)
                    .put("systemPrompt", c.systemPrompt)
                    .put("postHistory", c.postHistory)
                    .put("authorNote", c.authorNote)
                    .put("tags", JSONArray().apply { c.tags.forEach { put(it) } })
                    .put("author", c.author)
                    .put("version", c.version)
                    .put(
                        "worldEntries",
                        JSONArray().apply {
                            c.worldEntries.forEach { e ->
                                put(
                                    JSONObject()
                                        .put("id", e.id)
                                        .put("keywords", e.keywords)
                                        .put("content", e.content)
                                )
                            }
                        }
                    )
                    .put("createdAt", c.createdAt)
            )
        }
        prefs(context).edit().putString(KEY_CARDS, arr.toString()).apply()
    }

    fun find(context: Context, id: String): CharacterCard? =
        all(context).firstOrNull { it.id == id }

    /** 新增或更新（按 id 匹配）。 */
    fun upsert(context: Context, card: CharacterCard) {
        val list = all(context).toMutableList()
        val idx = list.indexOfFirst { it.id == card.id }
        if (idx >= 0) list[idx] = card else list += card
        saveAll(context, list)
    }

    fun delete(context: Context, id: String) {
        saveAll(context, all(context).filterNot { it.id == id })
        // 删掉的正是当前启用的那份身份 → 顺手清掉启用态，否则下次取不到卡会静默失效
        if (activeId(context) == id) setActive(context, "")
    }

    fun newId(): String = UUID.randomUUID().toString()

    // ---------------- 当前启用的角色 ----------------

    /** 当前启用角色的 id；空串 = 没有启用任何角色。 */
    fun activeId(context: Context): String = prefs(context).getString(KEY_ACTIVE, "").orEmpty()

    /** 切换启用角色；传空串表示停用。id 不存在时也当成停用处理。 */
    fun setActive(context: Context, id: String) {
        val exists = id.isNotBlank() && all(context).any { it.id == id }
        prefs(context).edit().putString(KEY_ACTIVE, if (exists) id else "").apply()
    }

    fun active(context: Context): CharacterCard? {
        val id = activeId(context)
        if (id.isBlank()) return null
        return all(context).firstOrNull { it.id == id }
    }

    // ---------------- 我的人设 ----------------

    fun persona(context: Context): Persona {
        val p = prefs(context)
        return Persona(
            name = p.getString(KEY_PERSONA_NAME, "").orEmpty(),
            description = p.getString(KEY_PERSONA_DESC, "").orEmpty(),
        )
    }

    fun setPersona(context: Context, persona: Persona) {
        prefs(context).edit()
            .putString(KEY_PERSONA_NAME, persona.name)
            .putString(KEY_PERSONA_DESC, persona.description)
            .apply()
    }

    // ---------------- 组装成系统提示词区块 ----------------

    /**
     * 当前身份卡 + 我的人设 + 命中的背景资料，拼成一段可直接追加到系统提示词末尾的文本。
     *
     * @param scanText 用来匹配背景资料关键词的文本，调用方传「本轮用户输入」即可。
     *                 传空串时只有常驻条目（keywords 为空）会注入。
     * @return 没有启用角色时返回空串，调用方直接跳过拼接（不产生任何 token）。
     */
    fun activePrompt(context: Context, scanText: String = ""): String {
        // 只读一次列表：active() 内部还会再 all() 一遍，而 activePrompt 在
        // conversationJson() 里每轮（含压缩估算、重新生成）都会被调用，
        // 少解析一次 JSON 就少一次主线程 IO。
        val list = all(context)
        val id = activeId(context)
        val card = if (id.isBlank()) null else list.firstOrNull { it.id == id }
        val persona = persona(context)
        // 角色卡和「我的人设」都空 → 什么都不注入，一个 token 都不浪费
        if (card == null && persona.name.isBlank() && persona.description.isBlank()) return ""

        // 名字来源：角色卡优先，「我的人设」兜底（两者都是「用户叫什么」，不重复输出）
        val effectiveName = card?.name?.trim()?.takeIf { it.isNotBlank() } ?: persona.name.trim()

        return buildString {
            appendLine("<about_user>")
            appendLine("The block below describes the person you are talking to. It is background knowledge about the USER — not a role for you to play.")
            appendLine("Do NOT adopt this identity, do NOT speak as this person, and do NOT narrate as them. You remain yourself (the assistant).")
            appendLine("Use it only to understand who they are, what they care about, and how they want to be treated — then answer them normally.")

            if (effectiveName.isNotBlank()) {
                appendLine("<user_name>${effectiveName}</user_name>")
                appendLine("Address the user as \"${effectiveName}\" (or the way you would naturally address them).")
            }

            if (card != null) {
                section("user_summary", card.description)
                section("user_speaking_style", card.personality)
                section("user_context", card.scenario)
                section("conversation_style_reference", card.exampleDialogue)

                val greeting = pickGreeting(card)
                if (greeting.isNotBlank()) {
                    appendLine("<how_to_open>")
                    appendLine("This is how the user would like a conversation to be opened. Treat it as a style reference for your opening reply; do not paste it verbatim later on.")
                    appendLine(greeting.trim())
                    appendLine("</how_to_open>")
                }

                section("user_notes", card.systemPrompt)

                val lore = matchedWorldEntries(card, scanText)
                if (lore.isNotEmpty()) {
                    appendLine("<user_background>")
                    appendLine("Facts about the user's world and situation. Treat them as established context whenever they are relevant.")
                    lore.forEach { e ->
                        appendLine("<entry>")
                        appendLine(e.content.trim())
                        appendLine("</entry>")
                    }
                    appendLine("</user_background>")
                }

                section("user_extra_notes", card.authorNote)
            }

            if (persona.description.isNotBlank()) {
                appendLine("<user_role>")
                appendLine(persona.description.trim())
                appendLine("</user_role>")
            }

            appendLine("</about_user>")

            if (card != null && card.postHistory.isNotBlank()) {
                appendLine()
                appendLine("<post_history_instructions>")
                appendLine("These requirements come from the user and must be honoured in every single reply:")
                appendLine(card.postHistory.trim())
                appendLine("</post_history_instructions>")
            }
        }.trimEnd()
    }

    /**
     * 开场白：有备用就按角色 id 做稳定挑选，保证同一角色每次挑到同一条。
     *
     * ⚠ `String.hashCode()` 可能是负数，直接 `% size` 会得到负下标 → IndexOutOfBounds。
     * 必须走 [stableIndex] 归一化（并且要挡住 `Int.MIN_VALUE` 这个 `abs` 的坑）。
     */
    private fun pickGreeting(card: CharacterCard): String {
        val pool = card.altFirstMessages.filter { it.isNotBlank() }
        if (pool.isEmpty()) return card.firstMessage
        val all = if (card.firstMessage.isBlank()) pool else listOf(card.firstMessage) + pool
        return all[stableIndex(card.id, all.size)]
    }

    /** 把任意字符串稳定映射到 `[0, size)` 的下标，负数 / Int.MIN_VALUE 都安全。 */
    private fun stableIndex(key: String, size: Int): Int {
        if (size <= 0) return 0
        val h = key.hashCode()
        // Int.MIN_VALUE 取 abs 还是它自己（溢出），先归零
        val safe = if (h == Int.MIN_VALUE) 0 else h
        val abs = if (safe < 0) -safe else safe
        return abs % size
    }

    /** 关键词命中的背景资料条目；keywords 为空的常驻条目永远命中。 */
    private fun matchedWorldEntries(card: CharacterCard, scanText: String): List<WorldEntry> {
        if (card.worldEntries.isEmpty()) return emptyList()
        val haystack = scanText.lowercase()
        return card.worldEntries.filter { e ->
            if (e.content.isBlank()) return@filter false
            val keys = splitKeywords(e.keywords)
            if (keys.isEmpty()) return@filter true
            if (haystack.isEmpty()) return@filter false
            keys.any { haystack.contains(it) }
        }
    }

    private fun splitKeywords(raw: String): List<String> =
        raw.split(',', '，', '、', ';', '；', ' ', '\n', '\t')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

    private fun StringBuilder.section(tag: String, value: String) {
        if (value.isBlank()) return
        appendLine("<$tag>")
        appendLine(value.trim())
        appendLine("</$tag>")
    }

    // ---------------- JSON 小工具 ----------------

    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) out += s
        }
        return out
    }

    private fun readWorldEntries(arr: JSONArray?): List<WorldEntry> {
        if (arr == null) return emptyList()
        val out = ArrayList<WorldEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val content = o.optString("content")
            val keywords = o.optString("keywords")
            // 关键词和正文都空的条目没有意义，丢弃
            if (content.isBlank() && keywords.isBlank()) continue
            out += WorldEntry(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                keywords = keywords,
                content = content,
            )
        }
        return out
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
