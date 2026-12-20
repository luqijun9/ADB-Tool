package top.cbug.adbx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.SmallTitle
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.OverlayDropdownPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.ClosePolicy
import top.cbug.adbx.data.LiveAdbState

private val POLICY_OPTIONS = listOf(
    "锁屏 15 分钟后关闭",
    "锁屏 30 分钟后关闭",
    "锁屏 1 小时后关闭",
    "锁屏 2 小时后关闭",
    "永不自动关闭",
    "自定义延迟分钟数…",
)

@Composable
fun ControlTab(
    contentPadding: PaddingValues,
    config: AdbxConfig,
    liveState: LiveAdbState,
    busy: Boolean,
    onUpdateConfig: ((AdbxConfig) -> AdbxConfig) -> Unit,
    onToggleWirelessAdb: (Boolean) -> Unit,
    onToggleFixedTcp: (Boolean) -> Unit,
    onPingHook: () -> Unit,
    onCopy: (label: String, text: String, feedback: String) -> Unit,
) {
    var showCustomDelayDialog by remember { mutableStateOf(false) }
    var showPortDialog by remember { mutableStateOf(false) }

    val selectedPolicyIndex = remember(config.closePolicy, config.screenOffDelayMinutes) {
        when {
            config.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE -> 4
            config.screenOffDelayMinutes == 15 -> 0
            config.screenOffDelayMinutes == 30 -> 1
            config.screenOffDelayMinutes == 60 -> 2
            config.screenOffDelayMinutes == 120 -> 3
            else -> 5
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
    ) {
        // 1. 顶部实时连接状态大卡片
        item(key = "hero") {
            LiveStatusHeroCard(
                liveState = liveState,
                busy = busy,
                onToggleWirelessAdb = onToggleWirelessAdb,
                onCopy = onCopy,
            )
        }

        // 2. 锁屏防关闭与延迟关闭（核心功能）
        item(key = "keep_alive_policy") {
            SmallTitle(text = "锁屏防关闭与延迟策略")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            ) {
                SwitchPreference(
                    title = "启用锁屏防关闭保护",
                    summary = if (config.guardEnabled) {
                        if (config.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE) {
                            "当前策略：持续拦截系统/休眠自动关闭"
                        } else {
                            "当前策略：锁屏后保持 ${config.screenOffDelayMinutes} 分钟再自动关闭"
                        }
                    } else {
                        "已暂停，完全交由系统默认行为管理"
                    },
                    checked = config.guardEnabled,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(guardEnabled = checked) }
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                OverlayDropdownPreference(
                    title = "自动关闭时机",
                    summary = if (selectedPolicyIndex == 5) {
                        "当前自定义：锁屏 ${config.screenOffDelayMinutes} 分钟后关闭"
                    } else {
                        "基于 AlarmManager 深度休眠精准计时，亮屏自动取消"
                    },
                    items = POLICY_OPTIONS,
                    selectedIndex = selectedPolicyIndex,
                    enabled = config.guardEnabled,
                    onSelectedIndexChange = { idx ->
                        when (idx) {
                            0 -> onUpdateConfig {
                                it.copy(closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF, screenOffDelayMinutes = 15)
                            }
                            1 -> onUpdateConfig {
                                it.copy(closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF, screenOffDelayMinutes = 30)
                            }
                            2 -> onUpdateConfig {
                                it.copy(closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF, screenOffDelayMinutes = 60)
                            }
                            3 -> onUpdateConfig {
                                it.copy(closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF, screenOffDelayMinutes = 120)
                            }
                            4 -> onUpdateConfig {
                                it.copy(closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
                            }
                            5 -> showCustomDelayDialog = true
                        }
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    title = "Wi-Fi 漫游时保持不断连",
                    summary = "2.4G/5G 或 Mesh 切换 BSSID 时同步更新记录，阻止系统断开无线调试",
                    checked = config.allowBssidRoam,
                    enabled = config.guardEnabled,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(allowBssidRoam = checked) }
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    title = "亮屏时允许手动关闭",
                    summary = "屏幕点亮时，放行在系统设置、通知栏或 Shell 中主动关闭无线调试",
                    checked = config.allowManualCloseWhenScreenOn,
                    enabled = config.guardEnabled,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(allowManualCloseWhenScreenOn = checked) }
                    },
                )
            }
        }

        // 3. 固定 TCP 端口与地址复制（优化版）
        item(key = "fixed_tcp") {
            SmallTitle(text = "固定端口与连接体验")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            ) {
                SwitchPreference(
                    title = "固定 TCP 端口模式（adb tcpip）",
                    summary = when {
                        liveState.fixedTcpPort != null && liveState.fixedTcpVerified ->
                            "已实测监听 TCP:${liveState.fixedTcpPort}（adbd 活跃）"
                        liveState.fixedTcpPort != null ->
                            "属性已设为 ${liveState.fixedTcpPort}（等待 adbd 确认）"
                        else ->
                            "关闭状态（仅使用 Android 原生随机 TLS 端口）；开启会短暂重启 adbd"
                    },
                    checked = liveState.fixedTcpPort != null,
                    enabled = !busy && liveState.hasRoot,
                    onCheckedChange = { target -> onToggleFixedTcp(target) },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = "固定端口号",
                    summary = "开启固定 TCP 模式时绑定的端口（1024–65535）",
                    endActions = {
                        Text(
                            text = config.fixedTcpPort.toString(),
                            color = COUITheme.colorScheme.labelTertiary,
                            fontSize = 14.sp,
                        )
                    },
                    onClick = { showPortDialog = true },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    title = "开启后自动复制连接地址",
                    summary = "在 App 内开启无线调试或固定端口后自动写入剪贴板",
                    checked = config.autoCopyAddress,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(autoCopyAddress = checked) }
                    },
                )
            }
        }

        // 4. 运行环境精准诊断
        item(key = "diagnostics") {
            SmallTitle(text = "运行环境与 Hook 诊断")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            ) {
                val h = liveState.hookState
                val hookSummary = if (liveState.hookAlive) {
                    buildString {
                        append("API ${if (h.apiVersion > 0) h.apiVersion else 102}")
                        if (h.hookFingerprint.isNotBlank()) append(" · fp:${h.hookFingerprint.take(8)}")
                        if (h.hotReloadCount > 0) append(" · 热重载 ${h.hotReloadCount} 次")
                        append("\nSettingsProvider:")
                        append(if (h.settingsProviderHooked) "✓" else "✗")
                        append("  WiFi监听:")
                        append(if (h.wifiReceiverHooked) "✓" else "✗")
                        append("  系统广播:")
                        append(if (h.broadcastReceiverRegistered) "✓" else "✗")
                    }
                } else {
                    "未检测到本次开机的 system_server Hook，请在 LSPosed 启用 ADB Tool（静态作用域 system）并重启"
                }
                ArrowPreference(
                    title = "LSPosed 系统框架 Hook (API 102)",
                    summary = hookSummary,
                    endActions = {
                        StatusDot(active = liveState.hookAlive)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (liveState.hookAlive) "运行中" else "未激活",
                            color = if (liveState.hookAlive) Color(0xFF1F9D55) else Color(0xFFD97706),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    onClick = onPingHook,
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = "Root 权限（可选）",
                    summary = if (liveState.hasRoot) {
                        "已授权 uid=0：支持固定 TCP 端口、ss 端口校验与无 LSPosed 兜底"
                    } else {
                        "未授权（不影响核心功能：锁屏防关闭、延迟关闭、广播与地址复制均免 Root，仅固定 TCP 端口需要）"
                    },
                    endActions = {
                        StatusDot(active = liveState.hasRoot)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (liveState.hasRoot) "已授权" else "可选",
                            color = if (liveState.hasRoot) Color(0xFF1F9D55) else COUITheme.colorScheme.labelTertiary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    onClick = null,
                )
            }
        }
    }

    // 自定义延迟分钟数弹窗
    CustomNumberInputDialog(
        show = showCustomDelayDialog,
        title = "自定义锁屏延迟关闭",
        summary = "输入锁屏后继续保持无线调试的分钟数（1–1440）",
        initialValue = config.screenOffDelayMinutes.toString(),
        label = "分钟数",
        min = AdbxConfig.MIN_DELAY_MINUTES,
        max = AdbxConfig.MAX_DELAY_MINUTES,
        onDismiss = { showCustomDelayDialog = false },
        onConfirm = { minutes ->
            onUpdateConfig {
                it.copy(
                    guardEnabled = true,
                    closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                    screenOffDelayMinutes = minutes,
                )
            }
            showCustomDelayDialog = false
        },
    )

    // 修改固定 TCP 端口号弹窗
    CustomNumberInputDialog(
        show = showPortDialog,
        title = "设置固定 TCP 端口",
        summary = "常用端口为 5555（有效范围 1024–65535）",
        initialValue = config.fixedTcpPort.toString(),
        label = "端口号",
        min = AdbxConfig.MIN_PORT,
        max = AdbxConfig.MAX_PORT,
        onDismiss = { showPortDialog = false },
        onConfirm = { port ->
            onUpdateConfig { it.copy(fixedTcpPort = port) }
            showPortDialog = false
        },
    )
}

