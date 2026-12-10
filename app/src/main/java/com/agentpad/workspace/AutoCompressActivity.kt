package com.agentpad.workspace

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.data.ChatStore
import com.agentpad.workspace.ui.*

class AutoCompressActivity : ComponentActivity() {

    /**
     * ⚠ 参数状态挂在 Activity 上，不放在 @Composable 里的 `remember`。
     *
     * 旧实现把 `enabled/阈値/...` 全部塞在 Content() 的 remember 里，
     * `persist()` 又是 Content() 内的局部函数，只有点 TopBar 的那个返回箭头
     * 才会被调用。于是：
     *   · 用户按**系统返回键 / 侧滑手势** → 直接 finish()，一个参数都没落盘；
     *   · 用户改了开关后切到后台被系统回收 → 同样全丢。
     * 表现就是「自动压缩开关打开了，回到对话里却完全不生效」。
     * 现在改成 Activity 字段 + onPause 兜底保存，任何退出路径都不会丢。
     */
    private var enabled by mutableStateOf(false)
    private var threshold by mutableStateOf("32000")
    private var keepRecent by mutableStateOf("32")
    private var summaryTokens by mutableStateOf("2000")

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // 每次都从存储读入。
        // ⚠ 不能只在 `state == null` 时读：Activity 字段不跨重建存活，旋转屏幕
        // 之后 savedInstanceState 非空，跳过读取就会让界面回落成默认值
        // （开关看起来被关掉了）。onPause 已经在重建前落过盘，这里读到的一定最新。
        enabled = ChatStore.autoCompressEnabled(this)
        threshold = ChatStore.autoCompressTokenThreshold(this).toString()
        keepRecent = ChatStore.autoCompressKeepRecent(this).toString()
        summaryTokens = ChatStore.autoCompressSummaryTokens(this).toString()
        setContent {
            AgentTheme {
                Content()
            }
        }
    }

    /** 把当前界面上的参数写回 SharedPreferences。幂等，可重复调用。 */
    private fun persist() {
        ChatStore.saveAutoCompressEnabled(this, enabled)
        ChatStore.saveAutoCompressTokenThreshold(this, threshold.toIntOrNull()?.coerceIn(2000, 200000) ?: 32000)
        ChatStore.saveAutoCompressKeepRecent(this, keepRecent.toIntOrNull()?.coerceIn(4, 128) ?: 32)
        ChatStore.saveAutoCompressSummaryTokens(this, summaryTokens.toIntOrNull()?.coerceIn(300, 8000) ?: 2000)
    }

    /**
     * 系统返回键 / 手势返回 / 切后台，全都走这里 —— 保证参数一定落盘。
     * 不放在 onDestroy：进程被杀时 onDestroy 不保证执行。
     */
    override fun onPause() {
        persist()
        super.onPause()
    }

    @Composable
    private fun Content() {
        SubPage(
            title = "自动压缩上下文",
            subtitle = "达到阈值自动生成摘要，无需手动点",
            onBack = {
                persist()
                finish()
            },
        ) {
            SectionLabel("开关")
            AgentCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动压缩", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink)
                        Text(
                            "开启后，每次回复结束后检查上下文大小，超过阈值就后台静默压缩（不弹窗、不打断对话）。",
                            fontSize = 12.sp, color = AColors.Muted, lineHeight = 17.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
            }

            Spacer(Modifier.height(14.dp))
            SectionLabel("参数")
            AgentCard {
                Column {
                    NumberField(
                        label = "触发阈值（tokens）",
                        hint = "上下文超过这个值就自动压缩，默认 32000",
                        value = threshold,
                        onValueChange = { threshold = it },
                    )
                    Spacer(Modifier.height(12.dp))
                    NumberField(
                        label = "保留最近消息数",
                        hint = "压缩后仍完整保留的最近几条消息，默认 32",
                        value = keepRecent,
                        onValueChange = { keepRecent = it },
                    )
                    Spacer(Modifier.height(12.dp))
                    NumberField(
                        label = "摘要目标（tokens）",
                        hint = "生成的摘要约多长，默认 2000",
                        value = summaryTokens,
                        onValueChange = { summaryTokens = it },
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            SectionLabel("说明")
            AgentCard {
                Column {
                    listOf(
                        "自动压缩只影响「发给模型的上下文」，原始聊天记录不会被删除。",
                        "压缩完成后，请求会携带摘要 + 最近消息，可随时在对话侧边栏撤回。",
                        "自动压缩没有次数上限：每积累够一段新对话就会再压一轮，旧摘要自动合并进新摘要。",
                        "检查发生在每轮回复结束时，所以本轮回复仍用完整上下文，压缩结果从下一轮生效。",
                        "参数修改后立即生效，下一次回复结束时按新参数判断。",
                    ).forEach {
                        Text(
                            "· $it", fontSize = 12.sp, color = AColors.Muted,
                            lineHeight = 18.sp, modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun NumberField(
        label: String,
        hint: String,
        value: String,
        onValueChange: (String) -> Unit,
    ) {
        Column {
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = AColors.Ink)
            AgentTextField(
                value = value,
                onValueChange = { v -> onValueChange(v.filter { it.isDigit() }) },
                placeholder = hint,
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                ),
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}