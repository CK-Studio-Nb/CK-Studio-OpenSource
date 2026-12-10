package com.agentpad.workspace

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.ChatStore
import com.agentpad.workspace.data.ChatStore.apiProfiles
import com.agentpad.workspace.ui.AColors
import com.agentpad.workspace.ui.AgentCard
import com.agentpad.workspace.ui.AgentTheme
import com.agentpad.workspace.ui.SectionLabel
import com.agentpad.workspace.ui.SubPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * API 与模型配置页。
 *
 * ⚠ 2026-12-06 重写：这一页原来是全工程唯一还在用原生 View（LinearLayout / TextView /
 *   android.widget.Switch）加硬编码颜色（#F6F4EF / #10131A / #7D8492）的页面：
 *   切主题不跟着变、圆角与间距和别的页对不上、按钮是自绘背景图。
 *   现在整页改成 Compose + SubPage / AgentCard / AColors，和记忆、主题、技能等子页
 *   用同一套视觉语言与同一份色板。
 *
 * 功能一个没减：
 *   1. 配置列表（内置渠道 / 官方模型 hub / 自建配置），当前使用的带「✓ 使用中」
 *   2. 新建、编辑（名称 / Base URL / Key / 模型 + 拉取模型列表）、删除
 *   3. 选模型：hub 走 token 拉 /models 并显示输入价、输出价；内置渠道有 fixedModels
 *      就本地列，不联网；自建配置拉 $url/models
 *   4. 思考过程回传上下文开关
 *   5. 多子智能体代理协调开关
 */