@Composable
private fun LiveStatusHeroCard(
    liveState: LiveAdbState,
    busy: Boolean,
    onToggleWirelessAdb: (Boolean) -> Unit,
    onCopy: (label: String, text: String, feedback: String) -> Unit,
) {
    val active = liveState.wirelessTlsEnabled || liveState.fixedTcpPort != null
    val primaryAddr = liveState.preferredConnectAddress

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 16.dp),
        insideMargin = PaddingValues(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(active = active, sizeDp = 10)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (active) "无线调试运行中" else "无线调试已关闭",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = COUITheme.colorScheme.labelPrimary,
                )
            }
            Text(
                text = when {
                    liveState.wifiSsid.isNotBlank() -> liveState.wifiSsid
                    liveState.lanIp.isNotBlank() -> "Wi-Fi 已连"
                    else -> "未连接 Wi-Fi"
                },
                fontSize = 13.sp,
                color = COUITheme.colorScheme.labelSecondary,
            )
        }

        Spacer(Modifier.height(10.dp))

        Text(
            text = primaryAddr.ifBlank {
                if (liveState.lanIp.isNotBlank()) "${liveState.lanIp}（等待端口）" else "— : —"
            },
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = if (primaryAddr.isNotBlank()) COUITheme.colorScheme.primary else COUITheme.colorScheme.labelSecondary,
        )

        Spacer(Modifier.height(6.dp))

        val detailLine = buildString {
            append("TLS: ")
            append(
                when {
                    liveState.tlsPort != null -> ":${liveState.tlsPort}"
                    liveState.wirelessTlsEnabled -> "已开(端口读取中)"
                    else -> "关"
                },
            )
            append("   ·   固定 TCP: ")
            append(
                when {
                    liveState.fixedTcpPort != null && liveState.fixedTcpVerified -> ":${liveState.fixedTcpPort} (已监听)"
                    liveState.fixedTcpPort != null -> ":${liveState.fixedTcpPort}"
                    else -> "关"
                },
            )
        }
        Text(
            text = detailLine,
            fontSize = 13.sp,
            color = COUITheme.colorScheme.labelSecondary,
        )

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextButton(
                text = if (liveState.wirelessTlsEnabled) "关闭无线调试" else "开启无线调试",
                onClick = { onToggleWirelessAdb(!liveState.wirelessTlsEnabled) },
                enabled = !busy,
                modifier = Modifier.weight(1f),
                colors = if (liveState.wirelessTlsEnabled) {
                    ButtonDefaults.textButtonColors()
                } else {
                    ButtonDefaults.textButtonColorsPrimary()
                },
            )
            TextButton(
                text = "复制地址",
                onClick = {
                    if (primaryAddr.isNotBlank()) {
                        onCopy("ADB 地址", primaryAddr, "已复制地址：$primaryAddr")
                    }
                },
                enabled = primaryAddr.isNotBlank(),
                modifier = Modifier.weight(1f),
            )
        }

        if (primaryAddr.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = "复制 adb connect $primaryAddr",
                    onClick = {
                        val cmd = "adb connect $primaryAddr"
                        onCopy("adb connect", cmd, "已复制命令：$cmd")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

@Composable
private fun StatusDot(active: Boolean, sizeDp: Int = 8) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(if (active) Color(0xFF1F9D55) else Color(0xFF9CA3AF)),
    )
}

@Composable
private fun CustomNumberInputDialog(
    show: Boolean,
    title: String,
    summary: String,
    initialValue: String,
    label: String,
    min: Int,
    max: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by remember(show, initialValue) { mutableStateOf(initialValue) }

    OverlayDialog(
        show = show,
        title = title,
        summary = summary,
        onDismissRequest = onDismiss,
        content = {
            TextField(
                value = text,
                onValueChange = { raw -> text = raw.filter { it.isDigit() }.take(5) },
                label = label,
                singleLine = true,
                showClearButton = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 16.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(16.dp))
                TextButton(
                    text = "保存",
                    onClick = {
                        val parsed = text.toIntOrNull()
                        if (parsed != null && parsed in min..max) {
                            onConfirm(parsed)
                        }
                    },
                    enabled = text.toIntOrNull()?.let { it in min..max } == true,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        },
    )
}
