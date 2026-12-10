package com.agentpad.workspace

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.SkillStore
import com.agentpad.workspace.data.skills.InvalidSkillDir
import com.agentpad.workspace.data.skills.SkillAutoRouter
import com.agentpad.workspace.data.skills.SkillFrontmatterParser
import com.agentpad.workspace.data.skills.SkillMetadata
import com.agentpad.workspace.data.skills.SkillValidationException
import com.agentpad.workspace.data.skills.SkillValidator
import com.agentpad.workspace.data.skills.message
import com.agentpad.workspace.ui.*

/**
 * 技能（Skill）页 —— 照抄 RikkaHub 3.2.0 的
 * `ui/pages/extensions/skills/SkillsPage.kt` + `SkillsVM.kt` 的信息架构：
 *
 *   列表（name / description / 内置标记 / 开关 / 删除）
 *   + 无效目录分组（缺 SKILL.md、frontmatter 不全，单独列出供清理）
 *   + 三个入口：手动新建 / 从文件导入 / 从 GitHub 导入
 *   + 详情弹窗：SKILL.md 正文（去 frontmatter）+ 技能目录文件树
 *
 * 与原版的差别：原版是 Compose Navigation + Koin ViewModel，这里合成一个 Activity，
 * 状态用 mutableStateOf 直接持有；判定逻辑全部走 SkillManager（与源码同一套）。
 */
class SkillsActivity : ComponentActivity() {

