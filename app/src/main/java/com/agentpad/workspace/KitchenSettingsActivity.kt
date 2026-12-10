// 「设置中心」页（KitchenSettings）
//
// 按你给的那张设置页截图 1:1 复刻结构：
//   · 无分组：账户 / 破甲
//   · LLM 提供商：模型提供商 / 默认启用思考（开关）/ 系统提示词
//   · 上下文与扩展：记忆 / Skills / MCP 服务器
//
// 原则：只做入口聚合，不改任何既有页面的逻辑与外观。
// 每一行都跳转到工程里已有的现成页面，这个页面本身不持有任何新状态
// （唯一的开关「默认启用思考」直接读写 ChatStore.reasoningLevel，
//   和聊天页右下角的思考强度选择器是同一份存储，改哪边都同步）。
package com.agentpad.workspace

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Api
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.ChatStore
import com.agentpad.workspace.data.UserStore
import com.agentpad.workspace.ui.AColors
import com.agentpad.workspace.ui.AgentCard
import com.agentpad.workspace.ui.AgentTheme
import com.agentpad.workspace.ui.ActionRow
import com.agentpad.workspace.ui.SectionLabel
import com.agentpad.workspace.ui.SubPage

class KitchenSettingsActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent {
            AgentTheme {
                Content()
            }
        }
    }

    @Composable
    private fun Content() {
        val ctx = this
        val loggedIn = remember { UserStore.isLoggedIn(ctx) }
        val userName = remember { UserStore.username(ctx) }
        // 与聊天页共用同一份存储：默认思考强度（"OFF" 之外都算开启）
        var reasoning by remember { mutableStateOf(ChatStore.reasoningLevel(ctx)) }
        val thinkingOn = reasoning != "OFF"

        val modelLine = remember {
            runCatching {
                val p = ChatStore.activeProfile(ctx)
                val model = p.optString("model").ifBlank { "未选择" }
                val provider = p.optString("name").ifBlank { "" }
                if (provider.isBlank()) model else "$provider · $model"
            }.getOrDefault("未选择")
        }

        SubPage(
            title = "设置中心",
            subtitle = "账号 · 模型 · 上下文与扩展",
            onBack = { finish() },
        ) {
            // ===== 无分组：账户 / 破甲 =====
            ActionRow(
                icon = Icons.Outlined.PersonOutline,
                iconTint = AColors.Accent,
                title = "账户",
                subtitle = if (loggedIn) "已登录 · $userName" else "未登录",
            ) {
                startActivity(Intent(ctx, ProfileActivity::class.java))
            }
            Spacer(Modifier.height(8.dp))
            ActionRow(
                icon = Icons.Outlined.Psychology,
                iconTint = AColors.Violet,
                title = "破甲",
                subtitle = "提示词套件 · 开启后叠加到系统提示词",
            ) {
                startActivity(Intent(ctx, PojiaActivity::class.java))
            }

            // ===== LLM 提供商 =====
            SectionLabel("LLM 提供商")
            ActionRow(
                icon = Icons.Outlined.Api,
                iconTint = AColors.Teal,
                title = "模型提供商",
                subtitle = modelLine,
            ) {
                startActivity(Intent(ctx, ApiConfigActivity::class.java))
            }
            Spacer(Modifier.height(8.dp))
            ThinkingSwitchRow(
                checked = thinkingOn,
                onChange = { on ->
                    // 开 = 回到 AUTO（自动决定深度），关 = OFF
                    reasoning = if (on) "AUTO" else "OFF"
                    ChatStore.saveReasoningLevel(ctx, reasoning)
                },
            )
            Spacer(Modifier.height(8.dp))
            ActionRow(
                icon = Icons.Outlined.EditNote,
                iconTint = AColors.Violet,
                title = "系统提示词",
                subtitle = "默认无 · 点击编辑",
            ) {
                startActivity(Intent(ctx, PromptActivity::class.java))
            }

            // ===== 上下文与扩展 =====
            SectionLabel("上下文与扩展")
            ActionRow(
                icon = Icons.Outlined.History,
                iconTint = AColors.Teal,
                title = "记忆",
                subtitle = "长期记忆库 · 注入系统提示词",
            ) {
                startActivity(Intent(ctx, MemoryActivity::class.java))
            }
            Spacer(Modifier.height(8.dp))
            ActionRow(
                icon = Icons.Outlined.Layers,
                iconTint = AColors.Success,
                title = "Skills",
                subtitle = "技能包 · 按需自动路由",
            ) {
                startActivity(Intent(ctx, SkillsActivity::class.java))
            }
            Spacer(Modifier.height(8.dp))
            ActionRow(
                icon = Icons.Outlined.Dns,
                iconTint = AColors.Violet,
                title = "MCP 服务器",
                subtitle = "连接外部 MCP，或对外暴露本机工具",
            ) {
                startActivity(Intent(ctx, McpActivity::class.java))
            }
        }
    }

    /** 开关行：外观照抄设置页里的开关行，但整行是一张可点卡片。 */
    @Composable
    private fun ThinkingSwitchRow(checked: Boolean, onChange: (Boolean) -> Unit) {
        AgentCard(padding = 14.dp) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.Checklist,
                    contentDescription = null,
                    tint = AColors.Amber,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "默认启用思考",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AColors.Ink,
                    )
                    Text(
                        "新会话默认带思考强度（与聊天页的深度选择器同一份设置）",
                        fontSize = 11.sp,
                        color = AColors.Muted,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = checked, onCheckedChange = onChange)
            }
        }
    }
}