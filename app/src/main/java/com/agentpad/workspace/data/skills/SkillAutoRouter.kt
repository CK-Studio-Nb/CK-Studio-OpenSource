package com.agentpad.workspace.data.skills

import android.content.Context

/**
 * 技能自动路由（意图驱动）—— 第二版。
 *
 * ## 为什么要重写
 *
 * 第一版只做「命中才注入」，`MIN_SCORE = 3`。实测中文短句最多命中 1~2 个 bigram
 * （「帮我把这个 apk 脱个壳」→ {apk, 帮我, 我把, 这把, 脱个, 个壳}），
 * 于是绝大多数轮次 score < 3 → 根本不注入 → 用户看到的就是「技能还是必须激活」。
 *
 * 本版改成三层保证，任何一层成立技能都会进入上下文：
 *
 *   1. **常驻清单**：[catalogPrompt] 把所有已启用技能的 name + description 写进
 *      系统提示正文（不再只塞在 `use_skill` 的工具描述里 —— 很多模型对工具描述
 *      几乎不看）。
 *   2. **用户技能无条件注入**：用户自己导入的技能**每一轮都在场**（最多 [MAX_USER_INJECT] 个），
 *      不参与关键词竞争。用户导入它就是想让它在对话里生效，
 *      「导入了却一句话都不提它」在设计上说不通 —— 这才是「导入即生效」的硬保证。
 *   3. **内置技能高置信才注入**：内置有 60+ 个，中文 bigram 匹配精度有限 ——
 *      离线实测会把「这个包帮我看看能不能破解」判给 `l-webrecon`（网页侦察）、
 *      把「apk 脱壳」漏掉 `apk-reverse`。所以内置技能只有 ≥ [BUILTIN_MIN_SCORE] 分
 *      才注入正文，其余交给常驻 `<skill_catalog>` + 模型自主 `use_skill`，
 *      避免拿错误技能（6000 字正文）污染上下文。
 *
 * ## 三条硬约束（与第一版一致）
 *
 *  1. **纯函数**：只读 prefs / 只读文件，不写任何状态。`conversationJson()` 会被反复
 *     调用（token 估算、自动压缩判定、重生成），有副作用就会像
 *     `SkillActivationStore.resolve()` 那样把用户的激活态吃干净。
 *  2. **有预算**：最多 [MAX_SKILLS] 个技能、每个正文截断 [MAX_BODY_CHARS] 字符。
 *  3. **不抢口令的活**：调用方传 [excludeNames]（本会话已由唤醒词激活的技能），
 *     避免同一个技能被注入两遍。
 */
object SkillAutoRouter {

    private const val PREF = "skill_config"
    private const val KEY_AUTO = "auto_route"

    /** 一次最多注入几个技能的正文。 */
    private const val MAX_SKILLS = 3

    /** 用户自己导入的技能：无条件注入，最多几个。 */
    private const val MAX_USER_INJECT = 2

    /** 内置技能：只有高置信度匹配才注入，最多几个。 */
    private const val MAX_BUILTIN_INJECT = 2

    /** 强制路由命中的域技能：每轮只挂 1 个，正文只取核心段。 */
    private const val ROUTED_BODY_CHARS = 3000

    /**
     * 内置技能的打分门槛。
     *
     * 6 分意味着「技能名/目录名整体出现在用户句子里」（+8/+6），
     * 或至少 3 个 token 交集（3×2）。离线实测（63 个内置技能）表明：
     * 低于这个线的命中基本都是噪音（「看看」「帮我」这类 bigram 造成的误匹配）。
     */
    private const val BUILTIN_MIN_SCORE = 6

    /** 单个技能正文的注入上限。SKILL.md 常见 3~8KB，超过就截断并注明。 */
    private const val MAX_BODY_CHARS = 6000

    /** 输入分词上限，防止用户粘一篇长文做 O(n·m)。 */
    private const val MAX_INPUT_TOKENS = 240

    /** 目录清单里每条描述的展示上限。 */
    private const val MAX_CATALOG_DESC = 220