    private var tick by mutableStateOf(0)

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    /** 从文件导入：zip 或裸 SKILL.md 都走 SkillStore.importBytes。 */
    private val pickFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            val bytes = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null) {
                runOnUiThread { toast("读取文件失败") }
                return@Thread
            }
            val err = SkillStore.importBytes(this@SkillsActivity, bytes)
            runOnUiThread {
                toast(err ?: "技能已导入并启用")
                if (err == null) tick++
            }
        }.start()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { AgentTheme { Content() } }
    }

    @Composable
    private fun Content() {
        val skills = remember(tick) { SkillStore.all(this@SkillsActivity) }
        val invalid = remember(tick) { SkillStore.invalid(this@SkillsActivity) }

        var query by remember { mutableStateOf("") }
        var detail by remember { mutableStateOf<SkillMetadata?>(null) }
        var deleteTarget by remember { mutableStateOf<SkillMetadata?>(null) }
        var invalidTarget by remember { mutableStateOf<InvalidSkillDir?>(null) }
        var showAdd by remember { mutableStateOf(false) }
        var showGithub by remember { mutableStateOf(false) }
        var activationTarget by remember { mutableStateOf<SkillMetadata?>(null) }
        // 自动匹配总开关：默认开。关掉后只能靠唤醒词或模型主动 use_skill。
        var autoRoute by remember { mutableStateOf(SkillAutoRouter.isEnabled(this@SkillsActivity)) }
        var showDiag by remember { mutableStateOf(false) }
        // 两级折叠（2026-12-06）：
        //   一级：内置技能整块默认收起，只留一行「内置技能 · N」；
        //   二级：展开后露出 11 个分区标题，每个分区各自展开/收起自己的技能卡片。
        // 搜索时强制全部展开，否则搜出来的东西藏在折叠里等于没搜。
        var builtinExpanded by remember { mutableStateOf(false) }
        var expandedCats by remember { mutableStateOf(setOf<String>()) }

        val filtered = if (query.isBlank()) skills else skills.filter {
            it.name.contains(query, true) || it.description.contains(query, true)
        }
        // 分组：内置（随 App 打包，只读）与后天添加（用户导入/自己做的），
        // 混在一列里会分不清哪些是自带的、哪些是自己加的。
        val builtinCount = skills.count { it.builtin }
        val customCount = skills.size - builtinCount
        val builtinFiltered = filtered.filter { it.builtin }
        val customFiltered = filtered.filter { !it.builtin }
        val enabledCount = skills.count { SkillStore.isEnabled(this@SkillsActivity, it.name) }

        SubPage(
            "技能",
            "内置 $builtinCount · 我的 $customCount · 已启用 $enabledCount / 共 ${skills.size} 个",
            onBack = { finish() }, scrollable = false,
        ) {

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EntryChip("手动新建", Icons.Outlined.Add) { showAdd = true }
                EntryChip("从文件导入", Icons.Outlined.Description) {
                    pickFile.launch(
                        arrayOf(
                            "text/*", "application/zip",
                            "application/x-zip-compressed", "application/octet-stream",
                        )
                    )
                }
                EntryChip("从 GitHub 导入", Icons.Outlined.Description) { showGithub = true }
                EntryChip("自检", Icons.Outlined.WarningAmber) { showDiag = true }
            }

            Spacer(Modifier.height(12.dp))

            // 自动匹配：技能「导入即生效」的总开关。
            // 关掉后不再做本地意图匹配，只能靠唤醒词或模型主动 use_skill。
            AgentCard(padding = 12.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "自动匹配",
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                        )
                        Text(
                            if (autoRoute) {
                                "导入即生效：按你这轮的话自动加载相关技能，不用喊唤醒词"
                            } else {
                                "已关闭：只有喊唤醒词、或模型主动调用时才会用技能"
                            },
                            fontSize = 11.sp, color = AColors.Muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Switch(
                        checked = autoRoute,
                        onCheckedChange = { v ->
                            autoRoute = v
                            SkillAutoRouter.setEnabled(this@SkillsActivity, v)
                            toast(if (v) "自动匹配已开启" else "自动匹配已关闭")
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AColors.Accent,
                        ),
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (skills.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索技能名或描述", fontSize = 13.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }

            if (skills.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    EmptyState(
                        Icons.Outlined.Description,
                        "还没有技能",
                        "技能是一份 SKILL.md 操作手册（带 name / description frontmatter）。\n" +
                            "从文件或 GitHub 导入，或直接在对话里让 AI 做一个。",
                    )
                }
                return@SubPage
            }

            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // ---- 第一组：内置技能（两级折叠）----
                // 一级：默认只显示「内置技能 · N」一行；点开出现 11 个分区标题。
                // 二级：每个分区标题可单独展开，只列出该分区的技能卡片。
                if (builtinFiltered.isNotEmpty()) {
                    val searching = query.isNotBlank()
                    val groups = builtinFiltered
                        .groupBy { it.category.ifBlank { "其他" } }
                        .toList()
                        .sortedWith(compareBy({ com.agentpad.workspace.data.skills.SkillCategories.orderOf(it.first) }, { it.first }))
                    val expandedNow = builtinExpanded || searching

                    item(key = "header_builtin") {
                        SectionLabel(
                            "内置技能 · ${builtinFiltered.size}",
                            modifier = Modifier.clickable(enabled = !searching) { builtinExpanded = !builtinExpanded },
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (expandedNow) "收起" else "展开 · ${groups.size} 个区",
                                    fontSize = 11.sp,
                                    color = AColors.Accent,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(Modifier.width(2.dp))
                                Icon(
                                    if (expandedNow) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    contentDescription = null,
                                    tint = AColors.Accent,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    if (expandedNow) {
                        groups.forEach { (cat, list) ->
                            val open = searching || cat in expandedCats
                            item(key = "cat_$cat") {
                                SectionLabel(
                                    "$cat · ${list.size}",
                                    modifier = Modifier
                                        .clickable(enabled = !searching) {
                                            expandedCats =
                                                if (cat in expandedCats) expandedCats - cat else expandedCats + cat
                                        }
                                        .padding(start = 2.dp),
                                ) {
                                    Icon(
                                        if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                        contentDescription = null,
                                        tint = AColors.Muted,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (open) {
                                items(list, key = { "builtin:" + it.skillDir.absolutePath }) { s ->
                                    SkillCard(
                                        s = s,
                                        enabled = SkillStore.isEnabled(this@SkillsActivity, s.name),
                                        autoLoad = autoRoute,
                                        onOpen = { detail = s },
                                        onDelete = { deleteTarget = s },
                                        onToggle = { v ->
                                            SkillStore.setEnabled(this@SkillsActivity, s.name, v)
                                            tick++
                                        },
                                        onEditActivation = { activationTarget = s },
                                    )
                                }
                            }
                        }
                    }
                }
                // ---- 第二组：后天添加 ----
                if (customFiltered.isNotEmpty()) {
                    item(key = "header_custom") {
                        SectionLabel("我的技能 · ${customFiltered.size}") {
                            Text("导入 / 自建", fontSize = 11.sp, color = AColors.Muted)
                        }
                    }
                    items(customFiltered, key = { "custom:" + it.skillDir.absolutePath }) { s ->
                        SkillCard(
                            s = s,
                            enabled = SkillStore.isEnabled(this@SkillsActivity, s.name),
                            autoLoad = autoRoute,
                            onOpen = { detail = s },
                            onDelete = { deleteTarget = s },
                            onToggle = { v ->
                                SkillStore.setEnabled(this@SkillsActivity, s.name, v)
                                tick++
                            },
                            onEditActivation = { activationTarget = s },
                        )
                    }
                }
                if (builtinFiltered.isEmpty() && customFiltered.isEmpty()) {
                    item(key = "no_search_result") {
                        Box(Modifier.fillMaxWidth().padding(top = 32.dp), contentAlignment = Alignment.Center) {
                            Text("没有匹配「$query」的技能", fontSize = 13.sp, color = AColors.Muted)
                        }
                    }
                }
                if (invalid.isNotEmpty()) {
                    item { SectionLabel("无法识别的目录（${invalid.size}）") }
                    items(invalid, key = { "bad_" + it.dirName }) { d ->
                        InvalidCard(d) { invalidTarget = d }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }

        detail?.let { s -> SkillDetailDialog(s) { detail = null } }

        activationTarget?.let { s ->
            ActivationDialog(
                skillName = s.name,
                current = s.activationKeywords,
                onDismiss = { activationTarget = null },
                onSave = { text ->
                    SkillStore.setActivation(this@SkillsActivity, s.name, text)
                    activationTarget = null
                    toast(if (text.isBlank()) "已关闭「${s.name}」的激活词" else "激活词已保存")
                    tick++
                },
            )
        }

        if (showDiag) {
            val probe = query.ifBlank { "帮我把这个apk脱个壳" }
            val report = remember(tick, probe) { buildSkillDiagnostics(this@SkillsActivity, probe) }
            AlertDialog(
                onDismissRequest = { showDiag = false },
                title = { Text("技能自检", fontWeight = FontWeight.Bold, fontSize = 15.sp) },
                text = {
                    Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                        Text(
                            report,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = AColors.InkSoft,
                        )
                    }
                },
                confirmButton = { TextButton({ showDiag = false }) { Text("关闭") } },
            )
        }

        if (showAdd) {
            AddSkillDialog(
                onDismiss = { showAdd = false },
                onConfirm = { content ->
                    val name = SkillValidator.validate(content).getOrElse { err ->
                        toast((err as? SkillValidationException)?.error?.message() ?: "SKILL.md 校验失败")
                        return@AddSkillDialog
                    }
                    val saved = SkillStore.save(this@SkillsActivity, name, content)
                    showAdd = false
                    toast(if (saved != null) "已保存并启用「$name」" else "保存失败")
                    if (saved != null) tick++
                },
            )
        }

        if (showGithub) {
            GithubImportDialog(
                onDismiss = { showGithub = false },
                onConfirm = { url ->
                    showGithub = false
                    Thread {
                        val err = SkillStore.importGitHub(this@SkillsActivity, url)
                        runOnUiThread {
                            toast(err ?: "技能已导入并启用")
                            if (err == null) tick++
                        }
                    }.start()
                },
            )
        }

        deleteTarget?.let { s ->
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("删除技能？", fontWeight = FontWeight.Bold) },
                text = { Text("确定删除「${s.name}」？整个技能目录都会被删掉。", fontSize = 14.sp) },
                confirmButton = {
                    TextButton({
                        SkillStore.delete(this@SkillsActivity, s)
                        deleteTarget = null
                        toast("已删除")
                        tick++
                    }) { Text("删除", color = AColors.Danger) }
                },
                dismissButton = { TextButton({ deleteTarget = null }) { Text("取消") } },
            )
        }

        invalidTarget?.let { d ->
            AlertDialog(
                onDismissRequest = { invalidTarget = null },
                title = { Text("删除这个目录？", fontWeight = FontWeight.Bold) },
                text = { Text("「${d.dirName}」不是有效技能。删除会移除整个目录。", fontSize = 14.sp) },
                confirmButton = {
                    TextButton({
                        SkillStore.deleteInvalidDir(this@SkillsActivity, d.dirName)
                        invalidTarget = null
                        toast("已删除")
                        tick++
                    }) { Text("删除", color = AColors.Danger) }
                },
                dismissButton = { TextButton({ invalidTarget = null }) { Text("取消") } },
            )
        }
    }
}

/**
 * 技能自检报告：把「解析 → 启用 → 正文 → 注入」四段链路的数据摊开，
 * 用于判断「技能不生效」到底断在哪一步，而不是靠猜。
 */
private fun buildSkillDiagnostics(c: android.content.Context, probe: String): String {
    val sb = StringBuilder()
    runCatching {
        val mgr = com.agentpad.workspace.data.skills.SkillManager.of(c)
        val all = mgr.listSkills()
        val enabled = all.filter { mgr.isEnabled(it.name) }
        val user = enabled.filter { !it.builtin }
        val builtin = enabled.filter { it.builtin }

        sb.appendLine("【1】解析")
        sb.appendLine("  技能目录总数 = ${all.size}")
        sb.appendLine("  已启用 = ${enabled.size}  (内置 ${builtin.size} / 用户 ${user.size})")
        sb.appendLine("  自动匹配开关 = ${SkillAutoRouter.isEnabled(c)}")
        sb.appendLine()

        sb.appendLine("【2】用户技能明细")
        if (user.isEmpty()) {
            sb.appendLine("  (无)")
            sb.appendLine("  → 你导入的技能没出现在这里：没被识别成 user 技能，或没启用")
        } else {
            user.forEach { s ->
                val raw = runCatching { s.skillFile.readText() }.getOrNull()
                val body = raw?.let {
                    runCatching {
                        com.agentpad.workspace.data.skills.SkillFrontmatterParser.extractBody(it)
                    }.getOrNull()
                }
                sb.appendLine("  · ${s.name}")
                sb.appendLine("    目录 = ${s.skillDir.name}")
                sb.appendLine("    SKILL.md = ${if (raw != null) "${raw.length} 字符" else "读取失败"}")
                sb.appendLine(
                    "    正文 = ${body?.length ?: -1} 字符" +
                        if (body.isNullOrBlank()) "  ⚠ 解析为空，绝不生效" else ""
                )
            }
        }
        sb.appendLine()

        sb.appendLine("【3】注入探测")
        sb.appendLine("  探测输入：$probe")
        val catalog = SkillAutoRouter.catalogPrompt(c)
        val auto = SkillAutoRouter.autoPrompt(c, probe)
        sb.appendLine("  catalog = ${catalog.toByteArray().size} 字节")
        sb.appendLine("  auto = ${auto.toByteArray().size} 字节")
        val names = Regex("<auto_skill name=\"([^\"]+)\"").findAll(auto)
            .map { it.groupValues[1] }.toList()
        sb.appendLine("  将注入 = ${if (names.isEmpty()) "无 ← 断点在这里" else names.joinToString(", ")}")
        sb.appendLine()

        sb.appendLine("【4】判定")
        sb.appendLine(
            when {
                user.isEmpty() -> "断在「解析/启用」：没有用户技能，先确认导入是否成功"
                names.isEmpty() -> "断在「注入」：技能在但没生成注入块（先看正文是不是 0）"
                else -> "链路通：聊天时会把这些技能正文拼到你的消息前面；若模型仍不遵循，是模型层不买账"
            }
        )
    }.onFailure { sb.appendLine("自检异常：${it.message}") }
    return sb.toString()
}

/** 入口 chip。 */
@Composable
private fun EntryChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(999.dp))
            .background(AColors.Accent.copy(alpha = .12f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = AColors.Accent, modifier = Modifier.size(15.dp))
        Text("  $label", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AColors.Ink)
    }
}

@Composable
private fun SkillCard(
    s: SkillMetadata,
    enabled: Boolean,
    autoLoad: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onEditActivation: () -> Unit,
) {
    var on by remember(s.name, enabled) { mutableStateOf(enabled) }
    AgentCard(padding = 14.dp, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                    .background(AColors.Violet.copy(alpha = .13f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Description, contentDescription = null,
                    tint = AColors.Violet, modifier = Modifier.size(21.dp))
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        color = AColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // 用户自己导入/自建的技能：每一轮都会自动进上下文，无需唤醒词。
                    // 标出来是给用户一个「它确实在生效」的可见证据。
                    if (autoLoad && !s.builtin && enabled) {
                        Box(
                            Modifier.padding(start = 6.dp).clip(RoundedCornerShape(6.dp))
                                .background(AColors.Accent.copy(alpha = .15f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text("自动加载", fontSize = 9.sp, color = AColors.Accent,
                                fontWeight = FontWeight.Medium)
                        }
                    }
                }
                Text(s.description, fontSize = 12.sp, color = AColors.InkSoft,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 5.dp).clickable { onEditActivation() },
                ) {
                    if (s.activationKeywords.isEmpty()) {
                        Text("唤醒词（可选）· 不设也能用", fontSize = 11.sp, color = AColors.Accent,
                            fontWeight = FontWeight.Medium)
                    } else {
                        Text("激活词", fontSize = 11.sp, color = AColors.Muted)
                        s.activationKeywords.take(3).forEach { w ->
                            Box(
                                Modifier.padding(start = 5.dp).clip(RoundedCornerShape(6.dp))
                                    .background(AColors.Accent.copy(alpha = .12f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(w, fontSize = 11.sp, color = AColors.Accent)
                            }
                        }
                        if (s.activationKeywords.size > 3) {
                            Text("+${s.activationKeywords.size - 3}", fontSize = 11.sp,
                                color = AColors.Muted, modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }
            }
            if (!s.builtin) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除",
                    tint = AColors.Danger, modifier = Modifier.size(19.dp).clickable { onDelete() })
                Spacer(Modifier.width(6.dp))
            }
            Switch(
                checked = on,
                onCheckedChange = { v -> on = v; onToggle(v) },
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = AColors.Accent),
            )
        }
    }
}

/**
 * 激活词编辑弹窗。
 *
 * 语义：用户在某个会话里发一句**只包含激活词**的消息 → 该技能在这个会话里进入激活态，
 * 之后每一轮请求都会把这份 SKILL.md 的正文注入系统提示，模型不需要自己判断要不要 use_skill。
 * 多个词用逗号分隔；清空等于关掉这个技能的自动唤醒，仍然可以手动 use_skill。
 */
@Composable
private fun ActivationDialog(
    skillName: String,
    current: List<String>,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(skillName) { mutableStateOf(current.joinToString(",")) }
    val preview = remember(text) {
        text.split(',', '，', ';', '；', '|').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("激活词 · $skillName", fontWeight = FontWeight.Bold, fontSize = 15.sp) },
        text = {
            Column {
                Text(
                    "不填也完全能用：模型会根据上面的技能描述，在你提到相关任务时自动调用它。" +
                        "填了只是多一个快捷方式 —— 对话里单独发这个词，这个会话立刻进入该技能模式。",
                    fontSize = 12.sp, color = AColors.Muted,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "想退出就发「退出$skillName」或「关闭技能」。",
                    fontSize = 12.sp, color = AColors.Muted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("例如：书房", fontSize = 13.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                when {
                    preview.isEmpty() -> Text(
                        "留空 = 不设唤醒词。这个技能照样能用（模型按描述自动调用），" +
                            "而且发技能名「$skillName」也能直接唤醒它。",
                        fontSize = 11.sp, color = AColors.Muted,
                    )
                    else -> Text(
                        "会生效：${preview.joinToString(" / ")}",
                        fontSize = 11.sp, color = AColors.Accent,
                    )
                }
                if (current.isNotEmpty() && preview != current) {
                    Spacer(Modifier.height(4.dp))
                    Text("原来：${current.joinToString(" / ")}", fontSize = 11.sp, color = AColors.Muted)
                }
            }
        },
        confirmButton = {
            TextButton({ onSave(text) }) { Text("保存") }
        },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}

@Composable
private fun InvalidCard(d: InvalidSkillDir, onClean: () -> Unit) {
    AgentCard(padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.WarningAmber, contentDescription = null,
                tint = AColors.Warning, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(d.dirName, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    color = AColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(d.reason.name, fontSize = 11.sp, color = AColors.Muted)
            }
            Text("清理", fontSize = 13.sp, color = AColors.Danger, fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable { onClean() }.padding(horizontal = 6.dp, vertical = 4.dp))
        }
    }
}

/** 详情：SKILL.md 正文（去掉 frontmatter）+ 目录文件树。 */
@Composable
private fun SkillDetailDialog(s: SkillMetadata, onClose: () -> Unit) {
    val raw = remember(s.name) { runCatching { s.skillFile.readText() }.getOrDefault("") }
    val body = remember(raw) { SkillFrontmatterParser.extractBody(raw) }
    val files = remember(s.name) {
        s.skillDir.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(s.skillDir).path }.sorted().take(200).toList()
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(s.name, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.heightIn(max = 440.dp)) {
                Text(s.description, fontSize = 12.sp, color = AColors.Muted)
                if (!s.compatibility.isNullOrBlank()) {
                    Text("兼容：${s.compatibility}", fontSize = 11.sp, color = AColors.Muted,
                        modifier = Modifier.padding(top = 2.dp))
                }
                Text(
                    if (s.activationKeywords.isEmpty()) "激活词：未设置"
                    else "激活词：${s.activationKeywords.joinToString(" / ")}",
                    fontSize = 11.sp, color = AColors.Muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.height(10.dp))
                if (files.isNotEmpty()) {
                    Text("目录内容（${files.size}）", fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold, color = AColors.InkSoft)
                    Text(files.take(20).joinToString("\n"),
                        fontSize = 11.sp, color = AColors.Muted, fontFamily = FontFamily.Monospace)
                    Spacer(Modifier.height(10.dp))
                }
                Text("SKILL.md 正文", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = AColors.InkSoft)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    item {
                        Text(body, fontSize = 12.sp, color = AColors.Ink, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("关闭") } },
    )
}

/** 手动新建：照 RikkaHub 的 AddSkillDialog —— 边输边校验，name 从 frontmatter 里取。 */
@Composable
private fun AddSkillDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var content by remember { mutableStateOf("") }
    val validation = remember(content) { SkillValidator.validate(content) }
    val name = validation.getOrNull()
    val error = (validation.exceptionOrNull() as? SkillValidationException)?.error

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建技能", fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                label = { Text("SKILL.md 全文") },
                placeholder = {
                    Text(
                        "---\nname: my-skill\ndescription: \"一句话说明这个技能做什么\"\nactivation: 我的口令\n---\n\n" +
                            "## 适用场景\n…\n## 执行步骤\n…\n## 约束边界\n…\n## 期望输出\n…",
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    )
                },
                supportingText = {
                    when {
                        error != null -> Text(error.message(), color = AColors.Danger, fontSize = 11.sp)
                        name != null -> Text("技能名：$name", fontSize = 11.sp)
                        else -> Text("必须包含 --- frontmatter（name + description）", fontSize = 11.sp)
                    }
                },
                isError = content.isNotBlank() && name == null,
                minLines = 8,
                maxLines = 14,
                textStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton({ name?.let(onConfirm) }, enabled = name != null) { Text("保存") }
        },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}

/** 从 GitHub 仓库导入（仓库根 SKILL.md，或整包 zip 里找）。 */
@Composable
private fun GithubImportDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从 GitHub 导入技能", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("粘贴仓库地址，会自动取仓库根的 SKILL.md；找不到则下载 zip 再翻。",
                    fontSize = 11.sp, color = AColors.Muted)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("仓库 URL") },
                    placeholder = {
                        Text("https://github.com/owner/repo",
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton({ onConfirm(url) }, enabled = url.isNotBlank()) { Text("导入") }
        },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}