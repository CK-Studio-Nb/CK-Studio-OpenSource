// Composer 移植自 RikkaHub 3.1.1 ui/components/ai/ChatInput.kt（AGPL-3.0-only）。
//
// 【移植范围】
// 只搬「视觉骨架 + 交互手感」，不搬 RikkaHub 的业务依赖。
//   · Koin / Haze（毛玻璃）/ HugeIcons / ASR / MessageQueue / 补全弹窗 —— 全部剥离
//
// 【保留的视觉骨架】
//   1. 底部渐变遮罩：只画在输入框下方那一条，键盘弹出时跟着上移。
//   2. 外层卡片：圆角 + 1dp 描边，悬浮在消息列表之上（不贴屏幕左右边）。
//   3. 容器内 Column padding(h=8, v=4)，间距 2dp。
//   4. TextField 用 TextFieldLineLimits.MultiLine(maxHeightInLines=5)，
//      指示线全透明，容器色全透明（文字区自己不带框）。
//   5. 底部工具条：左侧可横滑区（附件/模型/思考/搜索），右侧 Send。
//   6. SendButton 三态：busy=DangerSoft、empty=SurfaceAlt、ready=Accent。

package com.agentpad.workspace.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.agentpad.workspace.ui.motion.pulseGlow
import com.agentpad.workspace.ui.motion.pulseRing

/**
 * 聊天输入框：悬浮圆角卡片，RikkaHub 3.1.1 视觉骨架 + 我们的数据接口。
 *
 * 数据流说明：RikkaHub 用 TextFieldState（Compose 新文本 API）做双向绑定，
 * 我们沿用 String + onValueChange，因为 ChatActivity 里还有一个隐藏 EditText
 * 作为 send()/附件的文本缓冲，两边必须镜像同步。这里在内部建一个
 * TextFieldState 做桥接，把它和外部 value 双向对齐。
 */
