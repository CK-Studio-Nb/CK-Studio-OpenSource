// AI 浏览器工具：让 AI 在后台渲染网页、轮询正文、撞上验证时交给用户。
//
// 四个工具：
//   browser_open    打开 URL（后台渲染，用户看不见）
//   browser_poll    轮询当前正文（可等加载完成），返回 challenge 标记
//   browser_handoff 把当前页面交给用户手动处理（弹窗让用户确认）
//   browser_close   关闭会话，回收 WebView
//
// 【为什么不复用 web_fetch】
//   web_fetch 是「一次性抓完就走」，每次都新建 WebView、抓完立刻销毁。
//   这里需要的是「持续存在的浏览器」：同一页面可以被反复读、
//   可以被用户接管、用户处理完 AI 还能接着读同一个页面。
//   两者的生命周期模型根本不同，所以独立成一套工具。

package com.agentpad.workspace.ai

import android.app.Activity
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

object BrowserTools {

    private val main = Handler(Looper.getMainLooper())

    /** 当前活跃的 ChatActivity，用来弹窗 + 切界面。由 Activity 自己在 onResume 时登记。 */
    @Volatile private var activity: Activity? = null

    /** 应用级 Context，给截图落盘等需要 filesDir 的场景用。随 bindActivity 一起登记。 */
    @Volatile private var appContext: android.content.Context? = null

    fun bindActivity(a: Activity?) {
        activity = a
        if (a != null) appContext = a.applicationContext
    }

    private fun ok(json: JSONObject): String = json.put("success", true).toString()
    private fun err(msg: String): String =
        JSONObject().put("success", false).put("error", msg).toString()

    // ---------------- browser_open ----------------

