package com.agentpad.workspace.data.skills

import android.content.Context

/**
 * 会话级的技能激活状态。
 *
 * 语义：用户在某个会话里发一句**只等于激活词**的消息 → 这个技能进入该会话的激活态，
 * 之后这个会话的每一轮请求都会把 SKILL.md 正文注入系统提示，直到：
 *   - 用户发了另一个技能的激活词（切换）；
 *   - 用户发了「退出<激活词>」「退出<技能名>」「关闭技能」；
 *   - 用户禁用或删掉该技能（下一次解析取不到就自动作废）。
 *
 * 按会话存而不是全局：A 会话里开的模式不该污染 B 会话；会话删了状态自然失效。
 */
object SkillActivationStore {

    private const val PREF = "skill_activation"
    private const val KEY_PREFIX = "session_"
    /** 超过这个长度的输入直接当正文，不做口令匹配。 */
    private const val MAX_COMMAND_LENGTH = 32

    private val GLOBAL_OFF = setOf("关闭技能", "退出技能", "关闭模式", "退出模式")

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun key(sessionId: String) = KEY_PREFIX + sessionId

    /** 当前会话激活了哪个技能；没有就是 null。 */
    fun active(c: Context, sessionId: String): String? =
        prefs(c).getString(key(sessionId), null)?.takeIf { it.isNotBlank() }

    fun setActive(c: Context, sessionId: String, skillName: String) {
        prefs(c).edit().putString(key(sessionId), skillName).apply()
    }

    fun clear(c: Context, sessionId: String) {
        prefs(c).edit().remove(key(sessionId)).apply()
    }

    /** 当前会话激活的技能实体；技能已被禁用/删除时顺手清掉状态。 */
    fun activeSkill(c: Context, sessionId: String): SkillMetadata? {
        val name = active(c, sessionId) ?: return null
        val skills = runCatching { SkillManager.of(c).enabledSkills() }.getOrDefault(emptyList())
        val skill = skills.firstOrNull { it.name == name }
        if (skill == null) clear(c, sessionId)
        return skill
    }

    /**
     * 这一轮该把哪个技能的正文注入系统提示。
     *
     * 返回 Pair(skill, 本轮是否刚刚激活)：
     *   true  —— 用户这一轮发的就是激活词，需要告诉模型「已经开了，直接干活」；
     *   false —— 之前激活的，本轮延续。
     * null 表示本轮不注入。
     */
    fun resolve(c: Context, sessionId: String, input: String): Pair<SkillMetadata, Boolean>? {
        val text = input.trim()
        // 口令都是一两个词，长句不可能是口令：先按长度挡掉，
        // 免得每一轮对话都去列一遍技能目录。
        if (text.isNotEmpty() && text.length <= MAX_COMMAND_LENGTH) {
            if (isOffCommand(c, sessionId, text)) {
                clear(c, sessionId)
                return null
            }
            val byWord = runCatching { SkillManager.of(c).matchActivation(text) }.getOrNull()
            if (byWord != null) {
                setActive(c, sessionId, byWord.name)
                return byWord to true
            }
        }
        val skill = activeSkill(c, sessionId) ?: return null
        return skill to false
    }

    /** 用户这一轮是不是刚把激活关掉（用来区分「刚关」和「本来就没开」）。 */
    fun isOffCommand(c: Context, sessionId: String, input: String): Boolean {
        val text = input.trim()
        if (text.isEmpty()) return false
        if (text in GLOBAL_OFF) return true
        val name = active(c, sessionId) ?: return false
        if (text == "退出$name" || text == "关闭$name") return true
        val skill = activeSkill(c, sessionId) ?: return false
        return skill.activationKeywords.any { text == "退出$it" || text == "关闭$it" }
    }
}
