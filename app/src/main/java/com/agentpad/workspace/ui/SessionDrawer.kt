package com.agentpad.workspace.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.agentpad.workspace.*
import com.agentpad.workspace.data.ChatFolders
import com.agentpad.workspace.data.ChatStore
import com.agentpad.workspace.data.ChatThreads
import com.agentpad.workspace.data.UserStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/** RikkaHub 3.2.0 ChatDrawer.kt:191–320 / 379–460: profile, weighted list, bottom actions.
 * Adapts the shell to our existing folder/shared-workspace model; no second session store.
 */
@Composable
fun SessionDrawerContent(currentId: String, onOpen: (ChatStore.Session) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }
    var sessions by remember { mutableStateOf(emptyList<ChatStore.Session>()) }
    var target by remember { mutableStateOf<ChatStore.Session?>(null) }
    var rename by remember { mutableStateOf<ChatStore.Session?>(null) }
    var delete by remember { mutableStateOf<ChatStore.Session?>(null) }
    var move by remember { mutableStateOf<ChatStore.Session?>(null) }
    var childOf by remember { mutableStateOf<ChatStore.Session?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var bulkDelete by remember { mutableStateOf<List<ChatStore.Session>?>(null) }
    var bulkDone by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showNewDialog by remember { mutableStateOf(false) }
    var newFolder by remember { mutableStateOf<String?>(null) }
    var showProjectKinds by remember { mutableStateOf(false) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision) {
        sessions = withContext(Dispatchers.IO) { ChatStore.all(context) }
        ready = true
    }
    fun utility(page: String, sessionId: String = currentId, folder: String? = null) {
        onClose()
        context.startActivity(Intent(context, MainActivity::class.java)
            .putExtra("navigation_page", page).putExtra("session_id", sessionId).putExtra("folder_id", folder))
    }
    // 在当前页直接创建会话并打开，不跳 MainActivity 的子页面。
    fun launchNew(mode: String, folder: String?) {
        val s = ChatStore.createSession(context, "新对话", mode, folder)
        when (mode) {
            "web" -> runCatching { com.agentpad.workspace.data.WebProject.ensureTemplate(context, s.id) }
            "video" -> runCatching { com.agentpad.workspace.data.VideoProject.ensureTemplate(context, s.id) }
            "kt" -> runCatching { com.agentpad.workspace.data.KotlinProject.ensureTemplate(context, s.id) }
            "reverse" -> {
                context.startActivity(Intent(context, ReverseImportActivity::class.java).putExtra("session_id", s.id))
                return
            }
        }
        onOpen(s)
    }
    ChatFolderHistory(sessions = sessions, ready = ready, revision = revision,
        onRefresh = { revision++ },
        onNew = { folder -> newFolder = folder; showProjectKinds = false; showNewDialog = true },
        onOpen = onOpen, onMenu = { target = it }, drawerMode = true, currentSessionId = currentId,
        onHistory = { utility("HISTORY") },
        onDeleteSelected = { list, onDone -> bulkDelete = list; bulkDone = onDone },
        header = {
            val loggedIn = UserStore.isLoggedIn(context)
            val name = UserStore.username(context).ifBlank { "Agent Workspace" }
            Row(Modifier.fillMaxWidth().clickable {
                onClose()
                context.startActivity(Intent(context, if (loggedIn) ProfileActivity::class.java else AuthActivity::class.java))
            }.padding(horizontal = 8.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.size(50.dp).clip(CircleShape).background(AColors.AccentSoft), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.PersonOutline, "个人信息", tint = AColors.Accent)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (loggedIn) name else "登录 / 注册", fontWeight = FontWeight.SemiBold,
                        color = AColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (loggedIn) "个人信息与钱包" else "开始你的创作", fontSize = 12.sp, color = AColors.Muted)
                }
                IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, "关闭会话列表", tint = AColors.Muted) }
            }
        }, footer = {
            HorizontalDivider(color = AColors.LineSoft)
            // 底栏：固定高度 + 横向速拨。
            //
            // 两版教训，都记在这儿：
            //  · 第一版把四个入口压成一条横杠 —— 本质仍是「底部工具栏」，和列表抢竖向空间；
            //  · 第二版改成右下角浮球 + 向上展开 —— 展开时 footer 变高，把上面的会话列表
            //    整段挤走；而且 Box 用 CenterEnd 垂直居中，Column 一变长，浮球本身上下跳。
            //
            // 现在：footer 高度**恒定**（46dp + 8dp 内外边距），展开是**横向**的，
            // 永不推动列表；浮球固定右下，四个入口从它左侧流出来。
            var fabOpen by remember { mutableStateOf(false) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .height(46.dp),
            ) {
                Row(
                    Modifier.align(Alignment.CenterEnd),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedVisibility(
                        visible = fabOpen,
                        enter = fadeIn(tween(140)) +
                            expandHorizontally(tween(220), expandFrom = Alignment.End),
                        exit = fadeOut(tween(100)) +
                            shrinkHorizontally(tween(160), shrinkTowards = Alignment.End),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DrawerQuickIcon(Icons.Outlined.FolderOpen, "文件") {
                                fabOpen = false; utility("WORKSPACE")
                            }
                            DrawerQuickIcon(Icons.Outlined.Forum, "论坛") {
                                fabOpen = false; utility("FORUM")
                            }
                            DrawerQuickIcon(Icons.Outlined.GridView, "相册") {
                                fabOpen = false
                                onClose(); context.startActivity(Intent(context, ImageGalleryActivity::class.java))
                            }
                            DrawerQuickIcon(Icons.Outlined.Settings, "设置") {
                                fabOpen = false; utility("SETTINGS")
                            }
                        }
                    }
                    val fabInteraction = remember { MutableInteractionSource() }
                    val fabPressed by fabInteraction.collectIsPressedAsState()
                    val fabScale by animateFloatAsState(
                        targetValue = if (fabPressed) 0.92f else 1f,
                        animationSpec = spring(dampingRatio = 1f, stiffness = 400f),
                        label = "drawerFab",
                    )
                    Box(
                        Modifier
                            .size(46.dp)
                            .scale(fabScale)
                            .clip(CircleShape)
                            .background(AColors.Accent)
                            .clickable(interactionSource = fabInteraction, indication = null) {
                                fabOpen = !fabOpen
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (fabOpen) Icons.Outlined.Close else Icons.Outlined.MoreVert,
                            contentDescription = if (fabOpen) "收起快捷入口" else "更多入口",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        })
    target?.let { item ->
        val childCount = ChatThreads.count(context, item.id, sessions)
        AlertDialog(onDismissRequest = { target = null }, title = { Text(item.title, maxLines = 1) },
            text = { Column {
                TextButton(onClick = { target = null; childOf = item }) { Text("新建子对话") }
                TextButton(onClick = { target = null; rename = item }) { Text("修改标题") }
                TextButton(onClick = { target = null; move = item }) { Text("移动到文件夹") }
                TextButton(onClick = { target = null; utility("WORKSPACE", item.id) }) { Text("打开工作区") }
                TextButton(onClick = { target = null; delete = item; error = null }) {
                    Text(if (childCount > 0) "删除会话（$childCount 条子对话提升到顶层）" else "删除会话", color = AColors.Danger)
                }
            } }, confirmButton = {}, dismissButton = { TextButton(onClick = { target = null }) { Text("关闭") } })
    }
    rename?.let { item ->
        var name by remember(item.id) { mutableStateOf(item.title) }
        AlertDialog(onDismissRequest = { rename = null }, title = { Text("修改标题") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = {
                ChatStore.renameSession(context, item.id, name.trim()); rename = null; revision++
            }, enabled = name.isNotBlank()) { Text("保存") } },
            dismissButton = { TextButton(onClick = { rename = null }) { Text("取消") } })
    }
    move?.let { item -> ChatFolderMoveDialog(item, { move = null }, { move = null; revision++ }) }
    childOf?.let { parent ->
        var title by remember(parent.id) { mutableStateOf("") }
        var mode by remember(parent.id) { mutableStateOf(parent.mode) }
        var interop by remember(parent.id) { mutableStateOf(true) }
        var error by remember(parent.id) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { childOf = null },
            title = { Text("在「${parent.title}」下新建子对话", maxLines = 2) },
            text = { Column {
                OutlinedTextField(title, { title = it; error = null }, singleLine = true,
                    label = { Text("标题（留空自动命名）") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().clickable { interop = !interop }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(interop, { interop = it })
                    Column(Modifier.weight(1f)) {
                        Text("与母对话共用工作区", fontSize = 14.sp, color = AColors.Ink)
                        Text(if (interop) "子对话直接读写母对话的文件，改动互相可见"
                            else "子对话使用独立工作区，文件互不影响", fontSize = 11.sp, color = AColors.Muted)
                    }
                }
                Text(error ?: "子对话是独立会话，聊天记录单独保存，外观与操作和普通对话一致。",
                    fontSize = 11.sp, color = if (error == null) AColors.Muted else AColors.Danger,
                    modifier = Modifier.padding(top = 4.dp))
            } },
            confirmButton = { TextButton(onClick = {
                runCatching { ChatThreads.createChild(context, parent, title, mode, interop) }
                    .onSuccess { child ->
                        childOf = null
                        revision++
                        onClose()
                        onOpen(child)
                    }.onFailure { error = it.message }
            }) { Text("创建") } },
            dismissButton = { TextButton(onClick = { childOf = null }) { Text("取消") } })
    }
    delete?.let { item ->
        var alsoWorkspace by remember(item.id) { mutableStateOf(false) }
        val shared = ChatFolders.isShared(context, item.id)
        AlertDialog(onDismissRequest = { delete = null }, title = { Text("删除会话") },
            text = { Column {
                Text(error ?: "删除「${item.title}」的聊天记录？${if (shared) "共享工作区与其他会话保留。" else "工作区默认保留。"}")
                if (!shared) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(alsoWorkspace, { alsoWorkspace = it }); Text("同时删除独立工作区")
                }
            } }, confirmButton = { TextButton(onClick = {
                if (WorkingBubble.isShowing(item.id) || com.agentpad.workspace.floating.FloatingSessionHub.isBusy(item.id)) {
                    error = "请等当前任务结束后再删除"
                } else {
                    val workspace = ChatStore.workspaceDir(context, item.id)
                    val removeFiles = alsoWorkspace && !ChatFolders.isShared(context, item.id)
                    ChatStore.deleteSession(context, item.id)
                    if (removeFiles) workspace.deleteRecursively()
                    delete = null; revision++
                    if (item.id == currentId) {
                        onClose()
                        utility("CHAT_HOME")
                    }
                }
            }) { Text("删除", color = AColors.Danger) } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("取消") } })
    }
    if (showNewDialog) {
        AlertDialog(
            onDismissRequest = { showNewDialog = false; showProjectKinds = false; newFolder = null },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showProjectKinds) {
                        Box(Modifier.size(32.dp).clip(CircleShape).clickable { showProjectKinds = false },
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.ArrowBack, "返回", tint = AColors.Accent, modifier = Modifier.size(20.dp))
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(if (showProjectKinds) "项目开发" else "新建会话", fontWeight = FontWeight.Bold)
                }
            },
            text = {
                Column {
                    val folderName = newFolder?.let { id ->
                        ChatFolders.list(context).find { it.id == id }?.name
                    }
                    if (folderName != null) {
                        Text("文件夹：$folderName · 共享工作区", fontSize = 12.sp, color = AColors.Accent,
                            modifier = Modifier.padding(bottom = 12.dp))
                    }
                    if (showProjectKinds) {
                        DrawerOption("APK 项目", "在沙箱内用 Gradle 编译打包 APK，需要编译工具链") {
                            showNewDialog = false; showProjectKinds = false; onClose(); launchNew("apk", newFolder)
                        }
                        Spacer(Modifier.height(8.dp))
                        DrawerOption("Kotlin 项目", "生成标准 Gradle 工程，用 Kotlin + Compose 编写，可编真机 APK") {
                            showNewDialog = false; showProjectKinds = false; onClose(); launchNew("kt", newFolder)
                        }
                        Spacer(Modifier.height(8.dp))
                        DrawerOption("网页项目", "自动生成 index.html，AI 帮你改页面，侧边栏可预览 / 导出") {
                            showNewDialog = false; showProjectKinds = false; onClose(); launchNew("web", newFolder)
                        }
                        Spacer(Modifier.height(8.dp))
                        DrawerOption("视频项目", "从零生成视频：AI 改 project.json 场景，侧边栏可预览 / 导出 out.mp4") {
                            showNewDialog = false; showProjectKinds = false; onClose(); launchNew("video", newFolder)
                        }
                    } else {
                        DrawerOption("普通对话", "日常问答与协作，不依赖编译工具链") {
                            showNewDialog = false; onClose(); launchNew("chat", newFolder)
                        }
                        Spacer(Modifier.height(8.dp))
                        DrawerOption("项目开发  ›", "APK / Kotlin / 网页 / 视频，四类可编译项目") {
                            showProjectKinds = true
                        }
                        Spacer(Modifier.height(8.dp))
                        DrawerOption("逆向模式（APK 逆向）", "选一个已安装的 APK 解压到工作区，用逆向工具链分析") {
                            showNewDialog = false; onClose(); launchNew("reverse", newFolder)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = {
                    if (showProjectKinds) showProjectKinds = false
                    else { showNewDialog = false; newFolder = null }
                }) { Text(if (showProjectKinds) "返回" else "取消") }
            },
        )
    }
    bulkDelete?.let { list ->
        var bulkError by remember(list) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { bulkDelete = null; bulkDone = null }, title = { Text("删除会话") },
            text = { Text(bulkError ?: "删除选中的 ${list.size} 条对话？聊天记录会清除，工作区文件默认保留。") },
            confirmButton = { TextButton(onClick = {
                val busy = list.any { WorkingBubble.isShowing(it.id) || com.agentpad.workspace.floating.FloatingSessionHub.isBusy(it.id) }
                if (busy) {
                    bulkError = "请等当前任务结束后再删除"
                } else {
                    list.forEach { ChatStore.deleteSession(context, it.id) }
                    bulkDelete = null; bulkDone?.invoke(); bulkDone = null; revision++
                    if (list.any { it.id == currentId }) { onClose(); utility("CHAT_HOME") }
                }
            }) { Text("删除", color = AColors.Danger) } },
            dismissButton = { TextButton(onClick = { bulkDelete = null; bulkDone = null }) { Text("取消") } })
    }
}

