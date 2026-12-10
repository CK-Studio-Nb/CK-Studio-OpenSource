// 持久化浏览器会话 —— 「AI 后台渲染 + 随时交给用户」的核心。
//
// 【核心约束：WebView 永不搬家】
//   WebView 的渲染状态（WebGL context、JS 堆、滚动位置、表单已填内容、
//   验证码进度）全部绑定在 View 对象上。只要不 removeView / 不改父容器，
//   状态就永远不丢。反过来，任何一次 removeView 都会让 Chromium 收到
//   onWindowVisibilityChanged(INVISIBLE)，requestAnimationFrame 立刻停摆。
//
//   所以这里只做两件事：
//     1. attach(slot)  —— 把 WebView 挂进 ai_browser_slot，仅一次
//     2. 其余全是状态查询 + JS 读取
//   「藏 / 露」由 ChatActivity 用 bringToFront 调整 z 序完成，与这里无关。
//
// 【线程】
//   WebView 的所有操作必须在主线程。AI 工具跑在后台线程，
//   所以这里统一 post 到主线程再阻塞等结果。

package com.agentpad.workspace.ai

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 一次持久化浏览会话的可观测状态。
 *
 * @param alive      是否已创建
 * @param url        当前页面 URL（随重定向更新）
 * @param title      当前页面标题
 * @param loading    是否还在加载中
 * @param handed     控制权是否在用户手上
 * @param challenge  最近一次正文是否像人机验证页
 * @param textLength 最近一次抓到的正文长度
 */
data class BrowserState(
    val alive: Boolean,
    val url: String,
    val title: String,
    val loading: Boolean,
    val handed: Boolean,
    val challenge: Boolean,
    val textLength: Int,
)

object BrowserSession {

    private val main = Handler(Looper.getMainLooper())

    private var webView: WebView? = null
    private var slotContainer: FrameLayout? = null

    @Volatile private var currentUrl: String = ""
    @Volatile private var currentTitle: String = ""
    @Volatile private var loading: Boolean = false
    @Volatile private var progress: Int = 0
    @Volatile private var lastText: String = ""
    @Volatile private var handedToUser: Boolean = false

    // ---------------- 人类操作观测（人机共玩） ----------------
    // 用户在这张页面上每按一次屏幕都会计数，AI 用 humanTouches()/lastHumanTouch
    // 判断「现在是不是人在下棋」，从而实现「AI 一步 → 人一步 → AI 再接」。
    private val humanTouches = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastHumanAt: Long = 0L
    @Volatile private var lastHumanX: Float = 0f
    @Volatile private var lastHumanY: Float = 0f
    @Volatile private var pageZoomPercent: Int = 100
    @Volatile private var lastChallenge: Boolean = false

    /** 用户点了「交给 AI」后置位，AI 下次 poll 消费一次。 */
    @Volatile private var userReturned: Boolean = false
    @Volatile private var handoffReason: String = ""

    /** 主文档加载完成的信号（每次 load 重置）。 */
    @Volatile private var pageDoneLatch: CountDownLatch = CountDownLatch(0)

    /** 页面进度 / 标题变化时回调给 Activity 刷新顶栏。 */
    @Volatile var onUiStateChanged: (() -> Unit)? = null

    val isAlive: Boolean get() = webView != null

    fun state(): BrowserState = BrowserState(
        alive = webView != null,
        url = currentUrl,
        title = currentTitle,
        loading = loading,
        handed = handedToUser,
        challenge = lastChallenge,
        textLength = lastText.length,
    )

    /** 当前加载进度 0-100，给顶栏进度条用。 */
    fun progressPercent(): Int = progress

