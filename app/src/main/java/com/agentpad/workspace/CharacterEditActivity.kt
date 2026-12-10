package com.agentpad.workspace

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Label
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.CharacterStore
import com.agentpad.workspace.ui.*

/**
 * 角色创建 / 编辑页。
 *
 * ⚠ 这一页填的**全是「用户自己」的信息**，不是让 AI 去演的人。
 *   目的是让 AI 认识我：我是谁、怎么说话、什么处境、希望它怎么跟我开口。
 *   注入时会被 `<about_user>` 包裹，并明确告诉模型「不要采用这个身份」。
 *
 * 字段分组：
 *   名称 → 我的设定 → 开场白偏好（+ 备用开场方式）→ 高级设置（说话风格 / 我的处境 / 对话风格参考）
 *   → 提示词（补充说明 / 对话后置指令）→ 作者信息（备注 / 标签 / 作者 / 版本）
 *   → 背景资料（关键词触发条目）→ 保存
 *
 * 设计取舍：
 *   - 除了「名称」，所有字段都可以留空。空字段在 [CharacterStore.activePrompt]
 *     里会被整段跳过，不浪费一个 token。
 *   - 高级设置 / 背景资料默认折叠，避免一屏几十个输入框把新用户劝退。
 *   - 没有做「第三方脚本 / 扩展界面」——本 App 的角色卡是纯文本，
 *     不执行任何脚本，所以参考截图底部那句警告在这里不适用。
 */
class CharacterEditActivity : ComponentActivity() {

    companion object {
        const val EXTRA_ID = "character_id"
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { AgentTheme { Content() } }
    }

    @Composable
    private fun Content() {
        val editId = remember { intent.getStringExtra(EXTRA_ID).orEmpty() }
        val existing = remember(editId) {
            if (editId.isBlank()) null else CharacterStore.find(this@CharacterEditActivity, editId)
        }
        val isNew = existing == null

        var name by remember { mutableStateOf(existing?.name.orEmpty()) }
        var description by remember { mutableStateOf(existing?.description.orEmpty()) }
        var firstMessage by remember { mutableStateOf(existing?.firstMessage.orEmpty()) }
        val alts = remember {
            mutableStateListOf<String>().apply { addAll(existing?.altFirstMessages.orEmpty()) }
        }
        var personality by remember { mutableStateOf(existing?.personality.orEmpty()) }
        var scenario by remember { mutableStateOf(existing?.scenario.orEmpty()) }
        var exampleDialogue by remember { mutableStateOf(existing?.exampleDialogue.orEmpty()) }
        var systemPrompt by remember { mutableStateOf(existing?.systemPrompt.orEmpty()) }
        var postHistory by remember { mutableStateOf(existing?.postHistory.orEmpty()) }
        var authorNote by remember { mutableStateOf(existing?.authorNote.orEmpty()) }
        var tagsRaw by remember { mutableStateOf(existing?.tags.orEmpty().joinToString("\n")) }
        var author by remember { mutableStateOf(existing?.author.orEmpty()) }
        var version by remember { mutableStateOf(existing?.version.orEmpty()) }
        val world = remember {
            mutableStateListOf<CharacterStore.WorldEntry>().apply {
                addAll(existing?.worldEntries.orEmpty())
            }
        }

        var showAdvanced by remember { mutableStateOf(false) }
        var showWorld by remember { mutableStateOf(false) }
        // 新建时默认勾上「启用」，因为用户建完角色通常就想让它立刻生效
        var enableOnSave by remember {
            mutableStateOf(isNew || existing?.id == CharacterStore.activeId(this@CharacterEditActivity))
        }

        fun save() {
            val trimmedName = name.trim()
            if (trimmedName.isBlank()) {
                toast("请先填一个名称")
                return
            }
            val card = CharacterStore.CharacterCard(
                id = existing?.id ?: CharacterStore.newId(),
                name = trimmedName,
                description = description.trim(),
                firstMessage = firstMessage.trim(),
                altFirstMessages = alts.map { it.trim() }.filter { it.isNotBlank() },
                personality = personality.trim(),
                scenario = scenario.trim(),
                exampleDialogue = exampleDialogue.trim(),
                systemPrompt = systemPrompt.trim(),
                postHistory = postHistory.trim(),
                authorNote = authorNote.trim(),
                tags = tagsRaw.split('\n').map { it.trim() }.filter { it.isNotBlank() },
                author = author.trim(),
                version = version.trim(),
                worldEntries = world.filter { it.content.isNotBlank() || it.keywords.isNotBlank() },
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            )
            CharacterStore.upsert(this@CharacterEditActivity, card)
            if (enableOnSave) {
                CharacterStore.setActive(this@CharacterEditActivity, card.id)
            } else if (CharacterStore.activeId(this@CharacterEditActivity) == card.id) {
                // 用户把「启用」关掉了，而它本来在演 → 顺手停用，避免出现
                // 「卡片显示未启用但实际还在注入」的鬼状态
                CharacterStore.setActive(this@CharacterEditActivity, "")
            }
            toast(if (enableOnSave) "已保存并启用「${trimmedName}」" else "已保存")
            finish()
        }

        SubPage(
            title = if (isNew) "创建角色" else "编辑角色",
            subtitle = "让 AI 认识你：你是谁、怎么说话、什么处境",
            onBack = { finish() },
            trailing = {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                        .background(AColors.Surface)
                        .clickable { save() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Checklist, contentDescription = "保存",
                        tint = AColors.Accent, modifier = Modifier.size(21.dp),
                    )
                }
            },
        ) {

            // ---------- 名称 ----------
            SectionLabel("名称")
            AgentCard {
                AgentTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "你希望 AI 怎么称呼你，例如：小满",
                    singleLine = true,
                )
            }

