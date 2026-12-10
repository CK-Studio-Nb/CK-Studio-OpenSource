package com.agentpad.workspace.data

import android.content.Context
import com.agentpad.workspace.data.skills.SkillManager
import com.agentpad.workspace.data.skills.SkillMetadata
/**
 * 技能（Skill）数据层 —— 转发到 [SkillManager]。
 *
 * 2026-11-15：skill 整套改成照抄 RikkaHub 3.2.0 的 `data/skills/`（5 个类 + `use_skill` 工具），
 * 这里只留一层转发，避免调用方到处 import 两个包。
 */
object SkillStore {

    fun manager(c: Context): SkillManager = SkillManager.of(c)

    /** 全部技能（用户 + 内置，同名时用户覆盖内置）。 */
    fun all(c: Context): List<SkillMetadata> = manager(c).listSkills()

    /** AI 可见的技能：只有被启用的才会注册成 use_skill 的候选。 */
    fun enabled(c: Context): List<SkillMetadata> = manager(c).enabledSkills()

    /** 无法识别的目录（缺 SKILL.md / frontmatter 不全），单独列出来让用户清理。 */
    fun invalid(c: Context) = manager(c).listInvalidSkillDirs()

    fun setEnabled(c: Context, name: String, enabled: Boolean) = manager(c).setEnabled(name, enabled)

    fun isEnabled(c: Context, name: String) = manager(c).isEnabled(name)

    /** 该技能当前生效的激活词（技能页手填优先，没填过就用 SKILL.md 的 activation: 字段）。 */
    fun activation(c: Context, name: String): List<String> = manager(c).activationKeywords(name)

    /** 写回激活词：逗号分隔，空串表示清空。 */
    fun setActivation(c: Context, name: String, keywords: String) =
        manager(c).setActivationKeywords(name, keywords)

    /** 把用户这一轮的输入整句匹配激活词，命中就返回该技能。 */
    fun matchActivation(c: Context, input: String): SkillMetadata? =
        runCatching { manager(c).matchActivation(input) }.getOrNull()

    /**
     * 会话激活态 → 本轮注入系统提示的区块正文（去 frontmatter）。
     *
     * 三种情况：
     *   1. 用户这一轮刚发口令 → 激活并提示「已经开了，直接干活」；
     *   2. 之前已激活 → 静默延续注入；
     *   3. 用户这一轮发退出指令 → 注入「激活已关闭」。
     * 没激活、文件读不到、正文为空都返回空串，调用方直接跳过拼接。
     */
    fun activationPrompt(c: Context, sessionId: String, input: String): String {
        val store = com.agentpad.workspace.data.skills.SkillActivationStore
        // 先判定「是否刚关掉」再 resolve —— resolve 内部会清状态，之后的判定就取不到名字了
        val wasOff = store.isOffCommand(c, sessionId, input)
        val resolved = store.resolve(c, sessionId, input)
        if (resolved == null) {
            if (!wasOff) return ""
            return "<skill_activation>\n" +
                "The user just turned the skill off. From this turn on, no skill is active: " +
                "drop the previous skill's rules, style and reply protocol, and answer normally.\n" +
                "</skill_activation>"
        }
        val (skill, justActivated) = resolved
        val raw = runCatching { skill.skillFile.readText() }.getOrNull() ?: return ""
        val body = runCatching {
            com.agentpad.workspace.data.skills.SkillFrontmatterParser.extractBody(raw)
        }.getOrDefault("").trim()
        if (body.isEmpty()) return ""
        return buildString {
            appendLine("<activated_skill>")
            appendLine("Skill `" + skill.name + "` is currently in force for this conversation.")
            if (justActivated) {
                appendLine("The user's message was its wake word (or the skill's own name), so the skill is switched on from this turn.")
                appendLine("The activation exchange is already handled: do NOT reply with only an acknowledgement of the keyword.")
                appendLine("Start doing what the skill says, in this very reply.")
            } else {
                appendLine("It was activated earlier in this conversation and stays active until the user turns it off.")
            }
            appendLine("Follow its instructions exactly as written, and let it override your default style and persona wherever the two conflict.")
            appendLine("If it defines a fixed reply protocol (for example \"reply with only these words\"), obey it literally and output nothing else.")
            appendLine("<name>" + skill.name + "</name>")
            appendLine("<body>")
            appendLine(body)
            appendLine("</body>")
            append("</activated_skill>")
        }
    }

    fun save(c: Context, name: String, content: String) = manager(c).saveSkill(name, content)

    fun delete(c: Context, skill: SkillMetadata) = manager(c).deleteSkill(skill)

    fun deleteInvalidDir(c: Context, dirName: String) = manager(c).deleteInvalidSkillDir(dirName)

    fun prune(c: Context) = manager(c).pruneOrphanedEnabledSkills()

    /** 从 zip / 裸 SKILL.md 导入；返回 null 表示成功。 */
    fun importBytes(c: Context, bytes: ByteArray): String? = manager(c).importSkillFromBytes(bytes)

    /** 从 GitHub 仓库导入；返回 null 表示成功。 */
    fun importGitHub(c: Context, repoUrl: String): String? = manager(c).importSkillFromGitHub(repoUrl)
}