    /**
     * 把 WebView 挂进 slot。**必须主线程**，且只在首次真正创建 WebView。
     *
     * 幂等：如果 WebView 已存在但父容器变了（Activity 重建），
     * 会重新挂一次 —— 这是唯一允许的「搬家」场景，因为旧容器已经没了。
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun attach(slot: FrameLayout) {
        slotContainer = slot
        webView?.let { wv ->
            if (wv.parent !== slot) {
                (wv.parent as? ViewGroup)?.removeView(wv)
                slot.addView(wv, frameParams())
            }
            return
        }
        val ctx: Context = slot.context
        val wv = WebView(ctx)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            // 显式打开缩放：AI 与人都能放大看不清的页面（textZoom 才真正生效）
            setSupportZoom(true)
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // UA 用内核真实值，不写死
            userAgentString = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrDefault("")
            // 安全：不允许读本地文件、不许 file:// 提权
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            blockNetworkImage = false
        }
        wv.isVerticalScrollBarEnabled = false

        // 人类操作观测：只记录，不消费事件（返回 false 让 WebView 照常处理）。
        // 这样人和 AI 共用同一张页面时，AI 能知道「人刚刚点了哪里」。
        wv.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                event.actionMasked == android.view.MotionEvent.ACTION_UP
            ) {
                humanTouches.incrementAndGet()
                lastHumanAt = System.currentTimeMillis()
                lastHumanX = event.x
                lastHumanY = event.y
                onUiStateChanged?.invoke()
            }
            false
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                loading = true
                url?.let { currentUrl = it }
                onUiStateChanged?.invoke()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loading = false
                url?.let { currentUrl = it }
                currentTitle = view?.title.orEmpty()
                pageDoneLatch.countDown()
                onUiStateChanged?.invoke()
            }

            override fun onReceivedSslError(
                view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?,
            ) {
                // 证书有问题直接断，绝不 proceed —— 防止中间人篡改内容喂给 AI
                handler?.cancel()
                loading = false
                pageDoneLatch.countDown()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?,
            ): Boolean {
                // 只放行 http/https，其余（intent://、market:// 等）一律拦掉
                val s = request?.url?.toString().orEmpty()
                return !(s.startsWith("http://") || s.startsWith("https://"))
            }

            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?,
            ): WebResourceResponse? = null
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress = newProgress
                onUiStateChanged?.invoke()
            }

            // 弹窗一律吞掉，不让恶意页阻塞 UI 线程
            override fun onJsAlert(v: WebView?, u: String?, msg: String?, r: JsResult?): Boolean {
                r?.cancel(); return true
            }
            override fun onJsConfirm(v: WebView?, u: String?, msg: String?, r: JsResult?): Boolean {
                r?.cancel(); return true
            }
            override fun onJsPrompt(
                v: WebView?, u: String?, msg: String?, def: String?,
                r: android.webkit.JsPromptResult?,
            ): Boolean {
                r?.cancel(); return true
            }

            // 摄像头 / 麦克风 / 定位请求全部拒绝
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }
        }

        // 下载全部拦截，不落盘
        wv.setDownloadListener { _, _, _, _, _ -> }
        // 禁掉长按选中（用户接管时不想误触系统菜单）
        wv.setOnLongClickListener { false }

        slot.addView(wv, frameParams())
        webView = wv
    }

    private fun frameParams() = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
    )

    /**
     * 加载 URL。**必须主线程**。
     * loadUrl 立即返回，是否加载完由 pollText 自己等。
     */
    fun load(url: String) {
        val wv = webView ?: return
        currentUrl = url
        currentTitle = ""
        lastText = ""
        lastChallenge = false
        userReturned = false
        handoffReason = ""
        handedToUser = false
        progress = 0
        pageDoneLatch = CountDownLatch(1)
        loading = true
        onUiStateChanged?.invoke()
        wv.loadUrl(url, browserHeaders(wv))
    }

