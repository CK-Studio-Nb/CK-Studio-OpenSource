package com.agentpad.workspace.hub.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentpad.workspace.hub.bridge.CallRecord
import com.agentpad.workspace.hub.bridge.DotShape
import com.agentpad.workspace.hub.data.Login
import com.agentpad.workspace.hub.proto.Wire
import com.agentpad.workspace.ui.AColors
import com.agentpad.workspace.ui.AgentCard
import com.agentpad.workspace.ui.AgentTextField
import com.agentpad.workspace.ui.SectionLabel
import com.agentpad.workspace.ui.SubPage

/**
 * CK Studio 的全部界面。
 *
 * 为什么重写而不是沿用原来的 Material 页面：
 *   原版是独立 App 的 Scaffold + NavigationBar + TopAppBar，跟本应用任何一页都不像。
 *   这里统一成本应用的 SubPage / AgentCard / SectionLabel / ActionRow 体系，
 *   配色全部走 AColors（跟主题、跟深色），标题固定 HUB_TITLE（CK Studio），
 *   左上是 SubPage 自带的返回箭头 → onBack()。
 *
 * 行为不变的部分：每个控件仍调用宿主传进来的同一个回调，状态仍由 HubActivity 持有。
 */
@Composable
fun HubUi(
    state: HubState,
    onBack: () -> Unit,
    onStartBridge: (Int) -> Unit,
    onStopBridge: () -> Unit,
    onLogin: (Wire.Region) -> Unit,
    onAddAccount: (Wire.Region) -> Unit,
    onLogout: () -> Unit,
    onClearCalls: () -> Unit,
    onOpenCallSettings: () -> Unit,
    onOpenModelStats: () -> Unit,
    onDismissModelStats: () -> Unit,
    onDismissCallSettings: () -> Unit,
    onCallLimitChange: (Int) -> Unit,
    onRefreshCalls: () -> Unit,
    onSwitchRealm: (Wire.Region) -> Unit,
    onSwitchAccount: (String) -> Unit,
    onDeleteAccount: (String) -> Unit,
    onOpenCredentialDetails: () -> Unit,
    onDismissCredentialDetails: () -> Unit,
    onCopyField: (String, String) -> Unit,
    onCheckin: () -> Unit,
    onCheckinAll: () -> Unit,
    onRefreshBalance: () -> Unit,
    onStreakBonus: () -> Unit,
    onActivityReport: () -> Unit,
    onTravel: () -> Unit,
    onNightOwl: () -> Unit,
    onCopyEndpoint: () -> Unit,
    onCopyModel: (String) -> Unit,
    onRequestNotifications: () -> Unit,
    onRefreshModels: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestOverlay: () -> Unit,
    onOverlayOpacity: (Float) -> Unit,
    onOverlayLocked: (Boolean) -> Unit,
    onSaveKey: (String) -> Unit,
    onToggleLan: (Boolean) -> Unit,
    onSaveLanKey: (String) -> Unit,
    onToggleStealth: (Boolean) -> Unit,
    onDotColor: (Int) -> Unit,
    onDotSize: (Int) -> Unit,
    onDotShape: (DotShape) -> Unit,
    onDotAlpha: (Float) -> Unit,
    onBurnIn: (Boolean) -> Unit,
    onBurnInInterval: (Long) -> Unit,
    onAdjustDot: (Boolean) -> Unit,
    onDismissCheckin: () -> Unit,
    showHelp: Boolean,
    onShowHelp: () -> Unit,
    onDismissHelp: () -> Unit,
    onTabShown: (HubTab) -> Unit = {},
) {
    var tab by remember { mutableStateOf(HubTab.Credential) }
    LaunchedEffect(tab) { onTabShown(tab) }

    SubPage(
        title = HUB_TITLE,
        subtitle = HUB_SUBTITLE,
        onBack = onBack,
    ) {
        HubTabBar(selected = tab, onSelect = { tab = it })
        // 页签切换：按方向滑入/滑出并淡变，配合 expandVertically 消除高度跳变。
        val density = LocalDensity.current
        val swipeThresholdPx = with(density) { 56.dp.toPx() }
        AnimatedContent(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .padding(top = 8.dp)
                .pointerInput(HubTab.entries.size) {
                    var travelled = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { travelled = 0f },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            travelled += dragAmount
                        },
                        onDragEnd = {
                            val index = tab.ordinal
                            if (travelled <= -swipeThresholdPx && index < HubTab.entries.lastIndex) {
                                tab = HubTab.entries[index + 1]
                            } else if (travelled >= swipeThresholdPx && index > 0) {
                                tab = HubTab.entries[index - 1]
                            }
                        },
                        onDragCancel = { travelled = 0f },
                    )
                },
            targetState = tab,
            transitionSpec = {
                val forward = targetState.ordinal > initialState.ordinal
                (slideInHorizontally(
                    animationSpec = tween(320, easing = FastOutSlowInEasing),
                ) { width -> if (forward) width / 6 else -width / 6 } +
                    fadeIn(tween(260))) togetherWith
                    (slideOutHorizontally(
                        animationSpec = tween(260, easing = FastOutSlowInEasing),
                    ) { width -> if (forward) -width / 8 else width / 8 } +
                        fadeOut(tween(200))) using SizeTransform(clip = true)
            },
            label = "hub-tab",
        ) { current ->
            when (current) {
            HubTab.Credential -> CredentialPage(
                state = state,
                onLogin = onLogin,
                onAddAccount = onAddAccount,
                onLogout = onLogout,
                onSwitchRealm = onSwitchRealm,
                onSwitchAccount = onSwitchAccount,
                onDeleteAccount = onDeleteAccount,
                onOpenCredentialDetails = onOpenCredentialDetails,
            )
            HubTab.Bridge -> BridgePage(
                state = state,
                onStartBridge = onStartBridge,
                onStopBridge = onStopBridge,
                onCopyEndpoint = onCopyEndpoint,
                onSaveKey = onSaveKey,
                onToggleLan = onToggleLan,
                onSaveLanKey = onSaveLanKey,
                onToggleStealth = onToggleStealth,
                onOverlayOpacity = onOverlayOpacity,
                onOverlayLocked = onOverlayLocked,
                onRequestOverlay = onRequestOverlay,
                onRequestNotifications = onRequestNotifications,
                onRequestBatteryExemption = onRequestBatteryExemption,
                onDotColor = onDotColor,
                onDotSize = onDotSize,
                onDotShape = onDotShape,
                onDotAlpha = onDotAlpha,
                onBurnIn = onBurnIn,
                onBurnInInterval = onBurnInInterval,
                onAdjustDot = onAdjustDot,
                onRefreshModels = onRefreshModels,
                onCopyModel = onCopyModel,
            )
            HubTab.Calls -> CallsPage(
                state = state,
                onRefreshCalls = onRefreshCalls,
                onClearCalls = onClearCalls,
                onOpenCallSettings = onOpenCallSettings,
                onOpenModelStats = onOpenModelStats,
            )
            HubTab.Rewards -> RewardsPage(
                state = state,
                onCheckin = onCheckin,
                onCheckinAll = onCheckinAll,
                onRefreshBalance = onRefreshBalance,
                onStreakBonus = onStreakBonus,
                onActivityReport = onActivityReport,
                onTravel = onTravel,
                onNightOwl = onNightOwl,
            )
            }
        }
        Spacer(Modifier.height(28.dp))
    }

    if (state.showCredentialDrawer) {
        CredentialDetailDialog(state = state, onCopyField = onCopyField, onDismiss = onDismissCredentialDetails)
    }
    if (state.showLogoutConfirm) {
        ConfirmDialog(
            title = "退出登录",
            message = "这会清除国内外两个版本的全部账号凭证，本地转发端点会同时停止。",
            confirm = "退出并清除",
            danger = true,
            onConfirm = onLogout,
            onDismiss = onLogout,
        )
    }
    if (state.checkinMessage.isNotBlank()) {
        CheckinResultDialog(state = state, onDismiss = onDismissCheckin)
    }
    if (state.showModelStats) {
        ModelStatsDialog(state = state, onDismiss = onDismissModelStats)
    }
    if (state.showCallSettings) {
        CallSettingsDialog(
            state = state,
            onLimitChange = onCallLimitChange,
            onClear = onClearCalls,
            onDismiss = onDismissCallSettings,
        )
    }
    if (showHelp) {
        HelpDialog(state = state, onCopyEndpoint = onCopyEndpoint, onDismiss = onDismissHelp)
    }
}

