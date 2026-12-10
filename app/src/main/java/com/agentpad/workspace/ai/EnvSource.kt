package com.agentpad.workspace.ai

import android.content.Context
import org.json.JSONObject

/**
 * 「下载环境」所有资源卡片的**下载源配置中心**。
 *
 * 为什么要有这个类：
 *   5.3.0 的下载环境把每一张卡片的真实下载地址都写成了 `https://example.com`
 *   占位符（脱敏后没回填），导致所有卡片一点「下载部署」就 404 / 解析失败。
 *   真实地址（官网 /downloads/ 路径、GitHub Release、小飞机分享链接）在源码里
 *   拿不到，所以这里改成**运行时从 SharedPreferences 读取**：
 *     · 用户 / AI 可以在「下载环境」里直接粘贴真实直链或小飞机分享链接；
 *     · 每个 id 一个 key，填一次永久生效，之后下载自动走真实地址；
 *     · 没填的卡片会明确提示「未配置下载源」，而不是静默 404。
 *
 * 存储：SharedPreferences("env_source")，key 为卡片 id，value 为 JSON：
 *   { "url": "...", "kind": "direct|feiji", "sha256": "..." }
 *   - kind=direct : url 就是可直接下载的 http(s) 直链
 *   - kind=feiji  : url 是小飞机分享链接（feijipan.com/s/...），下载前先解析直链
 *   - sha256      : 可选，非空则下载后校验（防截断/篡改）
 */
object EnvSource {

    private const val PREF = "env_source"

    /** 自定义卡片（用户通过「添加小飞机网盘链接」入口创建的卡片）的前缀。 */
    const val CUSTOM_PREFIX = "custom_"

    /** 一张卡片的下载源描述。 */
    data class Source(
        val url: String,
        val kind: String = "direct",   // direct | feiji
        val sha256: String = "",
        /** 自定义卡片的展示名（仅 custom_ 前缀的卡片使用）。 */
        val title: String = "",
        /** 自定义卡片的说明文字。 */
        val desc: String = "",
        /** 自定义卡片解压到的沙箱目录（相对 rootfs，如 opt/xxx）；空则用 opt/<id>。 */
        val installDir: String = "",
    ) {
        val configured: Boolean get() = url.isNotBlank() && !url.contains("example.com")
        val isCustom: Boolean get() = title.isNotBlank()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 读取某卡片的下载源；未配置返回空 Source。 */
    fun get(context: Context, id: String): Source {
        val raw = prefs(context).getString(id, null) ?: return Source("")
        return runCatching {
            val o = JSONObject(raw)
            Source(
                url = o.optString("url"),
                kind = o.optString("kind", "direct"),
                sha256 = o.optString("sha256", ""),
                title = o.optString("title", ""),
                desc = o.optString("desc", ""),
                installDir = o.optString("installDir", ""),
            )
        }.getOrDefault(Source(""))
    }

    /** 写入某卡片的下载源。 */
    fun put(context: Context, id: String, source: Source) {
        val o = JSONObject()
            .put("url", source.url)
            .put("kind", source.kind)
            .put("sha256", source.sha256)
            .put("title", source.title)
            .put("desc", source.desc)
            .put("installDir", source.installDir)
        prefs(context).edit().putString(id, o.toString()).apply()
    }

    /** 删除某卡片的下载源。 */
    fun remove(context: Context, id: String) {
        prefs(context).edit().remove(id).apply()
    }

    /** 新增一张自定义卡片，返回其 id（custom_<时间戳>）。 */
    fun addCustom(context: Context, url: String, title: String, desc: String, installDir: String): String {
        val id = "$CUSTOM_PREFIX${System.currentTimeMillis()}"
        val kind = if (url.contains("feijipan.com")) "feiji" else "direct"
        put(context, id, Source(url = url, kind = kind, title = title, desc = desc, installDir = installDir))
        return id
    }

    /** 全部自定义卡片的 id（按添加时间排序）。 */
    fun customIds(context: Context): List<String> =
        prefs(context).all.keys
            .filter { it.startsWith(CUSTOM_PREFIX) }
            .sorted()

    /**
     * 解析出「可下载直链」。
     *  - direct：原样返回 url
     *  - feiji ：走 FeijipanParser.resolve 解析成直链，返回 (直链, name)
     * 返回 null 表示未配置或解析失败。
     */
    fun resolveDirect(context: Context, id: String): Pair<String, String>? {
        val s = get(context, id)
        if (!s.configured) return null
        return when (s.kind) {
            "feiji" -> runCatching {
                val o = JSONObject(FeijipanParser.resolve(s.url))
                o.getString("url") to o.optString("name").ifBlank { "$id.tar.gz" }
            }.getOrNull()
            else -> s.url to "$id.tar.gz"
        }
    }

    /** 判断某卡片是否已配置可下载源。 */
    fun isConfigured(context: Context, id: String): Boolean = get(context, id).configured

    /** 全部已配置的卡片 id。 */
    fun configuredIds(context: Context): List<String> =
        prefs(context).all.keys.toList().sorted()
}