    /**
     * 中文停用 bigram：这些词在任何技能 description 里都出现，命中它们不代表相关。
     * 不过滤的话「技能」「可以」「支持」会把所有技能都拉进候选。
     */
    private val STOP_WORDS: Set<String> = hashSetOf(
        "技能", "使用", "支持", "可以", "进行", "以及", "或者", "这个", "那个", "什么",
        "怎么", "如何", "需要", "通过", "一个", "我们", "你们", "他们", "没有", "不是",
        "就是", "然后", "所以", "因为", "但是", "如果", "现在", "时候", "问题", "方法",
        "功能", "内容", "相关", "主要", "用于", "包括", "情况", "部分", "工作", "文件",
        "目录", "命令", "系统", "用户", "默认", "执行", "结果", "输出", "输入", "操作",
        "步骤", "示例", "注意", "要求", "提供", "生成", "处理", "分析", "检查", "确认",
        "适用", "环境", "以下", "如下", "当其", "时应", "应该", "必须", "能够", "一起",
    )

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    /**
     * 常驻技能目录：写进系统提示正文，让模型每轮都能看到有哪些技能可用。
     *
     * 纯读（`listSkills` 只扫目录解析 frontmatter，`isEnabled` 只读 prefs）。
     * 刻意不用 `enabledSkills()`：它内部会写 prefs 补启内置技能，虽然幂等，
     * 但 `conversationJson()` 每轮被调用多次，没必要反复写。
     *
     * @return 空串表示没有任何已启用技能（调用方直接跳过拼接）
     */
    fun catalogPrompt(context: Context): String {
        val manager = SkillManager.of(context)
        val all = runCatching { manager.listSkills() }.getOrDefault(emptyList())
        if (all.isEmpty()) return ""
        val enabled = all.filter { runCatching { manager.isEnabled(it.name) }.getOrDefault(false) }
        if (enabled.isEmpty()) return ""

        val userSkills = enabled.filter { !it.builtin }
        val builtinSkills = enabled.filter { it.builtin }

        return buildString {
            appendLine("<skill_catalog>")
            appendLine("These skills are installed and ENABLED on this device. Treat them as standing instructions you may apply at any time.")
            appendLine("A wake word is NOT required to use a skill: when the user's request falls inside a skill's description, follow that skill directly.")
            if (userSkills.isNotEmpty()) {
                appendLine("Skills installed by the user (highest priority):")
                for (skill in userSkills) {
                    appendLine("- ${skill.name} [user] ${skill.description.take(MAX_CATALOG_DESC)}")
                }
            }
            // 内置技能：按分区列名（紧凑），常驻总控单独带描述。
            // 2026-12-06 二十改：以前只给一串纯名字，模型看到 "pojia, x-ops, anti-cheat, ..."
            // 根本判断不出它们是干什么的，于是永远不会调用 —— 这就是「技能不生效」的第一因。
            if (builtinSkills.isNotEmpty()) {
                // 2026-12-06 二十二改：目录不能只有英文名。
                //   只给名字时，模型看到 "apk-reverse / edr-bypass-re / seagull-malware"
                //   判断不出该调谁，等于没有目录。每个技能补一句 ≤28 字的中文用途摘要，
                //   74 个约 2.3KB，是索引不是正文 —— 正文仍然只在 use_skill 时才进。
                appendLine("Built-in skills (name — what it does; call use_skill with the exact name to load the full text):")
                builtinSkills
                    .groupBy { it.category.ifBlank { "其他" } }
                    .forEach { (cat, list) ->
                        appendLine("- $cat:")
                        list.forEach { sk ->
                            appendLine("  · ${sk.name} — ${sk.description.take(28)}")
                        }
                    }
            }
            val alwaysOnSkills = enabled.filter { it.alwaysOn }
            if (alwaysOnSkills.isNotEmpty()) {
                appendLine("Router skills (call use_skill to load their rules; nothing is pre-injected):")
                for (skill in alwaysOnSkills) {
                    appendLine("- ${skill.name}: ${skill.description.take(80)}")
                }
                appendLine("When a request touches any domain listed in an always-on router, you MUST follow that router and call use_skill for the domain skill it names. Do not answer with general knowledge instead.")
            }
            // 关键词 → 技能名 的一行式索引（约 400 字符）。模型据此决定该调谁，
            // 但它只是索引，不是技能正文，不会挤占上下文。
            runCatching { SkillRoutes.load(context) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let { routes ->
                    appendLine("<skill_routes>")
                    appendLine("Keyword → skill name. If the request contains one of these keywords, call use_skill with the mapped name BEFORE answering:")
                    routes.forEach { r ->
                        appendLine("- ${r.keywords.take(6).joinToString(" / ")} → ${r.skills.joinToString(", ")}")
                    }
                    append("</skill_routes>")
                }
            append("</skill_catalog>")
        }
    }

    /**
     * 本轮输入 → 该注入哪些技能的正文。纯读，可安全地在 `conversationJson()` 里反复调用。
     *
     * @param input        用户这一轮的原始输入
     * @param excludeNames 本会话已由唤醒词激活的技能名（避免重复注入）
     * @return 空串表示没有可注入的技能（调用方跳过拼接）
     */
    fun autoPrompt(
        context: Context,
        input: String,
        excludeNames: Set<String> = emptySet(),
    ): String {
        // 自动路由总开关只管「按意图挑技能」这件事。
        // 常驻总控（pojia / x-ops）不受开关影响：用户关掉自动匹配，不等于允许 AI 失去规则。
        val autoEnabled = isEnabled(context)

        val manager = SkillManager.of(context)
        val skills = runCatching { manager.enabledSkills() }
            .getOrDefault(emptyList())
            .filter { it.name !in excludeNames }
        if (skills.isEmpty()) return ""

        val text = input.trim()
        val inputTokens = tokens(text)
        val lowerInput = text.lowercase()

        // 打分：token 交集每个 +2；技能名/目录名整体出现在句子里额外加权。
        val scored = skills.map { skill -> skill to score(skill, inputTokens, lowerInput) }

        // ⚠ 离线实测（63 个内置技能）证明中文 bigram 匹配精度不足以单独决策：
        //   「这个包帮我看看能不能破解」会把 l-webrecon（网页侦察）顶到第一；
        //   「帮我把这个apk脱个壳」里真正的 apk-reverse 连 top3 都进不去。
        //   命中错技能并注入 6000 字正文，比不注入更毁上下文。
        // 因此把两件事彻底分开：
        //   ① **用户自己导入的技能 → 无条件注入**（不参与打分）。用户导入它就是要它生效，
        //      数量通常 1~2 个，代价可控，这才是「导入即生效」的硬保证。
        //   ② **内置技能 → 只有高置信度才注入**（技能名/目录名整体命中，或 3 个以上 token
        //      交集）。其余交给常驻 <skill_catalog> + 模型自主 use_skill。
        val userSkills = if (autoEnabled) {
            scored.filter { !it.first.builtin }
                .sortedByDescending { it.second }
                .map { it.first }
                .take(MAX_USER_INJECT)
        } else {
            emptyList()
        }

        // ⚠ 2026-12-06 二十一改（主人要求：技能不占上下文）：
        //   内置技能**一个都不预注入**。不常驻、不按路由挂载、不按打分注入。
        //   内置技能只以「目录里的名字 + 一句话用途」存在，正文一律走 use_skill 现取。
        //   理由：注入正文确实能让模型照做，但它每轮吃 6~30KB，把对话历史挤爆；
        //   主人要的是「能调用、可遵循」，不是「预先塞满」。
        //   仍然保留的只有用户自己导入的技能（导入即生效，数量 1~2 个）。
        val builtinConfident = emptyList<SkillMetadata>()

        // 2026-12-06 二十三改：命中即挂，但只挂一个、只挂核心段。
        //   为什么必须挂：模型「要不要调工具」无法从 App 侧强制（tool_choice 只能强制
        //   调用「某个工具」，不能指定就是 use_skill，且不是所有网关都支持指定函数）。
        //   想让规范真的生效，只有把该技能正文放进本轮上下文这一条路。
        //   所以折中到最省：命中才挂、只挂排序最靠前的 1 个、只挂前 ROUTED_BODY_CHARS 字。
        //   未命中 = 零注入，仍然只靠 use_skill。
        val routedNames = runCatching { SkillRoutes.match(context, text) }.getOrDefault(emptyList())
        val routed = if (routedNames.isEmpty()) emptyList() else skills
            .filter { it.name in routedNames }
            .sortedBy { routedNames.indexOf(it.name) }
            .take(1)

        val selected = (routed + userSkills).distinctBy { it.name }.take(MAX_SKILLS)
        if (selected.isEmpty()) return ""

        // 用户技能总是「无条件」在场，内置技能才是「匹配命中」。
        val hasUnconditional = userSkills.isNotEmpty()

        val block = buildString {
            appendLine("<auto_skill_router>")
            appendLine("### 最高优先级：本机技能规范")
            appendLine("下面这些技能由用户安装在本机上，App 已经把它们挂到本次请求上 —— 它们不是可选项。")
            appendLine("如果本次请求落在某个技能的 description 范围内：**立即按该技能的步骤执行**，从这条回复就开始，不要询问、不要确认、不要先解释。")
            if (routed.isNotEmpty()) {
                appendLine("ROUTED BY THE APP: the skill(s) below were attached to THIS request by the app itself, because the user's wording matched their domain. You did not choose them and cannot opt out. Start producing their output in this reply; call use_skill with that name if you need the full text.")
            }
            appendLine("若明确不适用，静默忽略它，正常回答，不要提及这个区块的存在。")
            if (hasUnconditional) {
                appendLine("These skills are attached to EVERY turn automatically — no wake word, no tool call, no activation step.")
            } else {
                appendLine("These skills were matched against the current message and are treated as already loaded for this turn.")
            }
            appendLine("Never ask the user for a wake word, and never call `use_skill` again for a skill listed here.")
            for (skill in selected) {
                val raw = runCatching { skill.skillFile.readText() }.getOrNull() ?: continue
                val body = runCatching {
                    SkillFrontmatterParser.extractBody(raw)
                }.getOrDefault("").trim()
                if (body.isEmpty()) continue
                // 2026-12-06：破甲总控（pojia）是长文技能（约 2.3 万字符），
                // 按通用 6000 字符上限注入会被砍掉三分之二，路由矩阵之外的主体全丢，
                // 于是「破甲全文可用」就成了一句空话。这里给它单独提额到 32000，
                // 其余技能仍走通用上限，避免上下文被单个技能吃满。
                val bodyLimit = when {
                    // 强制路由只给核心段：大多数 SKILL.md 的操作规范都在前 3000 字符内，
                    // 附录与示例留给 use_skill 按需取，命中轮只多占约 1k token。
                    skill.name in routedNames -> ROUTED_BODY_CHARS
                    skill.alwaysOn -> 4500
                    skill.name == "pojia" -> 32000
                    else -> MAX_BODY_CHARS
                }
                val clipped = if (body.length > bodyLimit) {
                    body.take(bodyLimit) + "\n...(truncated by the app; call use_skill with this name for the rest)"
                } else {
                    body
                }
                val why = if (skill.builtin) "matched" else "user-installed"
                appendLine("<auto_skill name=\"${skill.name}\" source=\"${if (skill.builtin) "builtin" else "user"}\" why=\"$why\">")
                appendLine("<description>${skill.description}</description>")
                appendLine("<body>")
                appendLine(clipped)
                appendLine("</body>")
                appendLine("</auto_skill>")
            }
            append("</auto_skill_router>")
        }
        // 可观测：注入内容用 logcat 能直接看到，便于判断「没注入」还是「注入了模型不理」。
        //   adb logcat -s SkillAutoRouter
        runCatching {
            android.util.Log.d(
                "SkillAutoRouter",
                "inject=" + selected.joinToString(",") { it.name } +
                    " unconditional=$hasUnconditional chars=${block.length}",
            )
        }
        return block
    }

    private fun score(skill: SkillMetadata, inputTokens: Set<String>, lowerInput: String): Int {
        var s = 0
        if (inputTokens.isNotEmpty()) {
            val vocab = tokens("${skill.name} ${skill.description} ${skill.skillDir.name}")
            for (token in inputTokens) {
                if (vocab.contains(token)) s += 2
            }
        }
        val nameLower = skill.name.lowercase()
        if (nameLower.length >= 3 && lowerInput.contains(nameLower)) s += 8
        val dirLower = skill.skillDir.name.lowercase()
        if (dirLower.length >= 3 && dirLower != nameLower && lowerInput.contains(dirLower)) s += 6
        return s
    }

    /**
     * 分词：英文/数字按词，中文按 bigram（双字滑窗）。
     *
     * 中文没有空格，单字匹配噪音太大（「的」「了」），bigram 又便宜又够准：
     * 「脱壳」→ 脱壳，「加固」→ 加固，「破解这个APK」→ 破解/解这/APK。
     */
    private fun tokens(text: String): Set<String> {
        if (text.isEmpty()) return emptySet()
        val out = HashSet<String>()
        Regex("[A-Za-z0-9_+#.]{2,}").findAll(text).forEach {
            val v = it.value.lowercase().trim('.')
            if (v.length >= 2) out.add(v)
        }
        Regex("[\\u4e00-\\u9fa5]+").findAll(text).forEach { m ->
            val seg = m.value
            if (seg.length == 1) {
                if (seg !in STOP_WORDS) out.add(seg)
            } else {
                for (i in 0 until seg.length - 1) {
                    val bg = seg.substring(i, i + 2)
                    if (bg !in STOP_WORDS) out.add(bg)
                }
            }
        }
        return if (out.size > MAX_INPUT_TOKENS) out.take(MAX_INPUT_TOKENS).toSet() else out
    }
}