class ApiConfigActivity : ComponentActivity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { AgentTheme { Content() } }
    }

    @Composable
    private fun Content() {
        val ctx = this@ApiConfigActivity
        val scope = rememberCoroutineScope()

        var tick by remember { mutableStateOf(0) }
        var status by remember { mutableStateOf("") }
        var reasonOn by remember { mutableStateOf(ChatStore.reasoningInContext(ctx)) }
        var subAgentsOn by remember { mutableStateOf(ChatStore.subAgentsEnabled(ctx)) }

        var showNew by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf<JSONObject?>(null) }
        var pickTarget by remember { mutableStateOf<JSONObject?>(null) }
        var pickItems by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
        var pickBusy by remember { mutableStateOf(false) }
        var pickErr by remember { mutableStateOf("") }
        var confirmDelete by remember { mutableStateOf<JSONObject?>(null) }

        val profiles = remember(tick) { ChatStore.apiProfiles(ctx) }
        val activeId = remember(tick) { ChatStore.activeProfileId(ctx) }

        fun applyModel(profile: JSONObject, name: String) {
            if (profile.optBoolean("hub", false)) ChatStore.saveHubModel(ctx, name)
            ChatStore.updateProfile(
                ctx, profile.optString("id"), profile.optString("name"),
                profile.optString("url"), profile.optString("key"), name,
            )
            status = "已选模型：$name"
            tick++
            pickTarget = null
        }

        SubPage(
            title = "API 配置",
            subtitle = "管理你的模型服务配置",
            onBack = { finish() },
        ) {
            if (status.isNotBlank()) {
                Text(
                    status,
                    fontSize = 12.sp,
                    color = AColors.Muted,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                )
            }

            SectionLabel("配置")
            profiles.forEachIndexed { index, profile ->
                if (index > 0) Spacer(Modifier.height(8.dp))
                ProfileCard(
                    profile = profile,
                    active = profile.optString("id") == activeId,
                    onUse = {
                        ChatStore.setActiveProfileId(ctx, profile.optString("id"))
                        status = "已切换到「${profile.optString("name")}」"
                        tick++
                    },
                    onPickModel = {
                        pickTarget = profile
                        pickItems = emptyList()
                        pickErr = ""
                        pickBusy = true
                        scope.launch {
                            val r = loadModels(profile)
                            pickItems = r.first
                            pickErr = r.second
                            pickBusy = false
                        }
                    },
                    onEdit = { editing = profile },
                    onDelete = { confirmDelete = profile },
                    onWallet = {
                        startActivity(android.content.Intent(ctx, WalletActivity::class.java))
                    },
                )
            }

            Spacer(Modifier.height(10.dp))
            AgentCard(padding = 0.dp, onClick = { showNew = true }) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "＋ 新建配置",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AColors.Accent,
                        modifier = Modifier.weight(1f),
                    )
                    Text("自建 URL / Key", fontSize = 12.sp, color = AColors.Muted)
                }
            }

            SectionLabel("对话行为")
            AgentCard(padding = 0.dp) {
                SwitchRow(
                    title = "思考过程回传上下文",
                    desc = "将 AI 的思考内容加入后续请求上下文（思考过程始终本地保存）",
                    checked = reasonOn,
                    onChange = {
                        reasonOn = it
                        ChatStore.saveReasoningInContext(ctx, it)
                        status = if (it) "已开启：思考回传上下文" else "已关闭：思考仅本地保存"
                    },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(AColors.LineSoft))
                SwitchRow(
                    title = "多子智能体代理协调",
                    desc = "开启后 AI 可把互不依赖的子任务并行派发给最多 " +
                        "${com.agentpad.workspace.ai.SubAgentRunner.MAX_CONCURRENCY} 个子代理：" +
                        "各自带完整工具链独立跑完，只回传结论摘要，中间过程不占主对话上下文。" +
                        "关闭时 subagent_run / subagent_parallel 两个工具对模型完全不可见。" +
                        "改完下一轮对话生效。",
                    checked = subAgentsOn,
                    onChange = {
                        subAgentsOn = it
                        ChatStore.saveSubAgentsEnabled(ctx, it)
                        status = if (it) "已开启：多子智能体代理协调（下一轮对话生效）"
                        else "已关闭：多子智能体代理协调"
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                "配置改动即时生效；模型列表来自各配置的 /models 接口。",
                fontSize = 11.sp,
                color = AColors.Faint,
                modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp),
            )
        }

        // ---------------- 新建 ----------------
        if (showNew) {
            var name by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { showNew = false },
                title = { Text("新建配置") },
                text = {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("配置名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val n = name.trim()
                        if (n.isEmpty()) {
                            status = "必须填写配置名称"
                            return@TextButton
                        }
                        val newId = ChatStore.createProfile(ctx, n)
                        ChatStore.setActiveProfileId(ctx, newId)
                        status = "已创建「$n」，请补全配置信息"
                        tick++
                        showNew = false
                        apiProfiles(ctx).firstOrNull { it.optString("id") == newId }?.let { editing = it }
                    }) { Text("创建") }
                },
                dismissButton = { TextButton(onClick = { showNew = false }) { Text("取消") } },
            )
        }

        // ---------------- 编辑 ----------------
        editing?.let { profile ->
            EditDialog(
                profile = profile,
                onDismiss = { editing = null },
                onSave = { n, u, k, m ->
                    ChatStore.updateProfile(ctx, profile.optString("id"), n, u, k, m)
                    status = "配置已保存"
                    tick++
                    editing = null
                },
                fetch = { u, k -> loadPlainModels(u, k) },
            )
        }

        // ---------------- 选模型 ----------------
        pickTarget?.let { profile ->
            AlertDialog(
                onDismissRequest = { pickTarget = null },
                title = {
                    Text(if (profile.optBoolean("hub", false)) "选择官方模型（按用量计费）" else "选择模型")
                },
                text = {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        when {
                            pickBusy -> Text("获取模型列表…", fontSize = 13.sp, color = AColors.Muted)
                            pickErr.isNotBlank() -> Text("获取失败：$pickErr", fontSize = 13.sp, color = AColors.Danger)
                            pickItems.isEmpty() -> Text("没有返回可用模型", fontSize = 13.sp, color = AColors.Muted)
                            else -> pickItems.forEach { item ->
                                val name = item.first
                                val label = item.second
                                val current = name == profile.optString("model")
                                Box(
                                    Modifier.fillMaxWidth()
                                        .clickable { applyModel(profile, name) }
                                        .padding(vertical = 10.dp),
                                ) {
                                    Text(
                                        (if (current) "✓ " else "") + label,
                                        fontSize = 13.sp,
                                        color = if (current) AColors.Success else AColors.Ink,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { pickTarget = null }) { Text("关闭") } },
            )
        }

        // ---------------- 删除确认 ----------------
        confirmDelete?.let { profile ->
            AlertDialog(
                onDismissRequest = { confirmDelete = null },
                title = { Text("删除配置") },
                text = { Text("确定删除「${profile.optString("name")}」？") },
                confirmButton = {
                    TextButton(onClick = {
                        ChatStore.deleteProfile(ctx, profile.optString("id"))
                        status = "已删除"
                        tick++
                        confirmDelete = null
                    }) { Text("删除", color = AColors.Danger) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
            )
        }
    }

    // ---------------- 组件 ----------------

    @Composable
    private fun ProfileCard(
        profile: JSONObject,
        active: Boolean,
        onUse: () -> Unit,
        onPickModel: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
        onWallet: () -> Unit,
    ) {
        val builtin = profile.optBoolean("builtin", false)
        val hub = profile.optBoolean("hub", false)
        val model = profile.optString("model").ifBlank { "未选择" }
        val subtitle = when {
            // ⚠ 只剩「官方模型」一个内置渠道，文案不能写成「内置免费服务」。
            hub -> "官方模型（按余额计费） · $model"
            builtin -> "内置渠道 · 模型：$model"
            else -> "$model · ${profile.optString("url")}"
        }
        AgentCard(
            padding = 14.dp,
            background = if (active) AColors.AccentGhost else AColors.Surface,
            border = if (active) AColors.AccentSoft else AColors.LineSoft,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    profile.optString("name"),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AColors.Ink,
                    modifier = Modifier.weight(1f),
                )
                if (active) {
                    Text("✓ 使用中", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = AColors.Success)
                }
            }
            Text(subtitle, fontSize = 11.sp, color = AColors.Muted, modifier = Modifier.padding(top = 4.dp))
            Row(
                Modifier.padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!active) Chip("使用", onUse)
                if (hub) {
                    Chip("选模型", onPickModel)
                    Chip("充值", onWallet)
                } else if (builtin) {
                    Chip("选模型", onPickModel)
                } else {
                    Chip("编辑", onEdit)
                    Chip("选模型", onPickModel)
                    Chip("删除", onDelete, danger = true)
                }
            }
        }
    }

    /** 小胶囊按钮。⚠ 不能套 AgentCard：它内部强制 fillMaxWidth()，会把按钮撑满整行。 */
    @Composable
    private fun Chip(text: String, onClick: () -> Unit, danger: Boolean = false) {
        Box(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(if (danger) AColors.DangerSoft else AColors.SurfaceAlt)
                .clickable { onClick() }
                .padding(horizontal = 14.dp, vertical = 7.dp),
        ) {
            Text(
                text,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (danger) AColors.Danger else AColors.Ink,
            )
        }
    }

    @Composable
    private fun SwitchRow(
        title: String,
        desc: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink)
                Text(desc, fontSize = 11.sp, color = AColors.Muted, modifier = Modifier.padding(top = 4.dp))
            }
            Switch(
                checked = checked,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = AColors.Accent),
            )
        }
    }

    @Composable
    private fun EditDialog(
        profile: JSONObject,
        onDismiss: () -> Unit,
        onSave: (String, String, String, String) -> Unit,
        fetch: suspend (String, String) -> List<String>,
    ) {
        val scope = rememberCoroutineScope()
        var name by remember { mutableStateOf(profile.optString("name")) }
        var url by remember { mutableStateOf(profile.optString("url")) }
        var key by remember { mutableStateOf(profile.optString("key")) }
        var model by remember { mutableStateOf(profile.optString("model")) }
        var fetched by remember { mutableStateOf<List<String>>(emptyList()) }
        var fetching by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("编辑配置") },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("配置名称") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    OutlinedTextField(
                        value = url, onValueChange = { url = it },
                        label = { Text("Base URL") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    OutlinedTextField(
                        value = key, onValueChange = { key = it },
                        label = { Text("API Key") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    OutlinedTextField(
                        value = model, onValueChange = { model = it },
                        label = { Text("模型") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = {
                            fetching = true
                            scope.launch {
                                fetched = fetch(url.trim().trimEnd('/'), key.trim())
                                fetching = false
                            }
                        },
                    ) {
                        Text(if (fetching) "获取中…" else "获取模型列表", fontSize = 13.sp)
                    }
                    fetched.forEach { m ->
                        Box(
                            Modifier.fillMaxWidth()
                                .clickable { model = m }
                                .padding(vertical = 8.dp),
                        ) {
                            Text(m, fontSize = 13.sp, color = AColors.Ink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onSave(name.trim(), url.trim(), key.trim(), model.trim())
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        )
    }

    // ---------------- 网络 ----------------

    /**
     * 拉模型列表，返回 (模型名 → 展示文案, 错误)。
     *  - hub（官方）：token 鉴权，带 in_price_per_1m / out_price_per_1m 售价。
     *    ⚠ 网关不返回缓存价，所以这里也不拼缓存价位，避免出现 ¥0 误导。
     *  - builtin：有 fixedModels 就用本地清单，不联网。
     *  - 自建：$url/models，只显示模型名。
     */
    private suspend fun loadModels(profile: JSONObject): Pair<List<Pair<String, String>>, String> {
        val fixed = profile.optJSONArray("fixedModels")
        if (fixed != null && fixed.length() > 0) {
            val items = buildList {
                for (i in 0 until fixed.length()) {
                    val m = fixed.optString(i)
                    if (m.isNotBlank()) add(m to m)
                }
            }
            if (items.isNotEmpty()) return items to ""
        }
        val hub = profile.optBoolean("hub", false)
        val base = if (hub) ChatStore.HUB_BASE else profile.optString("url").trim().trimEnd('/')
        val key = if (hub) com.agentpad.workspace.data.UserStore.token(this@ApiConfigActivity)
        else profile.optString("key").trim()
        if (base.isBlank() || key.isBlank()) {
            return emptyList<Pair<String, String>>() to
                (if (hub) "官方模型需要先登录（计费绑定账号）" else "该配置缺少 Base URL 或 Key")
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val c = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 20000
                    setRequestProperty("Authorization", "Bearer $key")
                }
                if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val arr = json.optJSONObject("data")?.optJSONArray("data") ?: json.optJSONArray("data")
                val items = buildList {
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val m = o.optString("id")
                        if (m.isBlank()) continue
                        if (!hub) {
                            add(m to m)
                            continue
                        }
                        val ip = o.optDouble("in_price_per_1m", 0.0)
                        val op = o.optDouble("out_price_per_1m", 0.0)
                        val price = when {
                            ip > 0 && op > 0 -> "   （输入¥%g / 输出¥%g，每百万 token）".format(ip, op)
                            ip > 0 -> "   （输入¥%g，每百万 token）".format(ip)
                            op > 0 -> "   （输出¥%g，每百万 token）".format(op)
                            else -> ""
                        }
                        add(m to (m + price))
                    }
                }
                items
            }.fold(
                onSuccess = { it to "" },
                onFailure = { emptyList<Pair<String, String>>() to (it.message ?: "网络错误") },
            )
        }
    }

    /** 编辑框里的「获取模型列表」：只取模型名，点选后填进「模型」输入框。 */
    private suspend fun loadPlainModels(baseUrl: String, key: String): List<String> {
        if (baseUrl.isBlank() || key.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            runCatching {
                val c = (URL("$baseUrl/models").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("Authorization", "Bearer $key")
                }
                if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
                val arr = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("data")
                buildList {
                    if (arr != null) for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("id")
                            ?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}