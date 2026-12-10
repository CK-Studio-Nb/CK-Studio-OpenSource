package com.agentpad.workspace

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.CharacterStore
import com.agentpad.workspace.ui.*

/**
 * 角色（Character）列表页。
 *
 * 信息架构照参考截图：
 *   搜索框 → 角色卡列表（名称 + 人设摘要）→ 「我的」分组 → 我的人设
 *
 * 与「技能」页的差别（很重要，别混）：
 *   - 技能是**多选叠加**，靠激活词逐轮注入；
 *   - 角色是**全局单选**，同一时刻只有一个在演，选中即对所有会话生效。
 *   所以这里没有开关列表，只有「使用中」标记 + 长按菜单。
 *
 * 数据全部走 [CharacterStore]（SharedPreferences 里的 JSON 数组，不引数据库）。
 */
class CharactersActivity : ComponentActivity() {

    private var tick by mutableStateOf(0)

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { AgentTheme { Content() } }
    }

    override fun onResume() {
        super.onResume()
        // 从编辑页/人设页返回后刷新：新角色、改名、切换启用都要立刻反映出来
        tick++
    }

    private fun openEdit(id: String?) {
        startActivity(
            Intent(this, CharacterEditActivity::class.java)
                .putExtra(CharacterEditActivity.EXTRA_ID, id.orEmpty())
        )
    }

    @Composable
    private fun Content() {
        var showPersona by remember { mutableStateOf(false) }
        if (showPersona) {
            PersonaPage(onBack = { showPersona = false })
            return
        }

        val cards = remember(tick) { CharacterStore.all(this@CharactersActivity) }
        val activeId = remember(tick) { CharacterStore.activeId(this@CharactersActivity) }
        val persona = remember(tick) { CharacterStore.persona(this@CharactersActivity) }

        var query by remember { mutableStateOf("") }
        var menuTarget by remember { mutableStateOf<CharacterStore.CharacterCard?>(null) }
        var deleteTarget by remember { mutableStateOf<CharacterStore.CharacterCard?>(null) }

        val filtered = if (query.isBlank()) cards else cards.filter { it.matches(query) }
        val activeName = cards.firstOrNull { it.id == activeId }?.name

        SubPage(
            title = "角色",
            subtitle = if (activeName != null) "当前身份：$activeName · 点击卡片编辑"
            else "让 AI 认识你：你是谁、怎么说话、什么处境",
            onBack = { finish() },
            scrollable = false,
            trailing = {
                // 与「自定义提示词」页一致：用文字按钮，比白底白圆角图标块显眼得多
                Text(
                    "新建",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AColors.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { openEdit(null) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            },
        ) {

            if (cards.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索名称或标签", fontSize = 13.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }

            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.Top) {

                // 与「自定义提示词」页一致：先给一个分区标题，列表不再赤裸裸地顶在搜索框下
                if (filtered.isNotEmpty()) {
                    item(key = "char_section") {
                        SectionLabel("身份卡 · ${filtered.size}") {
                            Text("点击卡片编辑", fontSize = 11.sp, color = AColors.Faint)
                        }
                    }
                }

                if (cards.isEmpty()) {
                    item {
                        Spacer(Modifier.height(40.dp))
                        EmptyState(
                            Icons.Outlined.Psychology,
                            "还没有身份卡",
                            "身份卡 = 让 AI 认识你：我是谁、怎么说话、什么处境、希望它怎么跟我开口。\n" +
                                "右上角 ＋ 新建一份，或者先在下面设置「我的人设」。",
                        )
                    }
                }

                if (filtered.isEmpty() && cards.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(40.dp))
                        EmptyState(
                            Icons.Outlined.Psychology,
                            "没有匹配的身份卡",
                            "换个关键词试试，搜索会同时匹配名称、设定和标签。",
                        )
                    }
                }

                items(filtered, key = { it.id }) { c ->
                    CharacterCardRow(
                        card = c,
                        active = c.id == activeId,
                        onClick = { openEdit(c.id) },
                        onLongClick = { menuTarget = c },
                    )
                }

                item {
                    Spacer(Modifier.height(18.dp))
                    SectionLabel("我的")
                }

                item {
                    AgentCard(padding = 14.dp, onClick = { showPersona = true }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 与身份卡列表同一视觉语言：圆形底 + 图标，
                            // 原来那个 42dp 方块 IconBox 放在一堆圆形头像下面很突兀。
                            Box(
                                Modifier.size(42.dp).clip(CircleShape)
                                    .background(AColors.Teal.copy(alpha = .14f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Outlined.PersonOutline,
                                    contentDescription = null,
                                    tint = AColors.Teal,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Column(Modifier.weight(1f).padding(start = 13.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "我的人设", fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    // 状态一眼可见：不再靠"当前：未命名 · 点击修改"这种长句暗示
                                    val hasPersona =
                                        persona.name.isNotBlank() || persona.description.isNotBlank()
                                    if (hasPersona) {
                                        Tag("已设置", AColors.Success, AColors.SuccessSoft)
                                    } else {
                                        Tag("未设置", AColors.Faint, AColors.SurfaceAlt)
                                    }
                                }
                                Text(
                                    if (persona.name.isBlank() && persona.description.isBlank())
                                        "设定 AI 怎么称呼你、该了解你什么"
                                    else
                                        "称呼：${persona.name.ifBlank { "未填写" }}",
                                    fontSize = 12.sp, color = AColors.Muted,
                                    modifier = Modifier.padding(top = 4.dp),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            // 箭头：明确"这一行可点"，与设置项的心智一致
                            Icon(
                                Icons.Outlined.KeyboardArrowRight,
                                contentDescription = null,
                                tint = AColors.Faint,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                item { Spacer(Modifier.height(24.dp)) }
            }
        }

        // 长按卡片：启用 / 停用 / 删除
        menuTarget?.let { c ->
            val isActive = c.id == activeId
            AlertDialog(
                onDismissRequest = { menuTarget = null },
                title = { Text(c.name, fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text("选择要执行的操作。", fontSize = 13.sp, color = AColors.Muted)
                        Spacer(Modifier.height(10.dp))
                        Text(
                            if (isActive) "停用这份身份（不再注入）" else "设为当前身份（立即对所有对话生效）",
                            fontSize = 14.sp, color = AColors.Accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (isActive) {
                                        CharacterStore.setActive(this@CharactersActivity, "")
                                        toast("已停用角色")
                                    } else {
                                        CharacterStore.setActive(this@CharactersActivity, c.id)
                                        toast("已启用「${c.name}」")
                                    }
                                    menuTarget = null
                                    tick++
                                }
                                .padding(vertical = 10.dp),
                        )
                        Text(
                            "编辑",
                            fontSize = 14.sp, color = AColors.Ink,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    menuTarget = null
                                    openEdit(c.id)
                                }
                                .padding(vertical = 10.dp),
                        )
                        Text(
                            "删除这份身份卡",
                            fontSize = 14.sp, color = AColors.Danger,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    menuTarget = null
                                    deleteTarget = c
                                }
                                .padding(vertical = 10.dp),
                        )
                    }
                },
                confirmButton = {
                    TextButton({ menuTarget = null }) { Text("取消") }
                },
            )
        }

        deleteTarget?.let { c ->
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("删除角色？", fontWeight = FontWeight.Bold) },
                text = { Text("确定删除「${c.name}」？角色卡会整张移除，无法恢复。", fontSize = 14.sp) },
                confirmButton = {
                    TextButton({
                        CharacterStore.delete(this@CharactersActivity, c.id)
                        deleteTarget = null
                        toast("已删除")
                        tick++
                    }) { Text("删除", color = AColors.Danger) }
                },
                dismissButton = { TextButton({ deleteTarget = null }) { Text("取消") } },
            )
        }
    }

    /** 「我的人设」编辑页（走同一个 Activity 的子页面，不额外开 Activity）。 */
    @Composable
    private fun PersonaPage(onBack: () -> Unit) {
        val saved = remember { CharacterStore.persona(this@CharactersActivity) }
        var name by remember { mutableStateOf(saved.name) }
        var desc by remember { mutableStateOf(saved.description) }

        SubPage(
            title = "我的人设",
            subtitle = "AI 如何称呼你，以及它该了解你的哪些事",
            onBack = onBack,
        ) {
            // 预览卡：让「我的人设」先像一个角色，再是一张表单。
            // 之前进页面直接是两个输入框，视觉上跟普通设置项没有区别。
            AgentCard(padding = 14.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(42.dp).clip(CircleShape)
                            .background(AColors.Teal.copy(alpha = .14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            name.trim().take(1).ifBlank { "我" },
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = AColors.Teal,
                        )
                    }
                    Column(Modifier.weight(1f).padding(start = 13.dp)) {
                        Text(
                            name.trim().ifBlank { "还没设定称呼" },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (name.trim().isBlank()) AColors.Muted else AColors.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "AI 会用这个称呼叫你，并在对话里记住下面的设定",
                            fontSize = 12.sp, color = AColors.Muted,
                            modifier = Modifier.padding(top = 3.dp), lineHeight = 16.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(ADimens.GapCard))
            SectionLabel("称呼")
            AgentCard {
                AgentTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "例如：老板 / 阿岚 / 旅人",
                    singleLine = true,
                )
            }

            Spacer(Modifier.height(14.dp))
            SectionLabel("身份与设定") {
                Text("${desc.trim().length} 字", fontSize = 11.sp, color = AColors.Faint)
            }
            AgentCard {
                AgentTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    placeholder = "我是谁、什么背景、希望 AI 怎么对待我……",
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                )
            }

            Spacer(Modifier.height(18.dp))
            PrimaryButton("保存", Modifier.fillMaxWidth()) {
                CharacterStore.setPersona(
                    this@CharactersActivity,
                    CharacterStore.Persona(name.trim(), desc.trim()),
                )
                toast("已保存")
                // ⚠ 必须 tick++：人设卡片用的是 remember(tick) 缓存，
                // 不清缓存的话返回列表后「当前：xxx」还是保存前的旧值。
                tick++
                onBack()
            }
            Spacer(Modifier.height(10.dp))
            SecondaryButton("取消", Modifier.fillMaxWidth(), onClick = onBack)
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** 单张身份卡：图标 + 名称（当前使用标记）+ 我的设定摘要。 */
@Composable
private fun CharacterCardRow(
    card: CharacterStore.CharacterCard,
    active: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    AgentCard(
        padding = 14.dp,
        modifier = Modifier.padding(bottom = ADimens.GapCard),
        onClick = onClick,
        onLongClick = onLongClick,
    ) {
        Row(verticalAlignment = Alignment.Top) {
            // 圆形首字头像：比所有卡片都挂同一个 icon 更像"一个角色"
            Box(
                Modifier.size(42.dp).clip(CircleShape)
                    .background(AColors.Violet.copy(alpha = .14f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    card.name.trim().take(1).ifBlank { "?" },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = AColors.Violet,
                )
            }
            Column(Modifier.weight(1f).padding(start = 13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        card.name, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (active) {
                        Spacer(Modifier.width(8.dp))
                        Tag("当前", AColors.Success, AColors.SuccessSoft)
                    }
                }
                val brief = card.brief()
                if (brief.isNotBlank()) {
                    Text(
                        brief, fontSize = 12.sp, color = AColors.Muted,
                        modifier = Modifier.padding(top = 4.dp), lineHeight = 17.sp,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        "还没填设定 · 点击补充", fontSize = 12.sp, color = AColors.Faint,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}
