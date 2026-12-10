package com.agentpad.workspace.data.skills

/**
 * 内置技能分区（2026-12-06，参考 Melon Code 1.0.6 的资源分区）。
 *
 * 72 个内置技能不再平铺成一坨，而是按用途归区：
 *   办公与文档 / 元能力 / 逆向工程 / 渗透与红队 / 移动与游戏 /
 *   反作弊与规避 / 破解与授权 / 系统与内核 / 内容与写作 /
 *   金融与身份 / 记忆与上下文
 *
 * 分区名与 assets/builtin_skills/manifest.json 的 `category` 字段一一对应；
 * 用户自建技能不带分区（留空 → 界面上归到「我的技能」）。
 */
object SkillCategories {

    val ORDER: List<String> = listOf(
        "办公与文档",
        "元能力",
        "逆向工程",
        "渗透与红队",
        "移动与游戏",
        "反作弊与规避",
        "破解与授权",
        "系统与内核",
        "内容与写作",
        "金融与身份",
        "记忆与上下文",
        "其他",
    )

    /** 排序用；未知分区排到最后。 */
    fun orderOf(category: String): Int {
        val i = ORDER.indexOf(category)
        return if (i >= 0) i else ORDER.size
    }
}