@Composable
fun AgentComposer(
    value: String,
    onValueChange: (String) -> Unit,
    modelName: String,
    reasoningLabel: String,
    busy: Boolean,
    attachments: List<Pair<com.agentpad.workspace.ChatAttachment.Item, String>> = emptyList(),
    onRemoveAttachment: (Int) -> Unit = {},
    onSend: () -> Unit,
    onStop: () -> Unit,
    onAttach: () -> Unit,
    onPickModel: () -> Unit,
    onPickReasoning: () -> Unit,
    onOpenLocator: () -> Unit = {},
    /** 长按发送：把内容送进对话但不触发模型回答。 */
    onSendWithoutAnswer: () -> Unit = {},
    modifier: Modifier = Modifier,
    floatingMode: Boolean = false,
    clearFocusSignal: Int = 0,
    /**
     * 输入框与屏幕底边之间的额外间距。
     *
     * 悬浮布局下这个值决定「浮起来多少」：越大，输入框离底边越远，
     * 下方露出的聊天内容越多。默认 8dp 是原分区布局留下的值；
     * 悬浮状态由 ChatActivity 传更大的值。
     */
    bottomGap: Dp = 8.dp,
) {
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    // RikkaHub 3.2.0 ChatPage:148–153: release Compose focus before hiding IME.
    LaunchedEffect(clearFocusSignal) {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    var focused by remember { mutableStateOf(false) }
    var fullScreen by remember { mutableStateOf(false) }
    // 只有纯文本为空且没有任何附件时才算「空」——
    // 否则只发附件（图片/文件不带文字）会被禁用按钮挡住，send() 明明支持这种发送。
    val empty = value.isBlank() && attachments.isEmpty()

    // 内部 TextFieldState：3.1.1 的 TextField 只吃这个。
    val textState = rememberTextFieldState(value)

    // 【双向同步 —— 修 "发送后输入框不清空"】
    //
    // 两条独立、互不打架的通道：
    //   1) 外部 → 内部：LaunchedEffect(value)，value 变了就重建 effect
    //   2) 内部 → 外部：LaunchedEffect(textState)，用 rememberUpdatedState
    //      拿最新的 value 做比较，避免把回声再写回去
    val currentValue by rememberUpdatedState(value)

    LaunchedEffect(value) {
        if (textState.text.toString() != value) {
            textState.edit {
                replace(0, length, value)
                selection = TextRange(value.length)
            }
        }
    }

    LaunchedEffect(textState) {
        snapshotFlow { textState.text.toString() }.collect { v ->
            if (v != currentValue) onValueChange(v)
        }
    }

    // 图片预览：记录从哪张图开始。图片索引在附件列表中的位置。
    var previewIndex by remember { mutableStateOf<Int?>(null) }
    previewIndex?.let { start ->
        val images = attachments.filter { it.first.image }.map { it.first.uri }
        if (images.isNotEmpty()) {
            val startImage = attachments.getOrNull(start)?.takeIf { it.first.image }
            val page = startImage?.let { images.indexOf(it.first.uri) }?.coerceAtLeast(0) ?: 0
            ImagePreviewDialog(
                images = images,
                initialPage = page,
                onDismissRequest = { previewIndex = null },
            )
        }
    }

    // ================= 底部渐变遮罩（2026-12-05 二次重写） =================
    //
    // 【当前形态（2026-12-05 六改，最终）】
    // 输入框只负责卡片本体：圆角 24dp、左右各 14dp 留白、1dp 描边、不透明底色。
    // 卡片下方只留 8dp 空气，到这里 composer 就结束了 ——
    // 「不漏字的那层封闭条 + 回答由 AI 生成，仅供参考」已经交给
    // activity_chat.xml 里的 chat_bottom_bar（独立 View，不属于输入框），
    // 由 ChatActivity.applyThemeToNativeUi() 跟随主题刷新颜色。
    //
    // 【两条踩过的坑，留档】
    // 1. 遮罩不能用 drawRect 铺满尺寸：Brush 的 tileMode 是 Clamp，
    //    startY 以上会被填成第一色（alpha 1.0 = Surface 实色），圆角外的角、
    //    左右留白、卡片上方全被同色填平，圆角在视觉上直接消失，只剩一个方块。
    // 2. 任何 alpha < 1.0 的「柔化」在深色底 + 白字上都会被看成没遮住：
    //    文字在 50% 处已经完全可读。要不漏字，只能不透明。

    Surface(
        color = Color.Transparent,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                // ⚠ 只保留 imePadding，去掉 navigationBarsPadding。
                //   ChatActivity 是 setDecorFitsSystemWindows(window, true)：窗口已经把
                //   导航栏那一条让出去了，内容区底部就在导航条上方。
                //   再叠一个 navigationBarsPadding 会白多一整条导航栏高度。
                .then(if (floatingMode) Modifier else Modifier.imePadding())
                // 卡片与页面底部固定栏（chat_bottom_bar）之间的 8dp 空气。
                // 提示行与不透明底栏都在 XML 里，composer 到这里就结束了。
                .padding(bottom = bottomGap),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            // ── 输入卡片本体 ───────────────────────────────────────────
            // 圆角用固定 24dp（不是 percent=50 的胶囊）：
            //   多行换行 / 附件行 / 全屏编辑时卡片会变高，percent 会把两侧
            //   拉成半椭圆，看着像一颗药丸；固定圆角不管多高都是同一个弧度，
            //   这也正是 ChatGPT / Cursor 这类「正常 agent」输入框的形态。
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    // 左右留白挂在卡片自己身上（不再是外层 Column 的 padding）：
                    // 这样下面那条渐变带才能铺满整行宽度，两侧 14dp 不会露出硬边。
                    .padding(horizontal = 14.dp),
                // ⚠ 2026-12-05 十三改：底部两角改成直角。
                //   卡片左右各悬浮 14dp，底部又与 32dp 底栏共线；四角全圆时，
                //   底部圆角切掉的那一小块会露出身后的对话背景（自定义背景图时尤其明显），
                //   和底栏的纸色一叠，就成了主人圈出来的「分层小角」。
                //   底部直角 + 底栏同色同宽 = 圆角缺口不存在，卡片与底栏连成一整块。
                // ⚠ 2026-12-05 十七改（最终方案）：顶部圆角 24dp、底部直角。
                //
                // 主人的要求：输入框四周露背景可以，但**绝不能露出任何文字**。
                // 底部如果保留圆角，圆角切出来的那两小块没有卡片遮盖，
                // 后面正好是滚动中的消息正文 —— 字就会从那两个角里漏出来（就是最初那个「小角」）。
                // 底部直角 = 缺口不存在 = 那个位置一个字都露不出来；
                // 左右两侧各 14dp 的悬浮缝与底部整条底栏，露出来的都是对话页面的背景，
                // 不是文字，符合要求。
                // ⚠ 2026-12-05 十九改：恢复四角 24dp 圆（主人要的「下面的圆形」）。
                //   圆角缺口之所以不会漏字，是因为列表改用 contentPadding 让位
                //   （ChatActivity: contentBottomPadding = composer 高 + 6dp + 40dp），
                //   Compose 的 contentPadding 连滚动过程中都不让内容画进该区域，
                //   所以缺口后面只有对话背景，没有正文。
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 0.dp,
                // 硬投影在深色主题 + 渐变底上会出现一圈脏边，改用 1dp 描边立边。
                shadowElevation = 0.dp,
                border = BorderStroke(1.dp, AColors.Line.copy(alpha = 0.75f)),
                // 底色必须完全不透明：否则背后消息正文会透进输入框压在字上。
                color = AColors.Surface,
            ) {
                Column(
                    // 2026-12-05 三改：vertical 6 → 4。
                    // 主人说「有点太高了」——除了把整块往下移（ChatActivity 的
                    // composerScrimGap 32→20），卡片自身也各收 2dp，
                    // 单行态整卡从 102dp 降到 98dp，不会显得空。
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (attachments.isNotEmpty()) {
                        AttachmentChipRow(
                            attachments = attachments,
                            onRemove = onRemoveAttachment,
                            onPreview = { previewIndex = it },
                        )
                    }

                    // 文本输入行
                    TextField(
                        state = textState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focused = it.isFocused }
                            .animateContentSize(),
                        shape = RoundedCornerShape(18.dp),
                        placeholder = {
                            Text("输入消息与 AI 聊天…", color = AColors.Faint, fontSize = 15.sp)
                        },
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Default,
                        ),
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                        trailingIcon = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                // 只有聚焦时才显示全屏按钮
                                if (focused && !floatingMode) {
                                    ActionIconButton(onClick = { fullScreen = true }) {
                                        Icon(
                                            Icons.Outlined.Fullscreen,
                                            contentDescription = "全屏编辑",
                                            tint = ChatMuted,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        },
                    )

                    // 底部工具条：左段可横滑（附件 / 模型 / 思考强度 / 搜索），右段发送
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 附件（3.1.1 的 Add01 在右侧，我们保留在左侧，
                            // 因为我们的附件行是独立的，放左侧更顺手）
                            if (!floatingMode) ActionIconButton(onClick = onAttach) {
                                Icon(
                                    Icons.Outlined.Add,
                                    contentDescription = "添加附件",
                                    tint = ChatMuted,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            // 模型选择：只显示 LOGO（模型名在顶栏副标题里已有）
                            ModelChip(modelName = modelName, onClick = onPickModel)
                            // 思考强度：文字 Chip（带文字可点）
                            Chip(text = reasoningLabel, onClick = onPickReasoning, tint = ChatReasoning)
                            // 消息定位（我们独有）
                            ActionIconButton(onClick = onOpenLocator) {
                                Icon(
                                    Icons.Outlined.Search,
                                    contentDescription = "跳转到消息",
                                    tint = ChatMuted,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }

                        Spacer(Modifier.width(4.dp))

                        AnimatedVisibility(
                            visible = true,
                            enter = fadeIn() + scaleIn(),
                            exit = fadeOut() + scaleOut(),
                        ) {
                            SendButton(
                                busy = busy,
                                empty = empty,
                                onClick = { if (busy) onStop() else onSend() },
                                onLongClick = { if (!busy) onSendWithoutAnswer() },
                            )
                        }
                    }
                }
            }

        }
    }

    // 3.1.1 的 FullScreenEditor
    if (fullScreen) {
        FullScreenEditor(
            textState = textState,
            placeholder = "输入消息与 AI 聊天…",
        ) { fullScreen = false }
    }
}

/** 3.1.1 的 ActionIconButton：32dp 正圆、透明底、图标居中。 */
@Composable
private fun ActionIconButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(32.dp),
        shape = CircleShape,
        tonalElevation = 0.dp,
        color = Color.Transparent,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

/**
 * 文字 Chip（思考强度档位，如「自动 / 低 / 中 / 高 / 超高」）。
 *
 * 形态对齐验收截图：底色 = 档位色的 14% 透明，文字 = 档位色本身，
 * 圆角 15dp、最小高度 30dp。档位越高 tint 越亮（由 ChatReasoning 给），
 * 所以「超高」天然比「低」更醒目，不需要再单独配色。
 */
@Composable
private fun Chip(text: String, onClick: () -> Unit, tint: Color = ChatMuted) {
    Surface(
        color = tint.copy(alpha = 0.14f),
        shape = RoundedCornerShape(15.dp),
        modifier = Modifier.clickable { onClick() },
    ) {
        Box(
            modifier = Modifier.defaultMinSize(minWidth = 40.dp, minHeight = 30.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                color = tint,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
    }
}

/**
 * 模型按钮：只显示品牌 LOGO（2026-11-10 按主人要求改）。
 *
 * 参考源码 RikkaHub 就是这个形态：底栏只放一个小图标，模型名在顶栏副标题里已经有了。
 * 认不出品牌时 [AutoModelLogo] 内部退化成首字母圆角块，所以永远有个可点、
 * 可辨识的方块，不会出现空白。
 */
@Composable
private fun ModelChip(modelName: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        AutoModelLogo(name = modelName, size = 24.dp)
    }
}

/**
 * 3.1.1 的 SendButton 三态配色 + 尺寸：
 *   busy  → DangerSoft / Danger，图标 Close（停止）
 *   empty → SurfaceAlt / Faint，图标 ArrowUpward（禁用态，灰度）
 *   ready → Accent / White，图标 ArrowUpward
 * 差异：3.1.1 用 combinedClickable 区分短按/长按，我们照做。
 */
@Composable
private fun SendButton(
    busy: Boolean,
    empty: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when {
        busy -> AColors.DangerSoft
        empty -> AColors.SurfaceAlt
        else -> ChatAccent
    }
    val contentColor = when {
        busy -> AColors.Danger
        empty -> AColors.Faint
        else -> Color.White
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(32.dp)
            // 动效 1：可发送时，按钮外围一圈呼吸光晕（8%→34% 透明度）
            .then(
                if (!busy && !empty) {
                    Modifier.pulseGlow(ChatAccent, radius = 15.dp, minAlpha = 0.08f, maxAlpha = 0.34f)
                } else {
                    Modifier
                },
            )
            // 动效 2：忙碌（可停止）时，向外扩散两圈脉冲环，节奏 1.9s
            .then(
                if (busy) {
                    Modifier.pulseRing(AColors.Danger, maxSpread = 12.dp, ringCount = 2)
                } else {
                    Modifier
                },
            )
            .clip(CircleShape)
            .combinedClickable(
                enabled = busy || !empty,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = CircleShape,
            color = containerColor,
            content = {},
        )
        AnimatedVisibility(
            visible = busy,
            enter = scaleIn() + fadeIn(),
            exit = scaleOut() + fadeOut(),
        ) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = "停止",
                tint = contentColor,
                modifier = Modifier.size(19.dp),
            )
        }
        AnimatedVisibility(
            visible = !busy,
            enter = scaleIn() + fadeIn(),
            exit = scaleOut() + fadeOut(),
        ) {
            Icon(
                Icons.Outlined.ArrowUpward,
                contentDescription = "发送",
                tint = contentColor,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

/**
 * 3.1.1 的 FullScreenEditor：全屏 BasicAlertDialog，
 * 从底部弹出 90% 高度的面板，圆角 32dp 的 TextField。
 *
 * BasicAlertDialog 在 material3 里仍是 experimental，必须显式 OptIn，
 * 否则编译报 "This material API is experimental"（实测行 458）。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun FullScreenEditor(
    textState: TextFieldState,
    placeholder: String,
    onDone: () -> Unit,
) {
    BasicAlertDialog(
        onDismissRequest = { onDone() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding(),
            verticalArrangement = Arrangement.Bottom,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                color = AColors.Surface,
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row {
                        TextButton(onClick = { onDone() }) {
                            Text("保存", color = ChatAccent)
                        }
                    }
                    TextField(
                        state = textState,
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .fillMaxSize(),
                        shape = RoundedCornerShape(32.dp),
                        placeholder = { Text(placeholder, color = AColors.Faint) },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                        ),
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                    )
                }
            }
        }
    }
}