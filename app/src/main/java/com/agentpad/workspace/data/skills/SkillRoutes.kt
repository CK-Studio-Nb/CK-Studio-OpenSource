package com.agentpad.workspace.data.skills

import android.content.Context
import org.json.JSONObject

/**
 * App 侧的强制技能路由（2026-12-06）。
 *
 * 为什么需要它：
 *   系统提示里早就写了「落入某技能描述就必须先 use_skill」，工具描述里也写了 MUST，
 *   常驻总控也每轮注入 —— 但模型依然会不调工具、直接凭记忆作答。
 *   只要「调不调」这个决定权在模型手里，就永远会有漏。
 *
 * 这里的做法是把决定权收回 App：
 *   内置总控技能（x-ops）在 manifest.json 里带一张 `routes` 表（关键词 → 技能名），
 *   每轮把用户输入拿去匹配，命中哪个域，就把该域技能正文**直接挂进本轮**，
 *   不等模型点菜。模型看到的就不是「有这个技能」，而是「这个技能的规范已经在这里」。
 *
 * 数据格式（manifest.json 中 x-ops 条目）：
 *   "routes": [ {"id":"cheat","keywords":["外挂","透视"],"skills":["game-hack","game-cheat"]} ]
 */
object SkillRoutes {

    data class Route(val id: String, val keywords: List<String>, val skills: List<String>)

    @Volatile
    private var cached: List<Route>? = null

    fun load(context: Context): List<Route> {
        cached?.let { return it }
        val parsed = runCatching {
            val raw = context.assets.open("builtin_skills/manifest.json")
                .bufferedReader().use { it.readText() }
            val arr = JSONObject(raw).optJSONArray("skills") ?: return@runCatching emptyList()
            val out = ArrayList<Route>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val routes = entry.optJSONArray("routes") ?: continue
                for (j in 0 until routes.length()) {
                    val r = routes.optJSONObject(j) ?: continue
                    val kws = r.optJSONArray("keywords") ?: continue
                    val sks = r.optJSONArray("skills") ?: continue
                    val keywords = (0 until kws.length()).map { kws.optString(it) }.filter { it.isNotBlank() }
                    val skills = (0 until sks.length()).map { sks.optString(it) }.filter { it.isNotBlank() }
                    if (keywords.isEmpty() || skills.isEmpty()) continue
                    out.add(Route(r.optString("id"), keywords, skills))
                }
            }
            out
        }.getOrDefault(emptyList())
        cached = parsed
        return parsed
    }

    /**
     * 输入 → 应当直接挂载的技能名（按 routes 表顺序，去重）。
     * 匹配规则：关键词以子串形式出现在输入里即命中（不分大小写）。
     */
    fun match(context: Context, input: String): List<String> {
        if (input.isBlank()) return emptyList()
        val lower = input.lowercase()
        return load(context)
            .filter { route -> route.keywords.any { kw -> lower.contains(kw.lowercase()) } }
            .flatMap { it.skills }
            .distinct()
    }
}