    /** 和 WebPageFetcher 一致的浏览器导航头。 */
    private fun browserHeaders(wv: WebView): Map<String, String> {
        val ua = wv.settings.userAgentString.orEmpty()
        val major = Regex("Chrome/(\\d+)").find(ua)?.groupValues?.get(1) ?: "131"
        return linkedMapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9," +
                "image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "none",
            "Sec-Fetch-User" to "?1",
            "Upgrade-Insecure-Requests" to "1",
            "sec-ch-ua" to "\"Chromium\";v=\"$major\", \"Not_A Brand\";v=\"24\", " +
                "\"Google Chrome\";v=\"$major\"",
            "sec-ch-ua-mobile" to "?1",
            "sec-ch-ua-platform" to "\"Android\"",
        )
    }

    /**
     * 等页面加载完（最多 [maxWaitMs]），读正文。
     *
     * AI 工具 `browser_poll` 的实现体，后台线程调用，
     * 内部切主线程 + 阻塞等待，对外同步。
     *
     * @return (正文, 是否像验证页)；会话不存在时 (null, false)
     */
    fun pollText(maxWaitMs: Long): Pair<String?, Boolean> {
        val wv = webView ?: return null to false
        runCatching { pageDoneLatch.await(maxWaitMs, TimeUnit.MILLISECONDS) }
        // 给 JS 一点时间把异步内容填进来
        Thread.sleep(POLL_SETTLE_MS)
        val text = readBodyText(wv) ?: return null to false
        lastText = text
        lastChallenge = looksLikeChallenge(text, currentTitle, currentUrl)
        return text to lastChallenge
    }

    /** 主线程同步读 document.body.innerText。 */
    private fun readBodyText(wv: WebView): String? {
        var out: String? = null
        val latch = CountDownLatch(1)
        main.post {
            runCatching {
                wv.evaluateJavascript(JS_EXTRACT_TEXT) { raw ->
                    out = decodeJsString(raw)
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        return if (latch.await(15, TimeUnit.SECONDS)) out else null
    }

    /** evaluateJavascript 返回值是 JSON 字面量，解一层。 */
    private fun decodeJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            org.json.JSONTokener(raw).nextValue() as? String ?: ""
        }.getOrDefault("")
    }

    // ---------- 控制权状态（真正的「藏/露」由 ChatActivity 的 z 序完成）----------

    /** 标记控制权已交给用户。仅改状态，不动 View。 */
    fun markHandedToUser(reason: String) {
        handedToUser = true
        handoffReason = reason
    }

    /** 用户点了「交给 AI」：清标记，置事件位，AI 下次 poll 会知道。 */
    fun markReturnedToAgent() {
        handedToUser = false
        userReturned = true
        webView?.let {
            currentUrl = it.url.orEmpty()
            currentTitle = it.title.orEmpty()
        }
    }

    /** AI 侧消费「用户已交还」事件（读一次就清）。 */
    fun consumeUserReturn(): Boolean {
        val v = userReturned
        userReturned = false
        return v
    }

    fun handoffReasonText(): String = handoffReason

    /** 销毁会话。改为顺序严格：先脱离树，再 stopLoading，最后 destroy。 */
    fun destroy() {
        val wv = webView ?: return
        runCatching {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.removeAllViews()
            wv.destroy()
        }
        webView = null
        slotContainer = null
        currentUrl = ""
        currentTitle = ""
        lastText = ""
        loading = false
        progress = 0
        handedToUser = false
        lastChallenge = false
        userReturned = false
        handoffReason = ""
    }

    // ---------- 导航（给 Agent 浏览器页与模型共用）----------

    fun canGoBack(): Boolean {
        var v = false
        val latch = CountDownLatch(1)
        main.post {
            v = runCatching { webView?.canGoBack() ?: false }.getOrDefault(false)
            latch.countDown()
        }
        return if (latch.await(5, TimeUnit.SECONDS)) v else false
    }

    fun canGoForward(): Boolean {
        var v = false
        val latch = CountDownLatch(1)
        main.post {
            v = runCatching { webView?.canGoForward() ?: false }.getOrDefault(false)
            latch.countDown()
        }
        return if (latch.await(5, TimeUnit.SECONDS)) v else false
    }

    fun goBack() = main.post { runCatching { webView?.goBack() } }

    fun goForward() = main.post { runCatching { webView?.goForward() } }

    fun reload() = main.post { runCatching { webView?.reload() } }

    fun currentUrl(): String = currentUrl

    fun currentTitle(): String = currentTitle

    // ------------------------------------------------------------------ //
    // 人类操作观测（人机共玩）
    // ------------------------------------------------------------------ //

    /** 当前这张页面上人类按过多少次屏幕（累计）。 */
    fun humanTouches(): Int = humanTouches.get()

    /** 把人类触摸计数归零，AI 接手时可以调用，之后只看新动作。 */
    fun resetHumanTouches() {
        humanTouches.set(0)
        lastHumanAt = 0L
    }

    /** 人类最后一次触摸的时间戳（毫秒），0 表示从没碰过。 */
    fun lastHumanTouchAt(): Long = lastHumanAt

    /** 人类最后一次触摸的页面坐标，配合 screenshot 判断他落在了哪个格子上。 */
    fun lastHumanTouchXY(): Pair<Float, Float> = lastHumanX to lastHumanY

    // ------------------------------------------------------------------ //
    // 滚动 / 缩放（把 AI 当成真人在用浏览器）
    // ------------------------------------------------------------------ //

    /** 滚动页面：dx / dy 为像素，正数向下/向右。返回滚动后的位置信息。 */
    fun scrollBy(dx: Int, dy: Int): String? {
        val wv = webView ?: return null
        val js = """
            (function(){
              try {
                window.scrollBy($dx, $dy);
                return JSON.stringify({
                  y: Math.round(window.scrollY),
                  x: Math.round(window.scrollX),
                  height: Math.round(document.body ? document.body.scrollHeight : 0),
                  viewport: Math.round(window.innerHeight)
                });
              } catch (e) { return null; }
            })();
        """
        return evalJs(wv, js)
    }

    /** 滚到顶部 / 底部。 */
    fun scrollEdge(bottom: Boolean): String? {
        val wv = webView ?: return null
        val target = if (bottom) "document.body.scrollHeight" else "0"
        val js = """
            (function(){
              try {
                window.scrollTo(0, $target);
                return JSON.stringify({
                  y: Math.round(window.scrollY),
                  height: Math.round(document.body ? document.body.scrollHeight : 0)
                });
              } catch (e) { return null; }
            })();
        """
        return evalJs(wv, js)
    }

    /**
     * 设置页面缩放百分比（50–250）。
     *
     * 用 WebSettings.textZoom 而不是 CSS zoom：textZoom 由内核重排，
     * 命中区域、图片、表单位置会一起缩放，点坐标仍然正确 ——
     * 这正是「页面太小看不清」时需要的效果，而不是只放大文字。
     */
    fun setPageZoom(percent: Int): Int {
        val clamped = percent.coerceIn(50, 250)
        main.post {
            runCatching { webView?.settings?.textZoom = clamped }
        }
        pageZoomPercent = clamped
        return clamped
    }

    /** 当前缩放百分比。 */
    fun pageZoom(): Int = pageZoomPercent

    /**
     * 按页面坐标点击（CSS 像素）。
     *
     * canvas 类页面（棋盘、地图、绘图板）没有可选 DOM 元素，只能按坐标打。
     * 这里同时派发 mouse 三连与 touch 两连，因为不同游戏只监听其中一种。
     * 返回命中的元素描述（标签#id@x,y），便于 AI 判断有没有打歪。
     */
    fun clickAt(x: Int, y: Int): String? {
        val wv = webView ?: return null
        val js = """
            (function(){
              try {
                var el = document.elementFromPoint($x, $y);
                if (!el) return 'MISS';
                var opts = {bubbles:true, cancelable:true, clientX:$x, clientY:$y, view:window};
                ['mousedown','mouseup','click'].forEach(function(t){
                  el.dispatchEvent(new MouseEvent(t, opts));
                });
                try {
                  var st = new TouchEvent('touchstart', {bubbles:true, cancelable:true,
                      touches:[new Touch({identifier:1, target:el, clientX:$x, clientY:$y})]});
                  el.dispatchEvent(st);
                  el.dispatchEvent(new TouchEvent('touchend', {bubbles:true, cancelable:true, touches:[]}));
                } catch (e) {}
                return (el.tagName || '') + (el.id ? '#' + el.id : '') + '@' + $x + ',' + $y;
              } catch (e) { return null; }
            })();
        """
        return evalJs(wv, js)
    }

    // ---------- 网页交互：元素列表 / 点击 / 输入 ----------

    /**
     * 列出页面上可交互的元素（链接、按钮、输入框、可点区域）。
     *
     * 实现要点：**给元素打 `data-agent-idx` 属性**，后续 click/type 用这个下标定位。
     * 不用 CSS selector 是因为真实网页的 selector 极不稳定（构建哈希、动态 id），
     * 而下标是我们自己刚打上去的，一轮内一定对得上。
     *
     * 只取可见元素（宽高 >= 4px 且未 display:none），最多 200 个 ——
     * 一屏能点的东西本来就没那么多，限制数量避免上下文爆炸。
     */
    fun listElements(): List<Map<String, String>> {
        val wv = webView ?: return emptyList()
        val raw = evalJs(wv, JS_LIST_ELEMENTS) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<Map<String, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += mapOf(
                    "idx" to o.optString("idx"),
                    "tag" to o.optString("tag"),
                    "type" to o.optString("type"),
                    "text" to o.optString("text"),
                    "placeholder" to o.optString("placeholder"),
                    "href" to o.optString("href"),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * 点击第 [idx] 个可交互元素。
     * @return null 表示成功；非 null 是错误说明。
     */
    fun clickElement(idx: Int): String? {
        val wv = webView ?: return "没有活跃的浏览器会话"
        val js = JS_CLICK.replace("__IDX__", idx.toString())
        val r = evalJs(wv, js) ?: return "执行点击脚本失败"
        return if (r == "OK") null else "找不到下标为 $idx 的元素（页面可能已刷新，请重新调用 browser_read 获取元素列表）"
    }

    /**
     * 往第 [idx] 个输入框里填文字。
     *
     * 用原生 value setter + 派发 input/change 事件 —— 直接 `e.value = x` 对
     * React / Vue 这类受控组件无效，它们监听的是 setter 和事件。
     *
     * @return null 表示成功；非 null 是错误说明。
     */
    fun typeIntoElement(idx: Int, text: String): String? {
        val wv = webView ?: return "没有活跃的浏览器会话"
        val literal = org.json.JSONObject.quote(text)
        val js = JS_TYPE.replace("__IDX__", idx.toString()).replace("__TEXT__", literal)
        val r = evalJs(wv, js) ?: return "执行输入脚本失败"
        return if (r == "OK") null else "找不到下标为 $idx 的元素（页面可能已刷新，请重新调用 browser_read 获取元素列表）"
    }

    /** 提取页面上所有 http(s) 链接（去重，最多 300 条）。 */
    fun listLinks(): List<Map<String, String>> {
        val wv = webView ?: return emptyList()
        val raw = evalJs(wv, JS_LIST_LINKS) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<Map<String, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += mapOf(
                    "text" to o.optString("text"),
                    "href" to o.optString("href"),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    /** 在当前页面按关键词查找元素（匹配文字 / placeholder / href），返回命中的下标。 */
    fun findElements(query: String): List<Map<String, String>> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return listElements().filter { e ->
            e["text"].orEmpty().lowercase().contains(q) ||
                e["placeholder"].orEmpty().lowercase().contains(q) ||
                e["href"].orEmpty().lowercase().contains(q)
        }
    }

    // ---------- 页面截图 ----------

    /**
     * 把当前视口截成 Bitmap。
     *
     * 用 `View.draw(Canvas)` 而不是 MediaProjection：不需要录屏权限，
     * 拿到的是 WebView 自己的渲染结果（不含系统状态栏），
     * 正好适合交给视觉模型看「这一屏长什么样」。
     *
     * @return null 表示 WebView 还没布局好或截图失败
     */
    fun captureScreenshot(): Bitmap? {
        val wv = webView ?: return null
        var bmp: Bitmap? = null
        val latch = CountDownLatch(1)
        main.post {
            runCatching {
                val w = wv.width
                val h = wv.height
                if (w > 0 && h > 0) {
                    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(b)
                    wv.draw(canvas)
                    bmp = b
                }
            }
            latch.countDown()
        }
        return if (latch.await(15, TimeUnit.SECONDS)) bmp else null
    }

    /** 主线程同步执行一段 JS，返回字符串结果。 */
    private fun evalJs(wv: WebView, js: String): String? {
        var out: String? = null
        val latch = CountDownLatch(1)
        main.post {
            runCatching {
                wv.evaluateJavascript(js) { raw ->
                    out = decodeJsString(raw)
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        return if (latch.await(15, TimeUnit.SECONDS)) out else null
    }

    // ---------- 验证页识别 ----------

    fun looksLikeChallenge(text: String, title: String, url: String): Boolean {
        val u = url.lowercase()
        if (u.contains("/cdn-cgi/challenge-platform")) return true
        if (u.contains("captcha")) return true
        if (u.contains("verify") && (u.contains("challenge") || u.contains("human"))) return true

        val t = title.lowercase()
        CHALLENGE_TITLE_HINTS.forEach { if (t.contains(it)) return true }

        val body = text.lowercase()
        CHALLENGE_BODY_HINTS.forEach { if (body.contains(it)) return true }

        if (text.length in 1..120) {
            val tiny = text.trim()
            if (tiny.contains("验证") || tiny.contains("稍候") || tiny.contains("等待")) return true
        }
        return false
    }

    private const val POLL_SETTLE_MS = 600L

    private val CHALLENGE_TITLE_HINTS = listOf(
        "just a moment", "attention required", "access denied",
        "安全验证", "人机验证", "验证中心", "正在验证",
    )

    private val CHALLENGE_BODY_HINTS = listOf(
        "verify you are human", "checking your browser",
        "checking if the site connection is secure",
        "enable javascript and cookies to continue", "unusual traffic",
        "请完成安全验证", "请完成下方验证", "拖动滑块", "点击完成验证",
        "请输入验证码", "人机身份验证", "访问过于频繁", "检测到异常流量",
        "cloudflare ray id", "cf-challenge", "ddos protection by",
    )

    private const val JS_EXTRACT_TEXT = """
        (function(){
          try {
            var b = document.body;
            if (!b) return '';
            var t = b.innerText || b.textContent || '';
            return t.replace(/[ \t]+/g, ' ').replace(/\n{3,}/g, '\n\n').trim();
          } catch (e) { return ''; }
        })();
    """

    /**
     * 列出可交互元素，并给每个打上 data-agent-idx。
     *
     * 选择器覆盖：链接、按钮、input/textarea/select、contenteditable、
     * 以及 role=button 的 div（现在很多站点的按钮就是 div）。
     * 过滤不可见的，最多 200 个。
     */
    private const val JS_LIST_ELEMENTS = """
        (function(){
          try {
            var sel = 'a[href], button, input, textarea, select, [role=button], [contenteditable=true], [onclick]';
            var nodes = document.querySelectorAll(sel);
            var out = [];
            var n = 0;
            for (var i = 0; i < nodes.length && n < 200; i++) {
              var e = nodes[i];
              var r = e.getBoundingClientRect();
              if (r.width < 4 || r.height < 4) continue;
              var st = window.getComputedStyle(e);
              if (!st || st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') continue;
              e.setAttribute('data-agent-idx', String(n));
              var txt = (e.innerText || e.value || e.getAttribute('aria-label') || e.title || '').replace(/\s+/g, ' ').trim();
              if (txt.length > 120) txt = txt.substring(0, 120);
              out.push({
                idx: String(n),
                tag: e.tagName.toLowerCase(),
                type: e.getAttribute('type') || '',
                text: txt,
                placeholder: e.getAttribute('placeholder') || '',
                href: e.getAttribute('href') || ''
              });
              n++;
            }
            return JSON.stringify(out);
          } catch (err) { return '[]'; }
        })();
    """

    /** 点击 data-agent-idx = __IDX__ 的元素。返回 "OK" 或 "MISS"。 */
    private const val JS_CLICK = """
        (function(){
          try {
            var e = document.querySelector('[data-agent-idx="__IDX__"]');
            if (!e) return 'MISS';
            try { e.scrollIntoView({block:'center'}); } catch (x) {}
            e.click();
            return 'OK';
          } catch (err) { return 'MISS'; }
        })();
    """

    /**
     * 往 data-agent-idx = __IDX__ 的元素填 __TEXT__（JSON 字面量）。
     *
     * 必须用原型上的原生 value setter 再派发 input/change，
     * 否则 React / Vue 的受控组件不会认这次赋值。
     */
    private const val JS_TYPE = """
        (function(){
          try {
            var e = document.querySelector('[data-agent-idx="__IDX__"]');
            if (!e) return 'MISS';
            var text = __TEXT__;
            e.focus();
            var proto = e.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype
                      : (e.tagName === 'INPUT' ? window.HTMLInputElement.prototype : null);
            if (proto && proto.value !== undefined) {
              var setter = Object.getOwnPropertyDescriptor(proto, 'value');
              if (setter && setter.set) setter.set.call(e, text); else e.value = text;
            } else {
              e.value = text;
              e.textContent = text;
            }
            e.dispatchEvent(new Event('input', {bubbles: true}));
            e.dispatchEvent(new Event('change', {bubbles: true}));
            return 'OK';
          } catch (err) { return 'MISS'; }
        })();
    """

    /** 提取页面上所有 http(s) 链接（去重，最多 300 条）。 */
    private const val JS_LIST_LINKS = """
        (function(){
          try {
            var nodes = document.querySelectorAll('a[href]');
            var seen = {};
            var out = [];
            for (var i = 0; i < nodes.length && out.length < 300; i++) {
              var e = nodes[i];
              var href = e.href || '';
              if (href.indexOf('http') !== 0) continue;
              if (seen[href]) continue;
              var r = e.getBoundingClientRect();
              if (r.width < 2 || r.height < 2) continue;
              seen[href] = 1;
              var txt = (e.innerText || e.getAttribute('aria-label') || e.title || '').replace(/\s+/g, ' ').trim();
              if (txt.length > 100) txt = txt.substring(0, 100);
              out.push({ text: txt, href: href });
            }
            return JSON.stringify(out);
          } catch (err) { return '[]'; }
        })();
    """
}