/* ------------------------------------------------------------------ */
/* 顶部标签                                                            */
/* ------------------------------------------------------------------ */

@Composable
private fun HubTabBar(selected: HubTab, onSelect: (HubTab) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HubTab.entries.forEach { entry ->
            HubPill(
                text = entry.label,
                selected = entry == selected,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(entry) },
            )
        }
    }
}

@Composable
private fun HubPill(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 900f),
        label = "pill-press",
    )
    val bg by animateColorAsState(
        targetValue = if (selected) AColors.AccentGhost else AColors.SurfaceAlt,
        animationSpec = tween(220),
        label = "pill-bg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) AColors.Accent else AColors.InkSoft,
        animationSpec = tween(220),
        label = "pill-fg",
    )
    Box(
        modifier = modifier
            .height(34.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                // 一次性动作用全局节流：连点不会触发两遍登录/两遍复制
                onClick = { if (com.agentpad.workspace.ui.ClickGuard.allow()) onClick() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            // ⚠ 2026-12-06 修复「本地端点」页 Tab 文字叠字：
            //   外层 Box 固定 height(34.dp)，原来 Text 没限制行数 ——
            //   一旦标签（如「本地端点」）在窄屏/大字体下换行，第二行会被 clip 切掉，
            //   视觉上就是和相邻 Pill 的半个字叠在一起。这里强制单行 + 省略号 + 水平内边距。
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
}

/* ------------------------------------------------------------------ */
/* 账号页                                                              */
/* ------------------------------------------------------------------ */

@Composable
private fun CredentialPage(
    state: HubState,
    onLogin: (Wire.Region) -> Unit,
    onAddAccount: (Wire.Region) -> Unit,
    onLogout: () -> Unit,
    onSwitchRealm: (Wire.Region) -> Unit,
    onSwitchAccount: (String) -> Unit,
    onDeleteAccount: (String) -> Unit,
    onOpenCredentialDetails: () -> Unit,
) {
    // animateContentSize：这一页里任何区块展开/收起、列表增减，高度都平滑过渡。
    Column(Modifier.fillMaxWidth().animateContentSize(spring(stiffness = 520f, dampingRatio = 0.85f))) {
    SectionLabel("版本")
    AgentCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Login.Realm.entries.forEach { realm ->
                val region = if (realm == Login.Realm.GLOBAL) Wire.Region.GLOBAL else Wire.Region.CN
                HubPill(
                    text = realm.label,
                    selected = state.realm == region,
                    modifier = Modifier.weight(1f),
                    onClick = { onSwitchRealm(region) },
                )
            }
        }
        Text(
            "国内版与国际版是两套独立账号体系，可以各登录一个，切换即时生效。",
            fontSize = 11.sp, color = AColors.Muted, lineHeight = 16.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }

    SectionLabel("当前账号")
    if (state.credential == null) {
        AgentCard {
            Text("尚未登录", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink)
            Text(
                "登录后本机即可起一个 OpenAI 兼容端点，供其他 App / 脚本直接使用。",
                fontSize = 12.sp, color = AColors.Muted, lineHeight = 17.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Box(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubActionButton("登录国内版", primary = true, modifier = Modifier.weight(1f)) {
                        onLogin(Wire.Region.CN)
                    }
                    HubActionButton("登录国际版", primary = false, modifier = Modifier.weight(1f)) {
                        onLogin(Wire.Region.GLOBAL)
                    }
                }
            }
        }
    } else {
        AgentCard(onClick = onOpenCredentialDetails) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        state.credential!!.nickname.ifBlank { state.credential!!.uid.take(8) },
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink,
                    )
                    Text(
                        "有效期：${state.expiryText.ifBlank { "未知" }}",
                        fontSize = 11.sp, color = AColors.Muted,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Text(
                    if (state.realm == Wire.Region.GLOBAL) "国际版" else "国内版",
                    fontSize = 11.sp, color = AColors.Accent,
                )
            }
            Text("点击查看凭证详情", fontSize = 11.sp, color = AColors.Faint,
                modifier = Modifier.padding(top = 8.dp))
        }
    }

    SectionLabel("账号列表（${state.accounts.values.sumOf { it.size }}）")
    AgentCard {
        val list = state.accounts[state.realm].orEmpty()
        if (list.isEmpty()) {
            Text("这个版本下还没有账号", fontSize = 12.sp, color = AColors.Muted)
        } else {
            list.forEachIndexed { index, account ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            account.label + if (account.id == state.activeAccountId) " · 使用中" else "",
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (account.id == state.activeAccountId) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (account.id == state.activeAccountId) AColors.Accent else AColors.Ink,
                        )
                        Text(
                            account.uid.take(12),
                            fontSize = 10.sp, color = AColors.Faint,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        "删除",
                        fontSize = 11.sp, color = AColors.Danger,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onDeleteAccount(account.id) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                    if (account.id != state.activeAccountId) {
                        Text(
                            "切换",
                            fontSize = 11.sp, color = AColors.Accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSwitchAccount(account.id) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }

    // 多账户入口：登录后仍然可以继续往同一个版本里加账号（内层是 add-or-replace，
    // 同一个 uid 再登一次只会刷新 token，不会变成两个重复条目）。
    if (state.hasAnyCredential) {
        Spacer(Modifier.height(10.dp))
        AgentCard {
            Text(
                "添加账号",
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink,
            )
            Text(
                "同一个版本可以保存多个账号，随时切换；再登录一次只是刷新，不会重复。",
                fontSize = 11.sp, color = AColors.Muted, lineHeight = 16.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Box(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubActionButton("添加国内版账号", primary = true, modifier = Modifier.weight(1f)) {
                        onAddAccount(Wire.Region.CN)
                    }
                    HubActionButton("添加国际版账号", primary = false, modifier = Modifier.weight(1f)) {
                        onAddAccount(Wire.Region.GLOBAL)
                    }
                }
            }
        }
    }

    if (state.hasAnyCredential) {
        Spacer(Modifier.height(10.dp))
        AgentCard(onClick = onLogout) {
            Text("退出登录（清除全部账号）", fontSize = 13.sp, color = AColors.Danger)
        }
    }
    }
}

/* ------------------------------------------------------------------ */
/* 本地端点页                                                          */
/* ------------------------------------------------------------------ */

@Composable
private fun BridgePage(
    state: HubState,
    onStartBridge: (Int) -> Unit,
    onStopBridge: () -> Unit,
    onCopyEndpoint: () -> Unit,
    onSaveKey: (String) -> Unit,
    onToggleLan: (Boolean) -> Unit,
    onSaveLanKey: (String) -> Unit,
    onToggleStealth: (Boolean) -> Unit,
    onOverlayOpacity: (Float) -> Unit,
    onOverlayLocked: (Boolean) -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onDotColor: (Int) -> Unit,
    onDotSize: (Int) -> Unit,
    onDotShape: (DotShape) -> Unit,
    onDotAlpha: (Float) -> Unit,
    onBurnIn: (Boolean) -> Unit,
    onBurnInInterval: (Long) -> Unit,
    onAdjustDot: (Boolean) -> Unit,
    onRefreshModels: () -> Unit,
    onCopyModel: (String) -> Unit,
) {
    // 这一页里任何区块展开/收起、列表增减，高度都平滑过渡。
    Column(Modifier.fillMaxWidth().animateContentSize(spring(stiffness = 520f, dampingRatio = 0.85f))) {
    var portText by remember { mutableStateOf(state.port.toString()) }
    var dotRowWidth by remember { mutableStateOf(0f) }
    var keyText by remember { mutableStateOf(state.secret) }
    var lanKeyText by remember { mutableStateOf(state.lanKey) }

    SectionLabel("端点")
    AgentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // ⚠ 2026-12-06 修复：列与 Switch 之间没有让位，地址行在窄屏换行时会顶到开关上。
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    if (state.bridgeRunning) "运行中" else "已停止",
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = if (state.bridgeRunning) AColors.Success else AColors.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (state.bridgeRunning) "127.0.0.1:${state.port}" else "启动后本机即可访问",
                    fontSize = 11.sp, color = AColors.Faint,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Switch(
                checked = state.bridgeRunning,
                onCheckedChange = { on ->
                    if (on) onStartBridge(portText.toIntOrNull() ?: 8765) else onStopBridge()
                },
            )
        }
        Spacer(Modifier.height(12.dp))
        Text("端口", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AColors.InkSoft)
        AgentTextField(
            value = portText,
            onValueChange = { v -> portText = v.filter { it.isDigit() }.take(5) },
            placeholder = "8765",
            modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text("本机密钥", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AColors.InkSoft)
        AgentTextField(
            value = keyText,
            onValueChange = { keyText = it },
            placeholder = "客户端调用时要带的 apiKey",
            modifier = Modifier.padding(top = 6.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
            HubActionButton("保存密钥", primary = true, modifier = Modifier.weight(1f)) { onSaveKey(keyText) }
            HubActionButton("随机生成", primary = false, modifier = Modifier.weight(1f)) {
                keyText = randomKey()
                onSaveKey(keyText)
            }
        }
    }

    SectionLabel("端点地址")
    AgentCard(onClick = onCopyEndpoint) {
        KeyValueRow("baseUrl", "http://127.0.0.1:${state.port}/v1")
        Spacer(Modifier.height(8.dp))
        KeyValueRow("apiKey", state.secret)
        Text("点击卡片复制 baseUrl", fontSize = 11.sp, color = AColors.Faint,
            modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(10.dp))
        HubActionButton("复制完整地址", primary = false, modifier = Modifier.fillMaxWidth()) { onCopyEndpoint() }
    }

    SectionLabel("局域网访问")
    AgentCard {
        SwitchRow(
            title = "允许局域网调用",
            subtitle = "同一 Wi-Fi 下的电脑、平板可以直接用手机这个端点",
            checked = state.lanEnabled,
            onChange = onToggleLan,
        )
AnimatedVisibility(
            visible = state.lanEnabled,
            enter = expandVertically(
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 480f),
                expandFrom = Alignment.Top,
            ) + fadeIn(tween(220)),
            exit = shrinkVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(tween(160)),
        ) {
            // ⚠ 2026-12-07 修复「本地端点页 UI 重叠」的真正根因：
            //   AnimatedVisibility 的 content 只有一个布局槽位，直接在里面并排写多个元素
            //   （Spacer / Text / 输入框 / 按钮行）时，它们会**叠在同一个位置绘制**，
            //   而不是像 Column 那样纵向排列。表现就是截图里：
            //     · 「保存 / 随机生成」压住局域网密钥输入框
            //     · 「临时可拖动」压住「圆点每隔一段时间挪位置…」说明文字
            //   这里给三处展开区统一包一层 Column，让内容恢复纵向流式布局。
            Column {
            Spacer(Modifier.height(10.dp))
            Text("局域网地址", fontSize = 11.sp, color = AColors.Muted)
            Text(
                state.lanAddresses.joinToString("\n").ifBlank { "未获取到本机局域网地址" },
                fontSize = 12.sp, color = AColors.Ink,
                fontFamily = FontFamily.Monospace, lineHeight = 18.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text("局域网密钥", fontSize = 11.sp, color = AColors.Muted)
            AgentTextField(
                value = lanKeyText,
                onValueChange = { lanKeyText = it },
                placeholder = "局域网客户端要带的 apiKey",
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                HubActionButton("保存", primary = true, modifier = Modifier.weight(1f)) { onSaveLanKey(lanKeyText) }
                HubActionButton("随机生成", primary = false, modifier = Modifier.weight(1f)) {
                    lanKeyText = randomKey()
                    onSaveLanKey(lanKeyText)
                }
            }
            }
        }
    }

    SectionLabel("保活与悬浮窗")
    AgentCard {
        SwitchRow(
            title = "悬浮窗状态面板",
            subtitle = if (state.overlayAllowed) "已授权：面板可见，避免后台被冻结" else "需要「显示在其他应用上层」权限",
            checked = state.overlayAllowed,
            onChange = { if (it) onRequestOverlay() },
        )
        Spacer(Modifier.height(10.dp))
        Text("面板透明度  ${(state.overlayOpacity * 100).toInt()}%", fontSize = 12.sp, color = AColors.InkSoft)
        Slider(
            value = state.overlayOpacity,
            onValueChange = onOverlayOpacity,
            valueRange = 0.2f..1f,
        )
        SwitchRow(
            title = "固定位置",
            subtitle = "关闭后可拖动面板",
            checked = state.overlayLocked,
            onChange = onOverlayLocked,
        )
        SwitchRow(
            title = "隐匿模式",
            subtitle = "面板收成一个可自定义的小圆点",
            checked = state.stealthEnabled,
            onChange = onToggleStealth,
        )
AnimatedVisibility(
            visible = state.stealthEnabled,
            enter = expandVertically(
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 480f),
                expandFrom = Alignment.Top,
            ) + fadeIn(tween(220)),
            exit = shrinkVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(tween(160)),
        ) {
            Column {
            Spacer(Modifier.height(10.dp))
            Text("圆点大小  ${state.dotSize}dp", fontSize = 12.sp, color = AColors.InkSoft)
            Slider(
                value = state.dotSize.toFloat(),
                onValueChange = { v -> onDotSize(v.toInt()) },
                valueRange = 6f..24f,
                steps = 17,
            )
            Text("圆点透明度  ${(state.dotAlpha * 100).toInt()}%", fontSize = 12.sp, color = AColors.InkSoft)
            Slider(value = state.dotAlpha, onValueChange = onDotAlpha, valueRange = 0.2f..1f)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DotShape.entries.forEach { shape ->
                    HubPill(
                        text = shape.label,
                        selected = state.dotShape == shape,
                        modifier = Modifier.weight(1f),
                        onClick = { onDotShape(shape) },
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("圆点颜色", fontSize = 12.sp, color = AColors.InkSoft)
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .onSizeChanged { dotRowWidth = it.width.toFloat() }
                    .pointerInput(DOT_COLORS.size) {
                        var travelled = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { travelled = 0f },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                travelled += dragAmount
                            },
                            onDragEnd = {
                                if (dotRowWidth > 0f) {
                                    val step = dotRowWidth / DOT_COLORS.size
                                    val moves = (travelled / step).toInt()
                                    if (moves != 0) {
                                        val current = DOT_COLORS.indexOf(state.dotColor).let { if (it < 0) 0 else it }
                                        val next = (current + moves).coerceIn(0, DOT_COLORS.lastIndex)
                                        onDotColor(DOT_COLORS[next])
                                    }
                                }
                                travelled = 0f
                            },
                            onDragCancel = { travelled = 0f },
                        )
                    },
            ) {
                DOT_COLORS.forEach { argb ->
                    Box(
                        Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(Color(argb))
                            .clickable { onDotColor(argb) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            SwitchRow(
                title = "防烧屏",
                subtitle = "圆点每隔一段时间挪位置，避免像素长时间点亮",
                checked = state.burnInEnabled,
                onChange = onBurnIn,
            )
                AnimatedVisibility(
                visible = state.burnInEnabled,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 480f),
                    expandFrom = Alignment.Top,
                ) + fadeIn(tween(220)),
                exit = shrinkVertically(
                    animationSpec = tween(240, easing = FastOutSlowInEasing),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(160)),
        ) {
            Column {
                Text("移动间隔  ${state.burnInIntervalMs / 1000}s", fontSize = 12.sp, color = AColors.InkSoft)
                Slider(
                    value = state.burnInIntervalMs / 1000f,
                    onValueChange = { v -> onBurnInInterval((v * 1000).toLong()) },
                    valueRange = 30f..600f,
                )
            }
            }
            Spacer(Modifier.height(8.dp))
            HubActionButton(
                if (state.adjustingDot) "完成调整" else "临时可拖动",
                primary = false,
                modifier = Modifier.fillMaxWidth(),
            ) { onAdjustDot(!state.adjustingDot) }
            }
        }
    }

    SectionLabel("系统权限")
    AgentCard {
        SwitchRow(
            title = "通知",
            subtitle = if (state.notificationsAllowed) "已允许：端点运行时常驻通知" else "未允许：后台可能被系统回收",
            checked = state.notificationsAllowed,
            onChange = { if (!it) onRequestNotifications() },
        )
        SwitchRow(
            title = "忽略电池优化",
            subtitle = if (state.batteryExempt) "已豁免：长时间后台不易被杀" else "未豁免：息屏久了服务可能被冻结",
            checked = state.batteryExempt,
            onChange = { if (!it) onRequestBatteryExemption() },
        )
    }

    SectionLabel("可用模型（${state.models.size}）", action = {
        Text(
            if (state.loading == Loading.MODELS) "获取中…" else "重新获取",
            fontSize = 12.sp, color = AColors.Accent,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onRefreshModels() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    })
    AgentCard {
        if (state.models.isEmpty()) {
            Text("还没有模型列表，登录后点「重新获取」", fontSize = 12.sp, color = AColors.Muted)
        } else {
            state.models.forEachIndexed { index, model ->
                if (index > 0) Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            model.name.ifBlank { model.id },
                            fontSize = 13.sp, color = AColors.Ink,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                if (model.vendor.isNotBlank()) append(model.vendor).append(" · ")
                                if (model.contextWindow > 0) append("${model.contextWindow / 1000}K").append(" · ")
                                append(model.rate.ifBlank { "点数未知" })
                            },
                            fontSize = 10.sp, color = AColors.Faint,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        "复制",
                        fontSize = 11.sp, color = AColors.Accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onCopyModel(model.id) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
    }
}

/* ------------------------------------------------------------------ */
/* 调用记录页                                                          */
/* ------------------------------------------------------------------ */

@Composable
private fun CallsPage(
    state: HubState,
    onRefreshCalls: () -> Unit,
    onClearCalls: () -> Unit,
    onOpenCallSettings: () -> Unit,
    onOpenModelStats: () -> Unit,
) {
    // 这一页里任何区块展开/收起、列表增减，高度都平滑过渡。
    Column(Modifier.fillMaxWidth().animateContentSize(spring(stiffness = 520f, dampingRatio = 0.85f))) {
    val totals = state.accountTotals.total
    SectionLabel("汇总", action = {
        Text(
            "刷新", fontSize = 12.sp, color = AColors.Accent,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onRefreshCalls() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    })
    AgentCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("调用", totals.calls.toString(), AColors.Accent, Modifier.weight(1f))
            StatTile("失败", totals.failures.toString(), AColors.Danger, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Tokens", formatCount(totals.totalTokens), AColors.Violet, Modifier.weight(1f))
            StatTile("积分", formatCredits(totals.credits), AColors.Amber, Modifier.weight(1f))
        }
    }

    SectionLabel("最近调用（保留 ${state.callLogLimit} 条）", action = {
        Text(
            "设置", fontSize = 12.sp, color = AColors.Accent,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onOpenCallSettings() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    })
    AgentCard {
        if (state.calls.isEmpty()) {
            Text("还没有调用记录", fontSize = 12.sp, color = AColors.Muted)
        } else {
            state.calls.take(60).forEachIndexed { index, record ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                CallRow(record)
            }
            if (state.calls.size > 60) {
                Text(
                    "仅显示最近 60 条，完整统计见「模型用量」",
                    fontSize = 11.sp, color = AColors.Faint,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HubActionButton("模型用量", primary = false, modifier = Modifier.weight(1f)) { onOpenModelStats() }
        HubActionButton("清空记录", primary = false, modifier = Modifier.weight(1f)) { onClearCalls() }
    }
    }
}

@Composable
private fun CallRow(record: CallRecord) {
    val ok = record.outcome == CallRecord.Outcome.OK
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (ok) AColors.Success else AColors.Danger),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                record.model.ifBlank { "未知模型" },
                fontSize = 12.sp, color = AColors.Ink,
                maxLines = 1,
            )
            Text(
                buildString {
                    append(record.timeText)
                    append(" · ")
                    append(formatCount(record.totalTokens.toLong()))
                    append(" tok")
                    if (record.credits > 0) append(" · ${formatCredits(record.credits)} 积分")
                    if (record.isRemote) append(" · ${record.sourceIp}")
                },
                fontSize = 10.sp, color = AColors.Faint,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (!ok && record.detail.isNotBlank()) {
                Text(
                    record.detail.take(90),
                    fontSize = 10.sp, color = AColors.Danger,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* 积分页                                                              */
/* ------------------------------------------------------------------ */

@Composable
private fun RewardsPage(
    state: HubState,
    onCheckin: () -> Unit,
    onCheckinAll: () -> Unit,
    onRefreshBalance: () -> Unit,
    onStreakBonus: () -> Unit,
    onActivityReport: () -> Unit,
    onTravel: () -> Unit,
    onNightOwl: () -> Unit,
) {
    // 这一页里任何区块展开/收起、列表增减，高度都平滑过渡。
    Column(Modifier.fillMaxWidth().animateContentSize(spring(stiffness = 520f, dampingRatio = 0.85f))) {
    SectionLabel("余额", action = {
        Text(
            if (state.loading == Loading.BALANCE) "刷新中…" else "刷新",
            fontSize = 12.sp, color = AColors.Accent,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onRefreshBalance() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    })
    AgentCard {
        val balance = state.balance
        if (balance == null) {
            Text("登录后可查看积分余额", fontSize = 12.sp, color = AColors.Muted)
        } else {
            Text(
                if (balance.unlimited) "不限量" else formatCredits(balance.total),
                fontSize = 26.sp, fontWeight = FontWeight.Bold, color = AColors.Ink,
            )
            Text(
                if (balance.cycleEnd.isBlank()) "剩余积分" else "剩余积分 · 本周期至 ${balance.cycleEnd}",
                fontSize = 11.sp, color = AColors.Muted,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (balance.accounts.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                balance.accounts.forEach { account ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(account.name, fontSize = 12.sp, color = AColors.InkSoft, modifier = Modifier.weight(1f))
                        Text(
                            if (account.unlimited) "不限量"
                            else "${formatCredits(account.remain)} / ${formatCredits(account.size)}",
                            fontSize = 12.sp, color = AColors.Ink,
                        )
                    }
                }
            }
        }
    }

    SectionLabel("签到")
    AgentCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HubActionButton(
                if (state.loading == Loading.CHECKIN) "签到中…" else "签到领积分",
                primary = true,
                modifier = Modifier.weight(1f),
            ) { onCheckin() }
            HubActionButton("全部账号签到", primary = false, modifier = Modifier.weight(1f)) { onCheckinAll() }
        }
AnimatedVisibility(
            visible = state.checkinItems.isNotEmpty(),
            enter = expandVertically(
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 480f),
                expandFrom = Alignment.Top,
            ) + fadeIn(tween(220)),
            exit = shrinkVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(tween(160)),
        ) {
            Spacer(Modifier.height(10.dp))
            state.checkinItems.forEach { item ->
                Text(
                    "· ${item.label}：${if (item.ok) "成功" else item.message}",
                    fontSize = 11.sp, color = if (item.ok) AColors.Success else AColors.Danger,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }

    SectionLabel("自动任务")
    AgentCard {
        Text(
            "这些任务在服务端按周期刷新，点到就是让本机替你跑一遍。",
            fontSize = 11.sp, color = AColors.Muted, lineHeight = 16.sp,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HubActionButton(
                if (state.loading == Loading.STREAK) "执行中…" else "连登管家",
                primary = false, modifier = Modifier.weight(1f),
            ) { onStreakBonus() }
            HubActionButton(
                if (state.loading == Loading.ACTIVITY) "上报中…" else "活跃上报",
                primary = false, modifier = Modifier.weight(1f),
            ) { onActivityReport() }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HubActionButton(
                if (state.loading == Loading.TRAVEL) "执行中…" else "猫猫旅行",
                primary = false, modifier = Modifier.weight(1f),
            ) { onTravel() }
            HubActionButton(
                if (state.loading == Loading.NIGHT) "执行中…" else "夜猫子",
                primary = false, modifier = Modifier.weight(1f),
            ) { onNightOwl() }
        }
    }
    }
}

/* ------------------------------------------------------------------ */
/* 小组件                                                              */
/* ------------------------------------------------------------------ */

@Composable
private fun HubActionButton(
    text: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.5f, stiffness = 850f),
        label = "btn-press",
    )
    val bg by animateColorAsState(
        targetValue = if (primary) AColors.AccentSoft else AColors.SurfaceAlt,
        animationSpec = tween(200),
        label = "btn-bg",
    )
    Box(
        modifier = modifier
            .height(40.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (primary) AColors.Accent else AColors.InkSoft,
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                title, fontSize = 13.sp, color = AColors.Ink, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle, fontSize = 11.sp, color = AColors.Muted, lineHeight = 16.sp,
                    // ⚠ 2026-12-06 修复：副标题是整句话，不限行时会一直涨高，
                    //   把右侧 Switch 挤成「浮在文字上」的错觉。限 2 行 + 省略。
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun KeyValueRow(label: String, value: String) {
    Column {
        Text(label, fontSize = 10.sp, color = AColors.Faint)
        Text(
            value,
            fontSize = 12.sp, color = AColors.Ink,
            fontFamily = FontFamily.Monospace,
            // ⚠ 2026-12-06 修复：随机生成的密钥是长串，原来不限行数，
            //   在「端点地址」卡片里会撑高到和下一行文字挤在一起。限 3 行 + 省略。
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun StatTile(label: String, value: String, tint: Color, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(AColors.SurfaceAlt)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 10.sp, color = AColors.Muted)
        // 数字变化时淡变，避免统计跳数时视觉上"闪一下"。
        androidx.compose.animation.Crossfade(
            targetState = value,
            animationSpec = tween(320, easing = FastOutSlowInEasing),
            label = "stat-value",
        ) { shown ->
            Text(shown, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = tint,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/* ------------------------------------------------------------------ */
/* 弹窗                                                                */
/* ------------------------------------------------------------------ */

@Composable
private fun CredentialDetailDialog(state: HubState, onCopyField: (String, String) -> Unit, onDismiss: () -> Unit) {
    val cred = state.credential ?: return
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text("凭证详情", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                CopyableRow("昵称", cred.nickname.ifBlank { "—" }, onCopyField)
                CopyableRow("UID", cred.uid, onCopyField)
                CopyableRow("区域", if (state.realm == Wire.Region.GLOBAL) "国际版" else "国内版", onCopyField)
                CopyableRow("有效期", state.expiryText.ifBlank { "未知" }, onCopyField)
                CopyableRow("Access Token", cred.accessToken, onCopyField)
                CopyableRow("Refresh Token", cred.refreshToken, onCopyField)
            }
        },
        confirmButton = {
            Text("关闭", fontSize = 14.sp, color = AColors.Accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
    )
}

@Composable
private fun CopyableRow(label: String, value: String, onCopyField: (String, String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Text(label, fontSize = 10.sp, color = AColors.Faint)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                value.ifBlank { "—" },
                fontSize = 11.sp, color = AColors.Ink,
                fontFamily = FontFamily.Monospace,
                maxLines = 3,
                modifier = Modifier.weight(1f).padding(top = 2.dp),
            )
            if (value.isNotBlank()) {
                Text(
                    "复制", fontSize = 11.sp, color = AColors.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onCopyField(label, value) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    message: String,
    confirm: String,
    danger: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = { Text(message, fontSize = 13.sp, color = AColors.InkSoft, lineHeight = 19.sp) },
        confirmButton = {
            Text(confirm, fontSize = 14.sp, color = if (danger) AColors.Danger else AColors.Accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onConfirm)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
        dismissButton = {
            Text("取消", fontSize = 14.sp, color = AColors.Muted,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
    )
}

@Composable
private fun CheckinResultDialog(state: HubState, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text("签到结果", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = {
            Column {
                Text(state.checkinMessage, fontSize = 13.sp, color = AColors.InkSoft, lineHeight = 19.sp)
                if (state.checkinItems.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    state.checkinItems.forEach { item ->
                        Text(
                            "· ${item.label}：${if (item.ok) "成功" else item.message}",
                            fontSize = 11.sp,
                            color = if (item.ok) AColors.Success else AColors.Danger,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Text("好", fontSize = 14.sp, color = AColors.Accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
    )
}

@Composable
private fun ModelStatsDialog(state: HubState, onDismiss: () -> Unit) {
    val byModel = state.calls.groupBy { it.model.ifBlank { "未知模型" } }
        .mapValues { (_, list) -> list.size to list.sumOf { it.totalTokens } }
        .entries.sortedByDescending { it.value.first }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text("模型用量", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (byModel.isEmpty()) {
                    Text("还没有调用记录", fontSize = 12.sp, color = AColors.Muted)
                } else {
                    byModel.forEach { entry ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                            Text(entry.key, fontSize = 12.sp, color = AColors.Ink, modifier = Modifier.weight(1f))
                            Text(
                                "${entry.value.first} 次 · ${formatCount(entry.value.second.toLong())} tok",
                                fontSize = 11.sp, color = AColors.Muted,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Text("关闭", fontSize = 14.sp, color = AColors.Accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
    )
}

@Composable
private fun CallSettingsDialog(
    state: HubState,
    onLimitChange: (Int) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var limitText by remember { mutableStateOf(state.callLogLimit.toString()) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text("调用记录设置", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = {
            Column {
                Text("保留条数", fontSize = 12.sp, color = AColors.InkSoft)
                AgentTextField(
                    value = limitText,
                    onValueChange = { v -> limitText = v.filter { it.isDigit() }.take(6) },
                    placeholder = "500",
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "当前约 ${formatBytes(state.callLogBytes)}，共 ${state.calls.size} 条",
                    fontSize = 11.sp, color = AColors.Muted,
                )
                Spacer(Modifier.height(12.dp))
                HubActionButton("清空全部记录", primary = false, modifier = Modifier.fillMaxWidth()) { onClear() }
            }
        },
        confirmButton = {
            Text("保存", fontSize = 14.sp, color = AColors.Accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                    onLimitChange(limitText.toIntOrNull()?.coerceIn(50, 5000) ?: 500)
                    onDismiss()
                }.padding(horizontal = 12.dp, vertical = 8.dp))
        },
        dismissButton = {
            Text("取消", fontSize = 14.sp, color = AColors.Muted,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        },
    )
}

@Composable
private fun HelpDialog(state: HubState, onCopyEndpoint: () -> Unit, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AColors.Surface,
        title = { Text("怎么接客户端", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text("把下面两项填进任意 OpenAI 兼容客户端：", fontSize = 12.sp, color = AColors.InkSoft)
                Spacer(Modifier.height(8.dp))
                KeyValueRow("baseUrl", "http://127.0.0.1:${state.port}/v1")
                Spacer(Modifier.height(6.dp))
                KeyValueRow("apiKey", state.secret)
                Spacer(Modifier.height(10.dp))
                Text(
                    "· 端点是 OpenAI 兼容的 /v1/models 与 /v1/chat/completions，流式原样透传。\n" +
                        "· 密钥为空表示不校验，任何客户端都能连。\n" +
                        "· 端点停止时客户端连不上，需要先把开关打开。",
                    fontSize = 11.sp, color = AColors.Muted, lineHeight = 17.sp,
                )
            }
        },
        confirmButton = {
            Row {
                Text("复制地址", fontSize = 14.sp, color = AColors.Accent,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onCopyEndpoint)
                        .padding(horizontal = 12.dp, vertical = 8.dp))
                Text("关闭", fontSize = 14.sp, color = AColors.Muted,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss)
                        .padding(horizontal = 12.dp, vertical = 8.dp))
            }
        },
    )
}

/* ------------------------------------------------------------------ */
/* 工具函数                                                            */
/* ------------------------------------------------------------------ */

private val DOT_COLORS = listOf(
    0xFF34C759.toInt(),
    0xFF0A84FF.toInt(),
    0xFFFF9F0A.toInt(),
    0xFFFF3B30.toInt(),
    0xFFAF52DE.toInt(),
    0xFFFFFFFF.toInt(),
)

private fun randomKey(): String {
    val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    return (1..24).map { alphabet.random() }.joinToString("")
}

private fun formatCount(value: Long): String = when {
    value >= 1_000_000 -> String.format("%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format("%.1fK", value / 1_000.0)
    else -> value.toString()
}

private fun formatCredits(value: Double): String = when {
    value == 0.0 -> "0"
    value >= 100 -> String.format("%.0f", value)
    else -> String.format("%.1f", value)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}