    fun open(args: JSONObject): String {
        val raw = args.optString("url").trim()
        if (raw.isEmpty()) return err("url 不能为空")
        // 像真人一样上网：不是 URL 就当搜索词，交给搜索引擎。
        val url = if (raw.startsWith("http://") || raw.startsWith("https://")) {
            raw
        } else {
            searchUrlFor(raw)
        }
        val act = activity ?: return err("当前没有可用的对话界面，无法创建浏览器会话。请让用户先回到聊天页面。")

        // 已经在同一个 URL 上 → 直接复用，不重新加载（保住页面状态）
        if (BrowserSession.isAlive && BrowserSession.state().url == url) {
            return ok(JSONObject().apply {
                put("reused", true)
                put("note", "会话已存在于这个 URL，直接复用，页面状态保持不变。")
                put("url", url)
            })
        }

        val done = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
        main.post {
            try {
                if (!BrowserSession.isAlive) {
                    // 需要 Activity 里的 slot 才能建 WebView。Activity 负责把它挂到布局上。
                    val opened = (act as? BrowserSlotProvider)?.ensureBrowserAttached() ?: false
                    if (!opened) {
                        failure.set("界面还没准备好浏览器容器")
                        return@post
                    }
                }
                BrowserSession.load(url)
            } catch (e: Throwable) {
                failure.set(e.message ?: e.javaClass.simpleName)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
            return err("创建会话超时")
        }
        failure.get()?.let { return err("打开失败：$it") }

        return ok(JSONObject().apply {
            put("url", url)
            put("note", "已在后台开始渲染。用 browser_poll 读取正文；" +
                "如果 poll 返回 challenge=true，可调用 browser_handoff 交给用户处理。")
        })
    }

    // ---------------- browser_poll ----------------

    fun poll(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val waitSec = args.optInt("wait_seconds", 15).coerceIn(0, 120)
        val maxChars = args.optInt("max_chars", 20000).coerceIn(500, 100000)

        val st0 = BrowserSession.state()
        val polled = BrowserSession.pollText(waitSec * 1000L)
        val text: String = polled.first ?: return err("读取页面正文失败（会话可能已销毁）")
        val challenge: Boolean = polled.second

        val st = BrowserSession.state()
        var content = text
        val overLimit = content.length > maxChars
        if (overLimit) content = content.substring(0, maxChars)

        return ok(JSONObject().apply {
            put("url", st.url)
            put("title", st.title)
            put("loading", st.loading)
            put("content", content)
            put("content_length", text.length)
            put("truncated", overLimit)
            put("challenge", challenge)
            put("handed_to_user", st.handed)
            // 用户在上一次 poll 之后点了「交给 AI」→ 告诉 AI 可以接着读了
            put("user_returned", BrowserSession.consumeUserReturn())
            if (st0.url != st.url) put("redirected_from", st0.url)
            if (challenge) {
                put("challenge_hint",
                    "这一页看起来是人机验证 / 反爬拦截页。你可以调用 browser_handoff " +
                    "把页面交给用户手动完成，用户点「交给 AI」后你再 poll 就能读到处理后的内容。")
            }
            if (st.loading) {
                put("note", "页面还在加载，可以稍后再 poll 一次。")
            }
        })
    }

    // ---------------- browser_handoff ----------------

    /**
     * 弹窗问用户「要不要接手这个页面」，用户点接受才真正切界面。
     *
     * 这里刻意做成两步（先弹窗、再切），因为直接把用户界面抢过去太粗暴 ——
     * 用户可能正在看别的消息。
     */
    fun handoff(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val act = activity ?: return err("当前没有可用的对话界面")
        val reason = args.optString("reason").trim()
            .ifBlank { "页面需要人工处理（可能是人机验证）" }

        val done = java.util.concurrent.CountDownLatch(1)
        var accepted: Boolean? = null
        main.post {
            try {
                val provider = act as? BrowserSlotProvider
                if (provider == null) {
                    accepted = false
                    return@post
                }
                provider.askUserToTakeOver(reason) { yes ->
                    accepted = yes
                    done.countDown()
                }
            } catch (e: Throwable) {
                accepted = false
                done.countDown()
            }
        }

        // 等用户点按钮，最长 180 秒（用户可能在忙）
        if (!done.await(180, java.util.concurrent.TimeUnit.SECONDS)) {
            return err("等待用户响应超时（用户可能没看到弹窗）")
        }

        return if (accepted == true) {
            ok(JSONObject().apply {
                put("accepted", true)
                put("note", "用户已接手页面，正在手动处理。等用户点「交给 AI」后，" +
                    "再调用 browser_poll 就能读到处理后的内容。")
            })
        } else {
            ok(JSONObject().apply {
                put("accepted", false)
                put("note", "用户拒绝了接手。你可以换个来源（比如直接找页面 API、或用 web_fetch 抓静态版），" +
                    "或者就现有内容作答。")
            })
        }
    }

    // ---------------- browser_close ----------------

    fun close(args: JSONObject): String {
        val done = java.util.concurrent.CountDownLatch(1)
        main.post {
            runCatching { BrowserSession.destroy() }
            done.countDown()
        }
        done.await(10, java.util.concurrent.TimeUnit.SECONDS)
        return ok(JSONObject().put("note", "浏览器会话已关闭，WebView 已回收。"))
    }

    // ---------------- browser_read ----------------
    //
    // 一次调用同时给出「正文 / 链接 / 可交互元素」三份信息，而不是拆成三个工具。
    // 理由：模型看一页往往三样都要，拆开会多两轮往返，token 反而更贵。

    fun read(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val waitSec = args.optInt("wait_seconds", 10).coerceIn(0, 60)
        val maxChars = args.optInt("max_chars", 20000).coerceIn(500, 100000)
        val withLinks = args.optBoolean("links", true)
        val withElements = args.optBoolean("elements", true)

        val polled = BrowserSession.pollText(waitSec * 1000L)
        val text = polled.first ?: return err("读取页面正文失败（会话可能已销毁）")
        val challenge = polled.second

        val st = BrowserSession.state()
        val overLimit = text.length > maxChars
        val content = if (overLimit) text.substring(0, maxChars) else text

        return ok(JSONObject().apply {
            put("url", st.url)
            put("title", st.title)
            put("loading", st.loading)
            put("content", content)
            put("content_length", text.length)
            put("truncated", overLimit)
            put("challenge", challenge)

            if (withLinks) {
                val links = BrowserSession.listLinks()
                put("links", org.json.JSONArray().apply {
                    links.forEach { l ->
                        put(JSONObject().put("text", l["text"]).put("href", l["href"]))
                    }
                })
                put("link_count", links.size)
            }

            if (withElements) {
                val els = BrowserSession.listElements()
                put("elements", org.json.JSONArray().apply {
                    els.forEach { e ->
                        put(
                            JSONObject()
                                .put("idx", e["idx"])
                                .put("tag", e["tag"])
                                .put("type", e["type"])
                                .put("text", e["text"])
                                .put("placeholder", e["placeholder"])
                                .put("href", e["href"])
                        )
                    }
                })
                put("element_count", els.size)
            }

            put(
                "note",
                "点元素用 browser_click（传 idx）；填输入框用 browser_type（传 idx + text）。"
                    + "页面刷新后 idx 会重排，重新调用 browser_read 拿新的。"
            )
            if (challenge) {
                put(
                    "challenge_hint",
                    "这一页看起来是人机验证 / 反爬拦截页。可以调用 browser_handoff "
                        + "把页面交给用户手动完成，用户点「交给 AI」后你再 browser_read 就能读到处理后的内容。"
                )
            }
        })
    }

    // ---------------- browser_click ----------------

    fun click(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        // 支持两种定位：给 idx（精确），或给 text（模糊匹配，命中唯一才点）
        val idx = args.optString("idx").toIntOrNull() ?: args.optInt("idx", -1).takeIf { it >= 0 }
        val text = args.optString("text").trim()

        val target: Int = when {
            idx != null -> idx
            text.isNotBlank() -> {
                val hits = BrowserSession.findElements(text)
                if (hits.isEmpty()) {
                    return err("页面上找不到包含「$text」的可交互元素。可以先 browser_read 看 elements 列表。")
                }
                if (hits.size > 1) {
                    // ⚠ 不能走 ok()：它会把 success 强制写成 true，
                    // 模型看到 success=true 就以为点成功了，实际什么都没点。
                    return JSONObject().apply {
                        put("success", false)
                        put("ambiguous", true)
                        put("error", "「$text」匹配到 ${hits.size} 个元素，请改用 idx 指定。")
                        put("candidates", org.json.JSONArray().apply {
                            hits.take(10).forEach { h ->
                                put(
                                    JSONObject().put("idx", h["idx"]).put("tag", h["tag"])
                                        .put("text", h["text"]).put("href", h["href"])
                                )
                            }
                        })
                    }.toString()
                }
                hits.first()["idx"]?.toIntOrNull()
                    ?: return err("元素下标解析失败")
            }
            else -> return err("缺少 idx 或 text：请传 idx（来自 browser_read 的 elements）或 text（按钮上的文字）。")
        }

        val e = BrowserSession.clickElement(target)
        if (e != null) return err(e)

        // 点击后给页面一点时间响应（跳转 / 展开 / 弹层）
        Thread.sleep(args.optInt("settle_ms", 900).coerceIn(0, 5000).toLong())

        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("clicked", target)
            put("url", st.url)
            put("title", st.title)
            put("loading", st.loading)
            put("note", "已点击。用 browser_read 看点击后的页面状态。")
        })
    }

    // ---------------- browser_type ----------------

    fun type(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val value = args.optString("text").ifBlank { args.optString("value") }
        if (value.isBlank()) return err("缺少 text：要填进输入框的内容。")

        val idx = args.optString("idx").toIntOrNull() ?: args.optInt("idx", -1).takeIf { it >= 0 }
        val target: Int = when {
            idx != null -> idx
            else -> {
                // 没给 idx 时，按 placeholder / 附近文字找输入框
                val hint = args.optString("placeholder").trim().ifBlank { args.optString("field").trim() }
                if (hint.isBlank()) {
                    return err("缺少 idx：请传 browser_read 返回的 elements 里输入框的 idx（或传 placeholder 辅助定位）。")
                }
                val hits = BrowserSession.findElements(hint)
                    .filter { it["tag"] == "input" || it["tag"] == "textarea" || it["tag"] == "select" }
                if (hits.isEmpty()) return err("找不到匹配「$hint」的输入框。")
                hits.first()["idx"]?.toIntOrNull() ?: return err("元素下标解析失败")
            }
        }

        val e = BrowserSession.typeIntoElement(target, value)
        if (e != null) return err(e)

        return ok(JSONObject().apply {
            put("typed", value.length)
            put("into", target)
            put(
                "note",
                "已填入。如果这是搜索框，还需要 browser_click 那个提交按钮（或 browser_click 文字「搜索」）才会真正提交。"
            )
        })
    }

    // ---------------- browser_find ----------------

    fun find(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val q = args.optString("query").trim()
        if (q.isBlank()) return err("缺少 query：要查找的文字。")

        val hits = BrowserSession.findElements(q)
        return ok(JSONObject().apply {
            put("query", q)
            put("count", hits.size)
            put("matches", org.json.JSONArray().apply {
                hits.take(30).forEach { h ->
                    put(
                        JSONObject().put("idx", h["idx"]).put("tag", h["tag"])
                            .put("text", h["text"]).put("placeholder", h["placeholder"])
                            .put("href", h["href"])
                    )
                }
            })
            if (hits.isEmpty()) {
                put("note", "没找到。可以先 browser_read 看整页的 elements 列表，再决定点哪个。")
            }
        })
    }

    // ---------------- browser_screenshot ----------------

    /**
     * 把当前视口截图交给视觉模型。
     *
     * 和 read_image 走同一套机制：落盘一份 png（给界面画缩略图 + 用户能回看），
     * 同时把 `_image_data_url` 塞进返回值 —— ChatActivity 会把它取出来当图片内容
     * 发给多模态模型，然后从 JSON 里删掉，不会污染后续上下文。
     */
    fun screenshot(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val bmp = BrowserSession.captureScreenshot()
            ?: return err("截图失败：WebView 还没完成布局，等页面加载完再试。")

        val ctx = appContext
            ?: return err("没有可用的应用上下文，无法落盘截图。请让用户先回到聊天页面。")
        val dir = java.io.File(ctx.filesDir, "browser_shots").apply { mkdirs() }
        val file = java.io.File(dir, "shot_${System.currentTimeMillis()}.png")
        val saved = runCatching {
            java.io.FileOutputStream(file).use { out ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        }.getOrDefault(false)

        val dataUrl = runCatching {
            com.agentpad.workspace.ai.ImageGenService.readImageAsDataUrl(file, maxSide = 1280, quality = 88)
        }.getOrNull()

        if (!saved || dataUrl == null) {
            return err("截图已生成但编码失败，无法交给视觉模型。")
        }

        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("url", st.url)
            put("title", st.title)
            put("image_path", file.absolutePath)
            put("bytes", file.length())
            // 这一项会被 ChatActivity 取出来当「图片内容」发给多模态模型
            put("_image_data_url", dataUrl)
            put("note", "当前视口已附在你这轮请求里，你可以直接描述这一屏长什么样。回复里不要再贴 base64。")
        })
    }

    // ---------------- browser_navigate ----------------

    fun navigate(args: JSONObject): String {
        if (!BrowserSession.isAlive) {
            return err("没有活跃的浏览器会话，请先调用 browser_open。")
        }
        val action = args.optString("action").trim().lowercase()
        when (action) {
            "back" -> {
                if (!BrowserSession.canGoBack()) return err("没有上一页可回退。")
                BrowserSession.goBack()
            }
            "forward" -> {
                if (!BrowserSession.canGoForward()) return err("没有下一页可前进。")
                BrowserSession.goForward()
            }
            "reload" -> BrowserSession.reload()
            "goto" -> {
                val url = args.optString("url").trim()
                if (url.isBlank()) return err("action=goto 时必须提供 url。")
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    return err("url 必须以 http:// 或 https:// 开头")
                }
                val done = java.util.concurrent.CountDownLatch(1)
                main.post {
                    runCatching { BrowserSession.load(url) }
                    done.countDown()
                }
                done.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            else -> return err("action 必须是 back / forward / reload / goto 之一。")
        }

        Thread.sleep(args.optInt("settle_ms", 1200).coerceIn(0, 8000).toLong())
        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("action", action)
            put("url", st.url)
            put("title", st.title)
            put("loading", st.loading)
            put("can_go_back", BrowserSession.canGoBack())
            put("can_go_forward", BrowserSession.canGoForward())
        })
    }

    // ---------------- 搜索（像真人一样直接搜） ----------------

    /**
     * 把一句话变成搜索结果页。
     *
     * 用 Bing 国内站：HTML 结构稳定、无登录墙、移动 UA 下结果页可直接点。
     * 搜索词一律 URL 编码，避免空格/中文被截断。
     */
    private fun searchUrlFor(query: String): String {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        return "https://cn.bing.com/search?q=$q&form=QBLH"
    }

    fun search(args: JSONObject): String {
        val query = args.optString("query").trim().ifBlank { args.optString("q").trim() }
        if (query.isEmpty()) return err("query 不能为空")
        val reuse = JSONObject().put("url", searchUrlFor(query))
        return open(reuse)
    }

    // ---------------- 滚动 ----------------

    fun scroll(args: JSONObject): String {
        if (!BrowserSession.isAlive) return err("没有活跃的浏览器会话，请先调用 browser_open。")
        val direction = args.optString("direction", "down").trim().lowercase()
        val amount = args.optInt("amount", 0)
        val raw = when (direction) {
            "top", "bottom" -> BrowserSession.scrollEdge(direction == "bottom")
            "up", "down", "left", "right" -> {
                val step = if (amount > 0) amount.coerceIn(50, 5000) else 700
                when (direction) {
                    "up" -> BrowserSession.scrollBy(0, -step)
                    "down" -> BrowserSession.scrollBy(0, step)
                    "left" -> BrowserSession.scrollBy(-step, 0)
                    else -> BrowserSession.scrollBy(step, 0)
                }
            }
            else -> return err("direction 必须是 up / down / left / right / top / bottom 之一。")
        }
        if (raw == null) return err("滚动失败（页面可能还没加载完）")
        return ok(JSONObject().apply {
            put("direction", direction)
            put("position", raw)
            put("hint", "若 position.y 已接近 height - viewport，说明到底了，换个思路或点下一页。")
        })
    }

    // ---------------- 缩放 ----------------

    fun zoom(args: JSONObject): String {
        if (!BrowserSession.isAlive) return err("没有活跃的浏览器会话，请先调用 browser_open。")
        val action = args.optString("action", "").trim().lowercase()
        val current = BrowserSession.pageZoom()
        val target = when (action) {
            "in", "zoom_in", "放大" -> current + 25
            "out", "zoom_out", "缩小" -> current - 25
            "reset", "重置" -> 100
            "set", "level" -> args.optInt("level", 100)
            else -> args.optInt("level", 0).takeIf { it > 0 } ?: return err(
                "action 必须是 in / out / reset / set（set 需带 level=50..250）。"
            )
        }
        val applied = BrowserSession.setPageZoom(target)
        return ok(JSONObject().apply {
            put("zoom_percent", applied)
            put("note", "页面缩放已即时生效，不重新加载，棋盘/表单状态不会丢。")
        })
    }

    // ---------------- 返回 / 前进 / 刷新 ----------------

    private fun nav(action: String, args: JSONObject): String {
        if (!BrowserSession.isAlive) return err("没有活跃的浏览器会话，请先调用 browser_open。")
        when (action) {
            "back" -> {
                if (!BrowserSession.canGoBack()) {
                    return ok(JSONObject().put("action", "back").put("moved", false)
                        .put("note", "已经在最早的页面，退无可退。"))
                }
                BrowserSession.goBack()
            }
            "forward" -> {
                if (!BrowserSession.canGoForward()) {
                    return ok(JSONObject().put("action", "forward").put("moved", false)
                        .put("note", "没有可前进的历史。"))
                }
                BrowserSession.goForward()
            }
            "reload" -> BrowserSession.reload()
        }
        Thread.sleep(args.optInt("settle_ms", 900).coerceIn(0, 8000).toLong())
        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("action", action)
            put("moved", true)
            put("url", st.url)
            put("title", st.title)
            put("loading", st.loading)
        })
    }

    // ---------------- 坐标点击（canvas 游戏、地图、棋盘） ----------------

    /**
     * 按坐标点击。给 canvas 类页面用：这类页面里没有可选的 DOM 元素，
     * 只有一块画布，落子在哪个交叉点完全由 x/y 决定。
     */
    fun clickAt(args: JSONObject): String {
        if (!BrowserSession.isAlive) return err("没有活跃的浏览器会话，请先调用 browser_open。")
        val x = args.optInt("x", -1)
        val y = args.optInt("y", -1)
        if (x < 0 || y < 0) return err("x / y 必须是 >= 0 的整数（页面 CSS 像素坐标）。")
        val hit = BrowserSession.clickAt(x, y) ?: return err("坐标点击执行失败")
        Thread.sleep(args.optInt("settle_ms", 500).coerceIn(0, 6000).toLong())
        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("x", x)
            put("y", y)
            put("hit", hit)
            put("url", st.url)
            put("title", st.title)
        })
    }

    // ---------------- 与人接力（人一步、我一步） ----------------

    /**
     * 等人类在这张页面上动手，然后把「他点了哪里」回报给 AI。
     *
     * 典型用法（下棋 / 弹窗确认 / 滑块验证）：
     *   AI: browser_wait_user  → 人下完一子
     *   AI: browser_screenshot → 看清新局面
     *   AI: browser_click_xy   → 自己下
     *   AI: 再次 browser_wait_user
     *
     * 这里用「人类触摸计数」而不是 DOM 变化来判断：canvas 棋盘的 DOM 基本不动，
     * 只有触摸事件是可靠信号。
     */
    fun waitUser(args: JSONObject): String {
        if (!BrowserSession.isAlive) return err("没有活跃的浏览器会话，请先调用 browser_open。")
        val timeoutSec = args.optInt("timeout_seconds", 60).coerceIn(1, 300)
        val resetFirst = args.optBoolean("reset", true)
        if (resetFirst) BrowserSession.resetHumanTouches()

        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            if (BrowserSession.humanTouches() > 0) {
                val at = BrowserSession.lastHumanTouchAt()
                val (tx, ty) = BrowserSession.lastHumanTouchXY()
                val st = BrowserSession.state()
                return ok(JSONObject().apply {
                    put("human_acted", true)
                    put("touch_x", tx.toInt())
                    put("touch_y", ty.toInt())
                    put("waited_ms", timeoutSec * 1000L - (deadline - System.currentTimeMillis()))
                    put("human_waiting", System.currentTimeMillis() - at < 1500)
                    put("url", st.url)
                    put("title", st.title)
                    put("note", "人已经在这张页面上操作过了。下一步通常先截图确认局面，再决定自己怎么走。")
                })
            }
            Thread.sleep(250)
        }
        val st = BrowserSession.state()
        return ok(JSONObject().apply {
            put("human_acted", false)
            put("timeout_seconds", timeoutSec)
            put("url", st.url)
            put("title", st.title)
            put("note", "这段时间人没有操作。可以继续看页面、或者用 browser_handoff 明确请他接手。")
        })
    }

    // ---------------- 注册 ----------------

    fun register(registry: ToolRegistry) {
        registry.register("browser_search") { args -> search(args) }
        registry.register("browser_scroll") { args -> scroll(args) }
        registry.register("browser_zoom") { args -> zoom(args) }
        registry.register("browser_back") { args -> nav("back", args) }
        registry.register("browser_forward") { args -> nav("forward", args) }
        registry.register("browser_reload") { args -> nav("reload", args) }
        registry.register("browser_click_xy") { args -> clickAt(args) }
        registry.register("browser_wait_user") { args -> waitUser(args) }
        registry.register("browser_open") { args -> open(args) }
        registry.register("browser_poll") { args -> poll(args) }
        registry.register("browser_handoff") { args -> handoff(args) }
        registry.register("browser_close") { args -> close(args) }
        registry.register("browser_read") { args -> read(args) }
        registry.register("browser_click") { args -> click(args) }
        registry.register("browser_type") { args -> type(args) }
        registry.register("browser_find") { args -> find(args) }
        registry.register("browser_screenshot") { args -> screenshot(args) }
        registry.register("browser_navigate") { args -> navigate(args) }
    }
}

/**
 * ChatActivity 实现这个接口，给 BrowserTools 提供「界面能力」。
 *
 * 之所以用接口而不是直接依赖 ChatActivity，是为了让 ai 包不反向依赖
 * 具体的 Activity 实现，后面换成别的界面也不用改工具代码。
 */
interface BrowserSlotProvider {
    /** 确保 WebView 已挂到布局上（幂等）。返回是否成功。 */
    fun ensureBrowserAttached(): Boolean

    /** 弹窗问用户是否接手页面。回调在主线程。 */
    fun askUserToTakeOver(reason: String, onResult: (Boolean) -> Unit)
}