            // ---------- 我的设定 ----------
            Spacer(Modifier.height(14.dp))
            SectionLabel("我的设定")
            AgentCard {
                AgentTextField(
                    value = description,
                    onValueChange = { description = it },
                    placeholder = "我是谁：身份、性格、经历、在意什么……",
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp),
                )
            }

            // ---------- 开场白偏好 ----------
            Spacer(Modifier.height(14.dp))
            SectionLabel("开场白偏好")
            AgentCard {
                AgentTextField(
                    value = firstMessage,
                    onValueChange = { firstMessage = it },
                    placeholder = "我希望 AI 这样跟我开口（风格参考，不会原样复读）",
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                )
            }

            alts.forEachIndexed { index, value ->
                Spacer(Modifier.height(10.dp))
                AgentCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "备用开场方式 ${index + 1}", fontSize = 12.sp,
                            color = AColors.Muted, modifier = Modifier.weight(1f),
                        )
                        Icon(
                            Icons.Outlined.DeleteOutline, contentDescription = "删除",
                            tint = AColors.Danger, modifier = Modifier.size(18.dp)
                                .clickable { alts.removeAt(index) },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    AgentTextField(
                        value = value,
                        onValueChange = { alts[index] = it },
                        placeholder = "另一种我希望的开场方式",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            SecondaryButton("添加备用开场方式", Modifier.fillMaxWidth()) { alts.add("") }

            // ---------- 高级设置（折叠） ----------
            Spacer(Modifier.height(18.dp))
            CollapseHeader(
                title = "高级设置",
                subtitle = "说话风格、我的处境、对话风格参考、补充说明、作者信息与背景资料",
                expanded = showAdvanced,
                onToggle = { showAdvanced = !showAdvanced },
            )

            if (showAdvanced) {
                Spacer(Modifier.height(12.dp))

                SectionLabel("我的说话风格")
                AgentCard {
                    AgentTextField(
                        value = personality,
                        onValueChange = { personality = it },
                        placeholder = "我平时怎么说话、什么脾气、有哪些口头禅",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                    )
                }

                Spacer(Modifier.height(14.dp))
                SectionLabel("我的处境")
                AgentCard {
                    AgentTextField(
                        value = scenario,
                        onValueChange = { scenario = it },
                        placeholder = "我现在在做什么、什么背景、关心什么问题",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                    )
                }

                Spacer(Modifier.height(14.dp))
                SectionLabel("对话风格参考")
                AgentCard {
                    AgentTextField(
                        value = exampleDialogue,
                        onValueChange = { exampleDialogue = it },
                        placeholder = "一段我喜欢的对话示例，让 AI 参考这种语气",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp),
                    )
                }

                // ---------- 提示词 ----------
                Spacer(Modifier.height(18.dp))
                SectionLabel("提示词")
                AgentCard {
                    AgentTextField(
                        value = systemPrompt,
                        onValueChange = { systemPrompt = it },
                        placeholder = "补充说明：还有哪些关于我的事要让 AI 知道",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                    )
                }

                Spacer(Modifier.height(10.dp))
                AgentCard {
                    AgentTextField(
                        value = postHistory,
                        onValueChange = { postHistory = it },
                        placeholder = "对话后置指令：每轮都必须遵守的要求（优先级最高）",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                    )
                }

                // ---------- 作者信息 ----------
                Spacer(Modifier.height(18.dp))
                SectionLabel("作者信息")
                AgentCard {
                    AgentTextField(
                        value = authorNote,
                        onValueChange = { authorNote = it },
                        placeholder = "备注（只有你自己看，也会给 AI 看）",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                    )
                }

                Spacer(Modifier.height(10.dp))
                AgentCard {
                    AgentTextField(
                        value = tagsRaw,
                        onValueChange = { tagsRaw = it },
                        placeholder = "标签（每行一个）",
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                    )
                }

                Spacer(Modifier.height(10.dp))
                AgentCard {
                    AgentTextField(
                        value = author,
                        onValueChange = { author = it },
                        placeholder = "作者",
                        singleLine = true,
                    )
                }

                Spacer(Modifier.height(10.dp))
                AgentCard {
                    AgentTextField(
                        value = version,
                        onValueChange = { version = it },
                        placeholder = "版本",
                        singleLine = true,
                    )
                }
            }

            // ---------- 背景资料（折叠） ----------
            Spacer(Modifier.height(18.dp))
            CollapseHeader(
                title = "背景资料",
                subtitle = "${world.size} 个条目 · 展开编辑",
                expanded = showWorld,
                onToggle = { showWorld = !showWorld },
            )

            if (showWorld) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "这些是「关于我」的背景补充。\n" +
                        "关键词留空 = 常驻条目，每轮都注入；\n" +
                        "填了关键词 = 只有当你的话里出现其中任一个词时才注入（多个词用逗号分隔）。",
                    fontSize = 11.sp, color = AColors.Faint, lineHeight = 17.sp,
                )
                Spacer(Modifier.height(10.dp))

                world.forEachIndexed { index, entry ->
                    AgentCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "条目 ${index + 1}", fontSize = 12.sp,
                                color = AColors.Muted, modifier = Modifier.weight(1f),
                            )
                            Icon(
                                Icons.Outlined.DeleteOutline, contentDescription = "删除",
                                tint = AColors.Danger, modifier = Modifier.size(18.dp)
                                    .clickable { world.removeAt(index) },
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        AgentTextField(
                            value = entry.keywords,
                            onValueChange = { world[index] = entry.copy(keywords = it) },
                            placeholder = "关键词（留空 = 常驻）",
                            singleLine = true,
                        )
                        Spacer(Modifier.height(8.dp))
                        AgentTextField(
                            value = entry.content,
                            onValueChange = { world[index] = entry.copy(content = it) },
                            placeholder = "命中后要告诉 AI 的背景信息",
                            singleLine = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                SecondaryButton("添加条目", Modifier.fillMaxWidth()) {
                    world.add(CharacterStore.WorldEntry())
                }
            }

            // ---------- 启用开关 ----------
            Spacer(Modifier.height(18.dp))
            AgentCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "保存后启用这份身份", fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                        )
                        Text(
                            "同一时刻只用一份身份卡；启用会顶掉之前那份",
                            fontSize = 11.sp, color = AColors.Faint,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                    Switch(
                        checked = enableOnSave,
                        onCheckedChange = { enableOnSave = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = AColors.Accent),
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            PrimaryButton("保存角色", Modifier.fillMaxWidth()) { save() }
            Spacer(Modifier.height(10.dp))
            SecondaryButton("取消", Modifier.fillMaxWidth()) { finish() }
            Spacer(Modifier.height(20.dp))
        }
    }

    /** 折叠区标题：左侧图标 + 标题/副标题 + 右侧展开箭头。 */
    @Composable
    private fun CollapseHeader(
        title: String,
        subtitle: String,
        expanded: Boolean,
        onToggle: () -> Unit,
    ) {
        AgentCard(padding = 14.dp, onClick = onToggle) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBox(
                    if (title == "背景资料") Icons.Outlined.Label else Icons.Outlined.PersonOutline,
                    AColors.Teal,
                )
                Column(Modifier.weight(1f).padding(start = 13.dp)) {
                    Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink)
                    Text(
                        subtitle, fontSize = 12.sp, color = AColors.Muted,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null, tint = AColors.Faint,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}
