package com.agentpad.workspace.hub.ui

import com.agentpad.workspace.hub.bridge.AccountTotals
import com.agentpad.workspace.hub.bridge.CallRecord
import com.agentpad.workspace.hub.bridge.DotShape
import com.agentpad.workspace.hub.data.CheckinItem
import com.agentpad.workspace.hub.proto.Balance
import com.agentpad.workspace.hub.proto.Credential
import com.agentpad.workspace.hub.proto.HubModel
import com.agentpad.workspace.hub.proto.SavedAccount
import com.agentpad.workspace.hub.proto.Wire

/**
 * Which page the hub is showing.
 *
 * 内置 Agent 页已按要求移除：只保留账号 / 端点 / 记录 / 积分四页。
 */
enum class HubTab(val label: String) {
    Credential("账号"),
    Bridge("本地端点"),
    Calls("调用记录"),
    Rewards("积分"),
}

/** Everything the pages render; owned by the activity and backed by the service. */
data class HubState(
    val credential: Credential? = null,
    val expiryText: String = "",
    val bridgeRunning: Boolean = false,
    val port: Int = 8765,
    val secret: String = "wb-local",
    val lanEnabled: Boolean = false,
    val lanKey: String = "wb-lan",
    val lanAddresses: List<String> = emptyList(),
    val status: String = "",
    val balance: Balance? = null,
    val checkinMessage: String = "",
    val checkinItems: List<CheckinItem> = emptyList(),
    val models: List<HubModel> = emptyList(),
    val notificationsAllowed: Boolean = true,
    val batteryExempt: Boolean = false,
    val loading: Loading? = null,
    val showCredentialDrawer: Boolean = false,
    val showLogoutConfirm: Boolean = false,
    val overlayAllowed: Boolean = false,
    val calls: List<CallRecord> = emptyList(),
    val accountTotals: AccountTotals = AccountTotals(),
    val callLogLimit: Int = 500,
    val showCallSettings: Boolean = false,
    val showModelStats: Boolean = false,
    val callLogBytes: Long = 0,
    val overlayOpacity: Float = 0.94f,
    val overlayLocked: Boolean = false,
    val stealthEnabled: Boolean = false,
    val dotColor: Int = 0xFF34C759.toInt(),
    val dotSize: Int = 12,
    val dotShape: DotShape = DotShape.FILLED,
    val dotAlpha: Float = 1f,
    val burnInEnabled: Boolean = true,
    val burnInIntervalMs: Long = 120_000L,
    val adjustingDot: Boolean = false,
    val realm: Wire.Region = Wire.Region.CN,
    val accounts: Map<Wire.Region, List<SavedAccount>> = emptyMap(),
    val activeAccountId: String? = null,
)

/** Which operation is in flight, so each control can show its own indicator. */
enum class Loading { CHECKIN, BALANCE, MODELS, STREAK, ACTIVITY, TRAVEL, NIGHT }

/** Whether any build holds at least one saved account. */
val HubState.hasAnyCredential: Boolean
    get() = accounts.values.any { it.isNotEmpty() }

/** Product name shown in every hub surface. */
const val HUB_TITLE = "CK Studio"
/** One-line description under the title. */
const val HUB_SUBTITLE = "账号接入 · 本地 OpenAI 兼容端点 · 调用统计"