@Composable
private fun DrawerOption(title: String, subtitle: String, onClick: () -> Unit) {
    AgentCard(border = AColors.Line, padding = 14.dp, onClick = onClick) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AColors.Ink)
        Text(subtitle, fontSize = 12.sp, color = AColors.Muted, modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * 可复用的「新建会话」对话框：点右上角新建按钮直接弹出，不跳任何子页面。
 * 与 MainActivity 侧边栏、会话抽屉里的新建弹窗是同一套选项。
 */
@Composable
fun SessionNewDialog(visible: Boolean, onDismiss: () -> Unit, onLaunch: (mode: String) -> Unit) {
    if (!visible) return
    var showProjectKinds by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { showProjectKinds = false; onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showProjectKinds) {
                    Box(Modifier.size(32.dp).clip(CircleShape).clickable { showProjectKinds = false },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.ArrowBack, "返回", tint = AColors.Accent, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(4.dp))
                }
                Text(if (showProjectKinds) "项目开发" else "新建会话", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column {
                if (showProjectKinds) {
                    DrawerOption("APK 项目", "在沙箱内用 Gradle 编译打包 APK，需要编译工具链") {
                        showProjectKinds = false; onDismiss(); onLaunch("apk")
                    }
                    Spacer(Modifier.height(8.dp))
                    DrawerOption("Kotlin 项目", "生成标准 Gradle 工程，用 Kotlin + Compose 编写，可编真机 APK") {
                        showProjectKinds = false; onDismiss(); onLaunch("kt")
                    }
                    Spacer(Modifier.height(8.dp))
                    DrawerOption("网页项目", "自动生成 index.html，AI 帮你改页面，侧边栏可预览 / 导出") {
                        showProjectKinds = false; onDismiss(); onLaunch("web")
                    }
                    Spacer(Modifier.height(8.dp))
                    DrawerOption("视频项目", "从零生成视频：AI 改 project.json 场景，侧边栏可预览 / 导出 out.mp4") {
                        showProjectKinds = false; onDismiss(); onLaunch("video")
                    }
                } else {
                    DrawerOption("普通对话", "日常问答与协作，不依赖编译工具链") {
                        onDismiss(); onLaunch("chat")
                    }
                    Spacer(Modifier.height(8.dp))
                    DrawerOption("项目开发  ›", "APK / Kotlin / 网页 / 视频，四类可编译项目") {
                        showProjectKinds = true
                    }
                    Spacer(Modifier.height(8.dp))
                    DrawerOption("逆向模式（APK 逆向）", "选一个已安装的 APK 解压到工作区，用逆向工具链分析") {
                        onDismiss(); onLaunch("reverse")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = {
                if (showProjectKinds) showProjectKinds = false else onDismiss()
            }) { Text(if (showProjectKinds) "返回" else "取消") }
        },
    )
}

@Composable
private fun RowScope.DrawerFooterAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 1f, stiffness = 500f),
        label = "footerScale",
    )
    Column(
        Modifier
            .weight(1f)
            // 2dp 外边距：按下高亮块与容器边缘留一点呼吸，不会贴死
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(9.dp))
            // 容器已经是 SurfaceAlt，按下用 Surface 反相「内嵌」出来，比再叠一层色更干净
            .background(if (pressed) AColors.Surface else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 4.dp)
            .scale(scale),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            icon,
            contentDescription = title,
            tint = if (pressed) AColors.Accent else AColors.InkSoft,
            modifier = Modifier.size(15.dp),
        )
        Text(
            title,
            color = if (pressed) AColors.Accent else AColors.Muted,
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 10.sp,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

/**
 * 速拨菜单的单个入口：38dp 圆形图标，**不带文字**。
 *
 * 横向排布时文字会挤成一团，而且四个中文标签加图标在 300dp 宽的抽屉里放不下。
 * 语义交给 contentDescription（无障碍仍可读）；视觉上四个浅色圆点 + 右边一个实心主球，
 * 主次关系比"四个带字的等宽按钮"清楚得多。
 */
@Composable
private fun DrawerQuickIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 1f, stiffness = 450f),
        label = "quickIconScale",
    )
    Box(
        Modifier
            .size(38.dp)
            .scale(scale)
            .clip(CircleShape)
            .background(if (pressed) AColors.AccentSoft else AColors.SurfaceAlt)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = title,
            tint = AColors.Accent,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** 已废弃：纵向带文字的速拨项（会撑高 footer 并把列表挤走），保留以对比历史。 */
@Composable
private fun DrawerQuickAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    onClick: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            fontSize = 11.sp,
            color = AColors.InkSoft,
            modifier = Modifier.padding(end = 8.dp),
        )
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val scale by animateFloatAsState(
            targetValue = if (pressed) 0.92f else 1f,
            animationSpec = spring(dampingRatio = 1f, stiffness = 450f),
            label = "quickActionScale",
        )
        Box(
            Modifier
                .size(38.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(if (pressed) AColors.AccentSoft else AColors.SurfaceAlt)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = title,
                tint = AColors.Accent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Overlay stays dormant when closed, so the XML message/browser layers keep their ownership. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionDrawerHost(visible: Boolean, currentId: String, onClose: () -> Unit, onOpen: (ChatStore.Session) -> Unit) {
    val state = rememberDrawerState(DrawerValue.Closed)
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(visible) {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(visible) {
        if (visible) {
            state.open()
            snapshotFlow { state.currentValue }.first { it == DrawerValue.Closed }
            onClose()
        } else state.close()
    }
    BackHandler(visible) { onClose() }
    if (visible || state.currentValue == DrawerValue.Open || state.isAnimationRunning) {
        ModalNavigationDrawer(drawerState = state, gesturesEnabled = true, drawerContent = {
            ModalDrawerSheet(modifier = Modifier.widthIn(max = 300.dp).fillMaxHeight(),
                drawerContainerColor = AColors.Surface, windowInsets = WindowInsets(0, 0, 0, 0)) {
                SessionDrawerContent(currentId, onOpen, onClose)
            }
        }) { Box(Modifier.fillMaxSize()) }
    }
}
