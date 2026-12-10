package com.agentpad.workspace

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.MemoryStore
import com.agentpad.workspace.ui.*

/**
 * 记忆（Memory）设置页。
 *
 * ⚠ 这一页管理的是**给 AI 看的**长期记忆（MEMORY.md），
 *   不是「角色」（那是用户写给 AI 的自我介绍）。
 *
 * 三块内容，对应参考截图：
 *   1. 启用记忆        —— 总开关。关闭后既不注入，也禁止模型读写，已有内容保留。
 *   2. 核心记忆注入预算 —— 每轮最多把文件前 N 个字符塞进系统提示词，
 *                          剩下的由模型自己调 memory_read 按需读取。
 *   3. MEMORY.md 编辑器 —— 用户可以直接改 AI 的笔记（纠错、删掉不该记的）。
 *
 * 模型侧对应的工具：memory_read / memory_write / memory_append。
 */
class MemoryActivity : ComponentActivity() {

    private var tick by mutableStateOf(0)

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { AgentTheme { Content() } }
    }

    @Composable
    private fun Content() {
        var enabled by remember(tick) { mutableStateOf(MemoryStore.enabled(this@MemoryActivity)) }
        var budget by remember(tick) { mutableStateOf(MemoryStore.budget(this@MemoryActivity)) }
        var text by remember(tick) { mutableStateOf(MemoryStore.read(this@MemoryActivity)) }
        var savedText by remember(tick) { mutableStateOf(MemoryStore.read(this@MemoryActivity)) }

        var showBudgetDialog by remember { mutableStateOf(false) }
        var showClearConfirm by remember { mutableStateOf(false) }

        val bytes = remember(text) { text.toByteArray(Charsets.UTF_8).size }

        SubPage(
            title = "记忆",
            // 有未保存改动时在副标题里提示，不额外弹窗打断编辑
            subtitle = if (text != savedText) "有未保存的改动 · AI 的长期笔记"
            else "AI 的长期笔记，跨会话保留",
            onBack = { finish() },
        ) {

            // ---------- 开关 + 预算 ----------
            AgentCard(padding = 0.dp) {
                // 启用记忆
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "启用记忆", fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                        )
                        Text(
                            "关闭后不注入记忆，也不允许模型读写；\n已有内容会保留",
                            fontSize = 12.sp, color = AColors.Muted,
                            modifier = Modifier.padding(top = 4.dp), lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = enabled,
                        onCheckedChange = {
                            enabled = it
                            MemoryStore.setEnabled(this@MemoryActivity, it)
                            toast(if (it) "记忆已启用" else "记忆已关闭")
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = AColors.Accent),
                    )
                }

                Box(
                    Modifier.fillMaxWidth().height(1.dp)
                        .background(AColors.LineSoft),
                )

                // 核心记忆注入预算
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { showBudgetDialog = true }
                        .padding(horizontal = 16.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "核心记忆注入预算", fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                        )
                        Text(
                            "每轮最多注入 ${formatWithComma(budget)} 字符，详细内容由模型按需读取",
                            fontSize = 12.sp, color = AColors.Muted,
                            modifier = Modifier.padding(top = 4.dp), lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "调整", fontSize = 13.sp,
                        color = AColors.Accent, fontWeight = FontWeight.Medium,
                    )
                }
            }

            // ---------- MEMORY.md ----------
            Spacer(Modifier.height(6.dp))
            SectionLabel("MEMORY.md")

            AgentCard {
                AgentTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = MemoryStore.TEMPLATE,
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                )

                Spacer(Modifier.height(8.dp))
                Text(
                    "${MemoryStore.formatBytes(bytes.toLong())} / ${MemoryStore.formatBytes(MemoryStore.MAX_BYTES.toLong())}",
                    fontSize = 12.sp, color = AColors.Faint,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                )

                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.weight(1f)) {
                        SecondaryButton("清空", Modifier.fillMaxWidth()) {
                            showClearConfirm = true
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.weight(1f)) {
                        PrimaryButton("保存", Modifier.fillMaxWidth()) {
                            val err = MemoryStore.write(this@MemoryActivity, text)
                            if (err == null) {
                                savedText = text
                                toast("已保存")
                                tick++
                            } else {
                                toast(err)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Text(
                "记忆由 AI 自己写入（memory_append），你也可以直接在这里修改或删掉不该记的内容。\n" +
                    "关闭开关后，模型看不到也改不了这份文件，但内容不会被删除。",
                fontSize = 11.sp, color = AColors.Faint, lineHeight = 17.sp,
            )
            Spacer(Modifier.height(24.dp))
        }

        // ---------- 预算调整弹窗 ----------
        if (showBudgetDialog) {
            var draft by remember { mutableStateOf(budget.toString()) }
            AlertDialog(
                onDismissRequest = { showBudgetDialog = false },
                title = { Text("核心记忆注入预算", fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text(
                            "每轮注入系统提示词的最大字符数。超出部分不会自动注入，" +
                                "模型需要时会自己调 memory_read 读取。",
                            fontSize = 13.sp, color = AColors.Muted, lineHeight = 19.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        AgentTextField(
                            value = draft,
                            onValueChange = { draft = it.filter { c -> c.isDigit() } },
                            placeholder = MemoryStore.DEFAULT_BUDGET.toString(),
                            singleLine = true,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "范围 1,000 – 200,000 字符",
                            fontSize = 11.sp, color = AColors.Faint,
                        )
                    }
                },
                confirmButton = {
                    TextButton({
                        val n = draft.toIntOrNull() ?: MemoryStore.DEFAULT_BUDGET
                        budget = n.coerceIn(1000, 200000)
                        MemoryStore.setBudget(this@MemoryActivity, budget)
                        showBudgetDialog = false
                        toast("已设为 ${formatWithComma(budget)} 字符")
                    }) { Text("确定", color = AColors.Accent) }
                },
                dismissButton = {
                    TextButton({ showBudgetDialog = false }) { Text("取消") }
                },
            )
        }

        // ---------- 清空确认 ----------
        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                title = { Text("清空记忆？", fontWeight = FontWeight.Bold) },
                text = { Text("MEMORY.md 的内容会被全部删除，无法恢复。", fontSize = 14.sp) },
                confirmButton = {
                    TextButton({
                        val err = MemoryStore.clear(this@MemoryActivity)
                        if (err == null) {
                            text = ""
                            savedText = ""
                            showClearConfirm = false
                            toast("已清空")
                        } else {
                            toast(err)
                        }
                    }) { Text("清空", color = AColors.Danger) }
                },
                dismissButton = {
                    TextButton({ showClearConfirm = false }) { Text("取消") }
                },
            )
        }

    }

    /** 32000 -> "32,000"。 */
    private fun formatWithComma(n: Int): String {
        val s = n.toString()
        val sb = StringBuilder()
        s.forEachIndexed { i, c ->
            if (i > 0 && (s.length - i) % 3 == 0) sb.append(',')
            sb.append(c)
        }
        return sb.toString()
    }
}
