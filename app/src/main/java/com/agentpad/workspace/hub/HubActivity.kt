package com.agentpad.workspace.hub

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.agentpad.workspace.hub.bridge.BridgeService
import com.agentpad.workspace.hub.bridge.BridgeSettings
import com.agentpad.workspace.hub.bridge.LanAddresses
import com.agentpad.workspace.hub.bridge.CallLogStore
import com.agentpad.workspace.hub.bridge.CallRecord
import com.agentpad.workspace.hub.bridge.Notifications
import com.agentpad.workspace.hub.data.CheckinItem
import com.agentpad.workspace.hub.data.Login
import com.agentpad.workspace.hub.proto.AutoTaskRunner
import com.agentpad.workspace.hub.proto.CheckinOutcome
import com.agentpad.workspace.hub.proto.Credential
import com.agentpad.workspace.hub.proto.CredentialStore
import com.agentpad.workspace.hub.proto.UpstreamClient
import com.agentpad.workspace.hub.proto.Wire
import com.agentpad.workspace.hub.proto.toHubModel
import com.agentpad.workspace.hub.ui.Loading
import com.agentpad.workspace.hub.ui.HubUi
import com.agentpad.workspace.hub.ui.HubState
import com.agentpad.workspace.hub.ui.HubTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class HubActivity : ComponentActivity() {

    private lateinit var store: CredentialStore
    private lateinit var callLog: CallLogStore
    private var service: BridgeService? = null
    private var bound by mutableStateOf(false)
    private var pollJob: Job? = null

    private var state by mutableStateOf(HubState())
    private var showHelp by mutableStateOf(false)
    /** POST_NOTIFICATIONS is asked once per process; a denial is recorded, not retried. */
    private var askedForNotifications = false
    private val upstream = UpstreamClient()

    /**
     * Daily bonus routine run after each check-in. It is idempotent upstream,
     * so re-running it on every check-in cannot duplicate rewards.
     */
    private val autoTask = AutoTaskRunner()


    /** Delivers streamed agent events to the main thread. */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Sign-in polling must survive the app leaving the foreground, because the
     * user completes it in the browser; a lifecycle-bound scope would be
     * suspended exactly when the poll needs to run.
     */
    private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? BridgeService.LocalBinder)?.service()
            bound = service != null
            state = state.copy(bridgeRunning = bound, port = service?.port ?: state.port)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            state = state.copy(bridgeRunning = false)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        state = state.copy(
            notificationsAllowed = granted,
            status = if (granted) "" else "未授予通知权限，转发服务可能被系统回收",
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CredentialStore(this)
        callLog = CallLogStore(this)
        Notifications.ensureChannel(this)
        refreshCredential()
        // Keep the daemon's credential copy current, including the first run
        // after an account switch happened while it was not running.
        store.mirrorActiveForDaemon()
        loadBalance()
        loadModels()
        loadCalls()
        state = state.copy(
            notificationsAllowed = Notifications.hasPermission(this),
            overlayOpacity = BridgeSettings.opacity(this),
            overlayLocked = BridgeSettings.locked(this),
        )
        val lanOn = BridgeSettings.lanEnabled(this)
        state = state.copy(
            port = BridgeSettings.port(this),
            secret = BridgeSettings.apiKey(this),
            lanKey = BridgeSettings.lanKey(this),
            lanEnabled = lanOn,
            lanAddresses = if (lanOn) LanAddresses.current() else emptyList(),
            stealthEnabled = BridgeSettings.stealthEnabled(this),
            dotColor = BridgeSettings.dotColor(this),
            dotSize = BridgeSettings.dotSize(this),
            dotShape = BridgeSettings.dotShape(this),
            dotAlpha = BridgeSettings.dotAlpha(this),
            burnInEnabled = BridgeSettings.burnInEnabled(this),
            burnInIntervalMs = BridgeSettings.burnInIntervalMs(this),
        )
        // Starting the bridge from the foreground is what makes the foreground
        // promotion legal; a later start from a background caller is refused.
        startBridge(state.port, silent = true)

        setContent {
            // R8 主题接管：AgentTheme 提供动态 colorScheme（跟随 ThemeStore 调色板），
            // Hub 界面全部走 MaterialTheme.colorScheme，因此换主题/深色即时生效。
            com.agentpad.workspace.ui.AgentTheme {

            HubUi(
                state = state,
                onBack = { finish() },
                onStartBridge = { port ->
                    // Persisted before starting, so a restart lands on the same
                    // port the client was configured against.
                    BridgeSettings.setPort(this, port)
                    state = state.copy(port = BridgeSettings.port(this))
                    startBridge(state.port)
                },
                onStopBridge = { stopBridge() },
                onLogin = { region -> startLogin(region) },
                // 多账户：同一个版本可以继续加账号（save() 是 add-or-replace，不会重复）
                onAddAccount = { region -> startLogin(region) },
                onLogout = { state = state.copy(showLogoutConfirm = true) },
                onClearCalls = { clearCalls() },
                onOpenCallSettings = { state = state.copy(showCallSettings = true) },
                onOpenModelStats = { state = state.copy(showModelStats = true) },
                onDismissModelStats = { state = state.copy(showModelStats = false) },
                onDismissCallSettings = { state = state.copy(showCallSettings = false) },
                onCallLimitChange = { limit ->
                    BridgeSettings.setCallLogLimit(this, limit)
                    // Trimming now rather than at the next call, so the size
                    // shown reflects the limit that was just chosen.
                    callLog.trimToLimit()
                    state = state.copy(
                        callLogLimit = BridgeSettings.callLogLimit(this),
                        calls = callLog.load(),
                        callLogBytes = callLog.estimatedBytes(BridgeSettings.callLogLimit(this)),
                    )
                },
                onRefreshCalls = { loadCalls() },
                onOverlayOpacity = { value ->
                    BridgeSettings.setOpacity(this, value)
                    // Applied to the live panel, so the slider is visible as it moves.
                    BridgeService.overlayRef?.panelOpacity = value
                    state = state.copy(overlayOpacity = value)
                },
                onOverlayLocked = { locked ->
                    BridgeSettings.setLocked(this, locked)
                    BridgeService.overlayRef?.locked = locked
                    state = state.copy(overlayLocked = locked)
                },
                onSwitchRealm = { region -> switchRealm(region) },
                onSwitchAccount = { id -> switchAccount(id) },
                onDeleteAccount = { id -> deleteAccount(id) },
                onRequestOverlay = { requestOverlayPermission() },
                onOpenCredentialDetails = { state = state.copy(showCredentialDrawer = true) },
                onDismissCredentialDetails = { state = state.copy(showCredentialDrawer = false) },
                onCopyField = { label, value -> copyToClipboard(value, "已复制 $label") },
                onCheckin = { doCheckin() },
                onCheckinAll = { checkinAllAccounts() },
                onRefreshBalance = { loadBalance() },
                onSaveKey = { key ->
                    BridgeSettings.setApiKey(this, key)
                    state = state.copy(secret = BridgeSettings.apiKey(this))
                    // The listener holds the key it started with, so it has to
                    // be rebuilt for the change to apply.
                    service?.restartBridge()
                    toast("已更新密钥")
                },
                onToggleLan = { enabled ->
                    BridgeSettings.setLanEnabled(this, enabled)
                    state = state.copy(
                        lanEnabled = enabled,
                        lanAddresses = if (enabled) LanAddresses.current() else emptyList(),
                    )
                    service?.restartBridge()
                },
                onSaveLanKey = { key ->
                    BridgeSettings.setLanKey(this, key)
                    state = state.copy(lanKey = BridgeSettings.lanKey(this))
                    service?.restartBridge()
                    toast("已更新局域网密钥")
                },
                onToggleStealth = { enabled ->
                    BridgeSettings.setStealthEnabled(this, enabled)
                    state = state.copy(stealthEnabled = enabled)
                    // The window's touchability is fixed at add time, so the
                    // overlay rebuilds itself.
                    BridgeService.overlayRef?.stealthMode = enabled
                },
                onDotColor = { color ->
                    BridgeSettings.setDotColor(this, color)
                    state = state.copy(dotColor = color)
                    applyDotAppearance()
                },
                onDotSize = { size ->
                    BridgeSettings.setDotSize(this, size)
                    state = state.copy(dotSize = BridgeSettings.dotSize(this))
                    applyDotAppearance()
                },
                onDotShape = { shape ->
                    BridgeSettings.setDotShape(this, shape)
                    state = state.copy(dotShape = shape)
                    applyDotAppearance()
                },
                onDotAlpha = { alpha ->
                    BridgeSettings.setDotAlpha(this, alpha)
                    state = state.copy(dotAlpha = alpha)
                    applyDotAppearance()
                },
                onBurnIn = { enabled ->
                    BridgeSettings.setBurnInEnabled(this, enabled)
                    state = state.copy(burnInEnabled = enabled)
                    applyBurnIn()
                },
                onBurnInInterval = { interval ->
                    BridgeSettings.setBurnInIntervalMs(this, interval)
                    state = state.copy(burnInIntervalMs = BridgeSettings.burnInIntervalMs(this))
                    applyBurnIn()
                },
                onAdjustDot = { adjusting ->
                    state = state.copy(adjustingDot = adjusting)
                    // The dot's touchability is a window flag, so it has to be
                    // re-added for the change to apply.
                    BridgeService.overlayRef?.adjusting = adjusting
                },
                onStreakBonus = { runStreakBonus() },
                onActivityReport = { runActivityReport() },
                onTravel = { runTravel() },
                onNightOwl = { runNightOwl() },
                onCopyEndpoint = { copyEndpoint() },
                onCopyModel = { id -> copyToClipboard(id, "已复制模型名") },
                onRequestNotifications = { requestNotificationPermissionIfNeeded() },
                onRefreshModels = { loadModels() },
                onRequestBatteryExemption = { requestBatteryExemption() },
                onDismissCheckin = { state = state.copy(checkinMessage = "") },
                showHelp = showHelp,
                onShowHelp = { showHelp = true },
                onDismissHelp = { showHelp = false },
                onTabShown = { tab ->
                    // Reload on entry: the service writes records without the
                    // UI knowing, so a snapshot taken at startup goes stale.
                    when (tab) {
                        HubTab.Calls -> loadCalls()
                        HubTab.Rewards -> loadBalance()
                        else -> Unit
                    }
                },
            )
                    }
        }

        requestNotificationPermissionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Tapping the login notification returns here; make sure the app shows
        // the credential it just acquired.
        if (intent.getBooleanExtra(Notifications.EXTRA_OPEN_AFTER_LOGIN, false)) {
            refreshCredential()
            showHelp = false
        }
    }

    override fun onResume() {
        super.onResume()
        // Sign-in finishes in the browser, so the credential on disk is newer
        // than whatever this instance loaded; re-read it on every return.
        refreshCredential()
        state = state.copy(
            batteryExempt = isIgnoringBatteryOptimizations(),
            overlayAllowed = canDrawOverlay(),
        )
    }

    /**
     * Asks for POST_NOTIFICATIONS once per process. Launching from onCreate would
     * race the first composition, and re-asking on every launch is pointless
     * once the user has answered, so a denial is recorded instead of retried.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (Notifications.hasPermission(this)) return
        if (askedForNotifications) {
            state = state.copy(status = "如需后台保活，请在系统设置中允许通知")
            return
        }
        askedForNotifications = true
        permissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onDestroy() {
        if (bound) runCatching { unbindService(connection) }
        pollJob?.cancel()
        super.onDestroy()
    }

    /** Re-reads the account in use and every build's saved accounts. */
    private fun refreshCredential() {
        val region = store.activeRegion()
        val account = store.activeAccount()
        state = state.copy(
            realm = region,
            credential = account?.toCredential(),
            expiryText = account?.let { formatExpiry(it.toCredential()) } ?: "",
            accounts = Wire.Region.entries.associateWith { store.accounts(it) },
            activeAccountId = account?.id,
        )
    }

    /** Switches to another saved account inside the current build. */
    private fun switchAccount(accountId: String) {
        val region = state.realm
        if (store.accounts(region).none { it.id == accountId }) return
        store.selectAccount(region, accountId)
        refreshCredential()
        loadModels()
        loadBalance()
        state = state.copy(status = "已切换账号")
    }

    /** Removes one saved account. */
    private fun deleteAccount(accountId: String) {
        val region = state.realm
        store.delete(region, accountId)
        refreshCredential()
        loadModels()
        loadBalance()
        state = state.copy(status = "已删除账号")
    }

    /**
     * Switches which build's credential the bridge serves. Each build keeps its
     * own stored credential, so the switch is instant and needs no re-login;
     * models and balance are reloaded because they belong to the account.
     */
    private fun switchRealm(region: Wire.Region) {
        store.setActiveRegion(region)
        refreshCredential()
        loadModels()
        loadBalance()
        state = state.copy(status = "已切换到${regionLabel(region)}账号")
    }

    private fun startBridge(port: Int, silent: Boolean = false) {
        requestNotificationPermissionIfNeeded()
        val intent = Intent(this, BridgeService::class.java).apply {
            putExtra(BridgeService.EXTRA_PORT, port)
            putExtra(BridgeService.EXTRA_SECRET, state.secret)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }.onFailure {
            state = state.copy(status = "服务启动失败：${it.message?.take(60)}")
            if (!silent) toast("服务启动失败")
            return
        }
        runCatching { bindService(intent, connection, Context.BIND_AUTO_CREATE) }
        state = state.copy(bridgeRunning = true, port = port, status = "")
        loadModels()
    }

    private fun stopBridge() {
        runCatching { unbindService(connection) }
        stopService(Intent(this, BridgeService::class.java))
        state = state.copy(bridgeRunning = false, status = "服务已停止")
    }

    /**
     * Runs [block] with [Loading] shown, keeping the indicator on screen for at
     * least [MIN_LOADING_MS]. Upstream answers in well under a second, and a
     * flash that short reads as "nothing happened".
     */
    private suspend fun <T> withLoading(kind: Loading, block: suspend () -> T): T {
        state = state.copy(loading = kind)
        val started = System.currentTimeMillis()
        return try {
            block()
        } finally {
            val elapsed = System.currentTimeMillis() - started
            if (elapsed < MIN_LOADING_MS) delay(MIN_LOADING_MS - elapsed)
            state = state.copy(loading = null)
        }
    }

    private fun loadModels() {
        val cred = state.credential ?: return
        lifecycleScope.launch {
            val models = withContext(Dispatchers.IO) {
                withLoading(Loading.MODELS) {
                    runCatching { upstream.fetchModels(cred).map { it.toHubModel() } }.getOrDefault(emptyList())
                }
            }
            state = state.copy(models = models)
        }
    }

    private fun startLogin(region: Wire.Region) {
        lifecycleScope.launch {
            val session = withContext(Dispatchers.IO) {
                runCatching { Login.start(region.toLoginRealm()) }.getOrNull()
            }
            if (session == null) {
                toast("获取登录链接失败")
                return@launch
            }
            state = state.copy(status = "请在浏览器完成登录：${session.authUrl}")
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(session.authUrl)))
            pollForToken(session.state, region.toLoginRealm())
        }
    }

    private fun pollForToken(stateId: String, realm: Login.Realm) {
        pollJob?.cancel()
        pollJob = loginScope.launch {
            val deadline = System.currentTimeMillis() + LOGIN_TIMEOUT_MS
            while (isActive && System.currentTimeMillis() < deadline) {
                val result = withContext(Dispatchers.IO) { runCatching { Login.poll(stateId, realm) }.getOrNull() }
                when (result) {
                    is Login.Poll.Done -> {
                        // The slot is the version the user signed in to: it is
                        // the only reliable statement of which account system
                        // this credential belongs to, and it is what the
                        // switcher displays.
                        val target = realm.toRegion()
                        store.save(target, result.credential)
                        store.setActiveRegion(target)
                        // Re-read from disk so the expiry goes through the same
                        // normalisation as a cold start: the login response can
                        // omit expiresAt, leaving the JWT claim as the only source.
                        refreshCredential()
                        loadModels()
                        loadBalance()
                        Notifications.showLoginSuccess(this@HubActivity, result.credential.nickname)
                        toast("凭证已保存")
                        return@launch
                    }
                    is Login.Poll.Failed -> {
                        state = state.copy(status = "登录失败：${result.message}")
                        return@launch
                    }
                    else -> delay(POLL_INTERVAL_MS)
                }
            }
            state = state.copy(status = "登录超时，请重试")
        }
    }

    /**
     * Checks in every account of the current build, one after another, and
     * reports each outcome separately.
     *
     * Accounts run sequentially on purpose: the upstream is rate-limited, and a
     * burst of concurrent check-ins would make some of them fail for reasons
     * that have nothing to do with the account itself.
     */
    private fun checkinAllAccounts() {
        val region = state.realm
        val targets = state.accounts[region].orEmpty()
        if (targets.isEmpty()) {
            state = state.copy(checkinMessage = "${regionLabel(region)}还没有账号")
            return
        }
        // With a single account the long press would do exactly what a tap does,
        // so say so rather than repeating the same work behind a dialog.
        if (targets.size == 1) {
            doCheckin()
            return
        }
        lifecycleScope.launch {
            val results: List<CheckinItem> = withContext(Dispatchers.IO) {
                withLoading(Loading.CHECKIN) {
                    targets.map { account ->
                        val outcome = runCatching { upstream.checkin(account.toCredential()) }
                            .getOrElse { CheckinOutcome(false, it.message ?: "签到失败") }
                        CheckinItem(label = account.label, ok = outcome.ok, message = outcome.message)
                    }
                }
            }
            state = state.copy(
                checkinItems = results,
                checkinMessage = "已为 ${results.size} 个账号完成签到",
            )
            loadBalance()
        }
    }

    private fun doCheckin() {
        val cred = state.credential
        if (cred == null) {
            state = state.copy(checkinMessage = "请先登录获取凭证")
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                withLoading(Loading.CHECKIN) {
                    runCatching { upstream.checkin(cred) }
                        .getOrElse { CheckinOutcome(false, it.message ?: "签到失败") }
                }
            }
            state = state.copy(checkinMessage = result.message)
            loadBalance()
        }
    }

    // ------------------------------------------------------------------ //
    // Bonus routines
    //
    // Each runs on its own button rather than riding along with the check-in:
    // they hit different endpoints, some only work inside a time window, and a
    // failure in one should not make a check-in look unsuccessful.
    // ------------------------------------------------------------------ //

    /** Runs one named routine against every account of the active build. */
    private fun runBonus(label: String, kind: Loading, routine: (Credential) -> AutoTaskRunner.Result) {
        val region = state.realm
        val targets = state.accounts[region].orEmpty()
        if (targets.isEmpty()) {
            state = state.copy(checkinMessage = "${regionLabel(region)}还没有账号", checkinItems = emptyList())
            return
        }
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                withLoading(kind) {
                    targets.map { account ->
                        val result = runCatching { routine(account.toCredential()) }
                            .getOrElse { AutoTaskRunner.Result(listOf(AutoTaskRunner.Step(label, false, it.message ?: "失败"))) }
                        CheckinItem(label = account.label, ok = result.steps.all { it.ok }, message = result.summary)
                    }
                }
            }
            state = state.copy(checkinItems = items, checkinMessage = "$label 已完成（${items.size} 个账号）")
            loadBalance()
        }
    }

    private fun runStreakBonus() = runBonus("连登管家", Loading.STREAK) { autoTask.runStreakBonus(it) }

    private fun runActivityReport() = runBonus("活跃上报", Loading.ACTIVITY) { credential ->
        AutoTaskRunner.Result(listOf(autoTask.reportActivity(credential)))
    }

    private fun runTravel() = runBonus("猫猫旅行", Loading.TRAVEL) { autoTask.runTravel(it) }

    private fun runNightOwl() = runBonus("夜猫子", Loading.NIGHT) { autoTask.runNightOwl(it) }

    private fun loadBalance() {
        val cred = state.credential
        if (cred == null) {
            state = state.copy(status = "余额：未登录")
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                withLoading(Loading.BALANCE) { runCatching { upstream.fetchCredits(cred) } }
            }
            val balance = result.getOrNull()
            state = state.copy(
                balance = balance,
                status = if (balance == null) {
                    "余额查询失败：${result.exceptionOrNull()?.message?.take(80)}"
                } else {
                    ""
                },
            )
        }
    }

    /** Whether this package is exempt from battery optimisation. */
    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Opens the system dialog that exempts the app from battery optimisation.
     * Without it aggressive OEM policies freeze the foreground service anyway.
     */
    private fun requestBatteryExemption() {
        val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = android.net.Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            // Some builds disable the direct request; the settings list always works.
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun copyEndpoint() {
        copyToClipboard("http://127.0.0.1:${state.port}/v1", "已复制接入地址")
    }

    private fun copyToClipboard(text: String, message: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("wb", text))
        toast(message)
    }

    /** Whether the status panel may be drawn over other apps. */
    private fun canDrawOverlay(): Boolean = android.provider.Settings.canDrawOverlays(this)

    /** Opens the system screen where the user grants overlay permission. */
    /**
     * Opens the all-files access page.
     *
     * Android 11 replaced the storage permissions with a per-app switch, so the
     * legacy runtime request no longer covers the agent's need to reach shared
     * storage; the user has to flip this one by hand.
     */
    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName"),
                    ),
                )
            }.onFailure {
                // The per-app page is not on every build; the global list is.
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }.onFailure { toast("请在系统设置中授予文件访问权限") }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            permissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    /** Whether broad storage access is currently granted. */
    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun requestOverlayPermission() {
        runCatching {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName"),
                ),
            )
        }.onFailure { toast("请在系统设置中允许悬浮窗") }
    }

    /** Pushes the burn-in settings to the live overlay. */
    private fun applyBurnIn() {
        BridgeService.overlayRef?.refreshBurnIn(
            enabled = BridgeSettings.burnInEnabled(this),
            intervalMs = BridgeSettings.burnInIntervalMs(this),
        )
    }

    /** Pushes the dot's appearance to the live overlay. */
    private fun applyDotAppearance() {
        val overlay = BridgeService.overlayRef ?: return
        overlay.refreshAppearance(
            color = BridgeSettings.dotColor(this),
            size = BridgeSettings.dotSize(this),
            shape = BridgeSettings.dotShape(this),
            alpha = BridgeSettings.dotAlpha(this),
        )
    }

    /** Reloads the recorded calls, newest last. */
    private fun loadCalls() {
        val limit = BridgeSettings.callLogLimit(this)
        state = state.copy(
            calls = callLog.load(),
            accountTotals = callLog.totals(),
            callLogLimit = limit,
            callLogBytes = callLog.estimatedBytes(limit),
        )
    }

    /**
     * Discards the visible history.
     *
     * The running totals survive: this empties a list, not the record of what
     * the endpoint has served.
     */
    private fun clearCalls() {
        callLog.clear()
        loadCalls()
        toast("调用记录已清空（累计统计保留）")
    }

    /** Signs the user out everywhere, discarding both stored credentials. */
    private fun logout() {
        Wire.Region.entries.forEach { store.clear(it) }
        refreshCredential()
        state = state.copy(models = emptyList(), balance = null, status = "已退出登录")
        toast("已退出登录")
    }

    private fun Wire.Region.toLoginRealm(): Login.Realm =
        if (this == Wire.Region.GLOBAL) Login.Realm.GLOBAL else Login.Realm.CN

    private fun regionLabel(region: Wire.Region): String =
        if (region == Wire.Region.GLOBAL) "国际版" else "国内版"

    private fun formatExpiry(cred: Credential): String {
        if (cred.expiresAt <= 0L) return ""
        // Credentials written by different tools carry either seconds or
        // milliseconds; anything far below the epoch-millisecond range is
        // seconds, so normalise before formatting.
        val millis = if (cred.expiresAt < 1_000_000_000_000L) cred.expiresAt * 1000 else cred.expiresAt
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** Keeps a loading indicator visible long enough to be noticed. */
        private const val MIN_LOADING_MS = 600L
        private const val POLL_INTERVAL_MS = 3000L
        private const val LOGIN_TIMEOUT_MS = 9 * 60 * 1000L
    }
}
