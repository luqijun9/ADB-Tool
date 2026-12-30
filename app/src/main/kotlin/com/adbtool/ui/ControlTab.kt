@file:OptIn(ExperimentalScrollBarApi::class)

package com.adbtool.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.basic.ScrollBehavior
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.basic.VerticalScrollBar
import io.github.suqi8.coui.kmp.basic.rememberScrollBarAdapter
import io.github.suqi8.coui.kmp.interfaces.ExperimentalScrollBarApi
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.OverlayDropdownPreference
import io.github.suqi8.coui.kmp.preference.PreferenceCategory
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.utils.rememberCOUIFlingBehavior
import com.adbtool.core.AdbxConfig
import com.adbtool.core.ClosePolicy
import com.adbtool.core.PairedAdbDevice
import com.adbtool.data.LiveAdbState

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
    scrollBehavior: ScrollBehavior,
    config: AdbxConfig,
    liveState: LiveAdbState,
    busy: Boolean,
    onUpdateConfig: ((AdbxConfig) -> AdbxConfig) -> Unit,
    onToggleWirelessAdb: (Boolean) -> Unit,
    onToggleFixedTcp: (Boolean) -> Unit,
    onPingHook: () -> Unit,
    onRecheckRoot: () -> Unit,
    onOpenSystemWirelessSettings: () -> Unit,
    onUnpairDevice: (PairedAdbDevice) -> Unit,
    onCopy: (label: String, text: String, feedback: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showCustomDelayDialog by remember { mutableStateOf(false) }
    var showPortDialog by remember { mutableStateOf(false) }
    var selectedPairedDevice by remember { mutableStateOf<PairedAdbDevice?>(null) }
    val listState = rememberLazyListState()
    val colors = COUITheme.colorScheme
    val textStyles = COUITheme.textStyles

    val hookAlive = liveState.hookAlive
    val hasRoot = liveState.hasRoot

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

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.couiListScroll(scrollBehavior),
            contentPadding = contentPadding,
            flingBehavior = rememberCOUIFlingBehavior(),
        ) {
            // 0. 模块未激活顶部醒目警告（未重启/未勾选 LSPosed 时置顶提示，绝不伪装成已生效）
            if (!hookAlive) {
                item(key = "inactive_banner") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 16.dp),
                        insideMargin = PaddingValues(16.dp),
                        onClick = onPingHook,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(color = colors.orange, sizeDp = 9)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "LSPosed 系统框架 Hook 尚未激活",
                                style = textStyles.headlineXS,
                                color = colors.orange,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "你尚未重启或未在 LSPosed 中启用 ADB Tool（静态作用域 system）。当前所有防关闭与系统控制功能处于未激活状态；重启生效后，后续仅改系统 Hook 将自动热重载。点此重试心跳。",
                            style = textStyles.bodyS,
                            color = colors.labelSecondary,
                        )
                    }
                }
            }

            // 1. 顶部实时无线调试状态与一键开关/复制大卡片
            item(key = "hero") {
                LiveStatusHeroCard(
                    liveState = liveState,
                    busy = busy,
                    onToggleWirelessAdb = onToggleWirelessAdb,
                    onOpenSystemWirelessSettings = onOpenSystemWirelessSettings,
                    onCopy = onCopy,
                )
            }

            // 2. 已配对的无线调试设备（由 system_server 实时同步，绕开系统设置页偶发不显示的问题）
            item(key = "paired_devices") {
                val pairedDevices = liveState.pairedDevices
                PreferenceCategory(
                    title = when {
                        !hookAlive -> "已配对的设备（需先激活模块）"
                        pairedDevices.isNotEmpty() -> "已配对的设备（${pairedDevices.size}）"
                        else -> "已配对的设备"
                    },
                )
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                ) {
                    CardListGroup {
                        when {
                            !hookAlive -> {
                                item(key = "paired_inactive") {
                                    BasicComponent(
                                        title = "暂无法读取设备列表",
                                        summary = "模块激活后可实时查看已配对设备、连接状态并取消配对",
                                        enabled = false,
                                    )
                                }
                            }
                            pairedDevices.isEmpty() -> {
                                item(key = "paired_empty") {
                                    BasicComponent(
                                        title = "暂无已配对设备",
                                        summary = "点此打开系统无线调试，使用配对码添加电脑",
                                        onClick = onOpenSystemWirelessSettings,
                                    )
                                }
                            }
                            else -> {
                                pairedDevices.forEach { device ->
                                    item(key = "paired_${device.fingerprint.ifBlank { device.name }}") {
                                        BasicComponent(
                                            title = device.name,
                                            summary = if (device.fingerprint.isNotBlank()) {
                                                "指纹 ${device.fingerprint}"
                                            } else {
                                                "已授权设备"
                                            },
                                            endActions = {
                                                val dotColor = if (device.connected) colors.success else colors.labelTertiary
                                                StatusDot(color = dotColor)
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = if (device.connected) "已连接" else "已配对",
                                                    style = textStyles.bodyS,
                                                    color = if (device.connected) colors.success else colors.labelSecondary,
                                                )
                                            },
                                            onClick = { selectedPairedDevice = device },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. 锁屏防关闭与延迟关闭（未激活时全部置灰，避免虚假可配置）
            item(key = "keep_alive_policy") {
                PreferenceCategory(
                    title = if (hookAlive) "锁屏防关闭与延迟策略" else "锁屏防关闭与延迟策略（需先激活模块）",
                )
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                ) {
                    CardListGroup {
                        item(key = "guard_enabled") {
                            SwitchPreference(
                                title = "启用锁屏防关闭保护",
                                summary = when {
                                    !hookAlive -> "模块未激活，请在 LSPosed 启用并重启后生效"
                                    !config.guardEnabled -> "已暂停，交由系统默认行为管理"
                                    config.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE -> "当前策略：持续拦截系统/休眠自动关闭"
                                    else -> "当前策略：锁屏后保持 ${config.screenOffDelayMinutes} 分钟再自动关闭"
                                },
                                checked = hookAlive && config.guardEnabled,
                                enabled = hookAlive,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(guardEnabled = checked) }
                                },
                            )
                        }
                        item(key = "close_policy") {
                            OverlayDropdownPreference(
                                title = "自动关闭时机",
                                summary = if (selectedPolicyIndex == 5) {
                                    "当前自定义：锁屏 ${config.screenOffDelayMinutes} 分钟后关闭"
                                } else {
                                    "基于 AlarmManager 深度休眠精准计时，亮屏自动取消"
                                },
                                items = POLICY_OPTIONS,
                                selectedIndex = selectedPolicyIndex,
                                enabled = hookAlive && config.guardEnabled,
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
                        }
                        item(key = "bssid_roam") {
                            SwitchPreference(
                                title = "Wi-Fi 漫游时保持不断连",
                                summary = "2.4G/5G 或 Mesh 切换 BSSID 时同步更新记录，阻止系统断开无线调试",
                                checked = config.allowBssidRoam,
                                enabled = hookAlive && config.guardEnabled,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(allowBssidRoam = checked) }
                                },
                            )
                        }
                        item(key = "auto_refresh_network") {
                            SwitchPreference(
                                title = "网络变动后自动重连刷新",
                                summary = "Wi-Fi 断连恢复、IP 变更或 BSSID 漫游后短暂重开 TLS 以刷新 mDNS，避免电脑端断连后无法自动重连",
                                checked = config.autoRefreshOnNetworkChange,
                                enabled = hookAlive && config.guardEnabled,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(autoRefreshOnNetworkChange = checked) }
                                },
                            )
                        }
                        item(key = "manual_close") {
                            SwitchPreference(
                                title = "亮屏时允许手动关闭",
                                summary = "屏幕点亮时，放行在系统设置、通知栏或 Shell 中主动关闭无线调试",
                                checked = config.allowManualCloseWhenScreenOn,
                                enabled = hookAlive && config.guardEnabled,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(allowManualCloseWhenScreenOn = checked) }
                                },
                            )
                        }
                    }
                }
            }

            // 3. 固定 TCP 端口与连接体验（无 Root 时固定端口开关和端口号设置项严格置灰）
            item(key = "fixed_tcp") {
                PreferenceCategory(
                    title = if (hasRoot) "固定端口与连接体验" else "固定端口与连接体验（固定 TCP 需 Root）",
                )
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                ) {
                    CardListGroup {
                        item(key = "fixed_tcp_switch") {
                            SwitchPreference(
                                title = "固定 TCP 端口模式（adb tcpip）",
                                summary = when {
                                    !hasRoot -> "未授予 Root 权限，无法修改 service.adb.tcp.port（已禁用）"
                                    liveState.fixedTcpPort != null && liveState.fixedTcpVerified ->
                                        "已实测监听 TCP:${liveState.fixedTcpPort}（adbd 活跃）"
                                    else ->
                                        "关闭状态（使用原生随机 TLS 端口）；开启会短暂重启 adbd"
                                },
                                checked = hasRoot && liveState.fixedTcpVerified,
                                enabled = hasRoot && !busy,
                                onCheckedChange = { target -> onToggleFixedTcp(target) },
                            )
                        }
                        item(key = "fixed_tcp_port") {
                            BasicComponent(
                                title = "固定端口号",
                                summary = if (hasRoot) {
                                    "开启固定 TCP 模式时绑定的端口（1024–65535）"
                                } else {
                                    "需授予 Root 权限后才可配置固定端口号"
                                },
                                enabled = hasRoot,
                                endActions = {
                                    Text(
                                        text = config.fixedTcpPort.toString(),
                                        style = textStyles.bodyS,
                                        color = colors.labelSecondary,
                                    )
                                },
                                onClick = if (hasRoot) {
                                    { showPortDialog = true }
                                } else {
                                    null
                                },
                            )
                        }
                        item(key = "auto_copy") {
                            SwitchPreference(
                                title = "开启后自动复制连接地址",
                                summary = "在 App 内开启无线调试或固定端口后自动写入剪贴板",
                                checked = config.autoCopyAddress,
                                enabled = hookAlive || hasRoot,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { it.copy(autoCopyAddress = checked) }
                                },
                            )
                        }
                    }
                }
            }

            // 4. 运行环境真实诊断
            item(key = "diagnostics") {
                PreferenceCategory(title = "运行环境与状态诊断")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                ) {
                    CardListGroup {
                        item(key = "diag_hook") {
                            val h = liveState.hookState
                            val hookSummary = if (hookAlive) {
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
                                "未检测到本次开机的 system_server 注入，点击重试心跳"
                            }
                            BasicComponent(
                                title = "LSPosed 系统框架 Hook (API 102)",
                                summary = hookSummary,
                                endActions = {
                                    val statusColor = if (hookAlive) colors.success else colors.orange
                                    StatusDot(color = statusColor)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (hookAlive) "运行中" else "未激活",
                                        style = textStyles.bodyS,
                                        color = statusColor,
                                    )
                                },
                                onClick = onPingHook,
                            )
                        }
                        item(key = "diag_root") {
                            BasicComponent(
                                title = "Root 权限（仅固定 TCP 端口需要）",
                                summary = if (hasRoot) {
                                    "已授权 uid=0：已解锁固定 TCP 端口与 ss 监听校验"
                                } else {
                                    "未授权：固定 TCP 端口相关项已置灰；点此重新检测"
                                },
                                endActions = {
                                    val dotColor = if (hasRoot) colors.success else colors.labelTertiary
                                    StatusDot(color = dotColor)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (hasRoot) "已授权" else "未授权",
                                        style = textStyles.bodyS,
                                        color = if (hasRoot) colors.success else colors.labelSecondary,
                                    )
                                },
                                onClick = onRecheckRoot,
                            )
                        }
                    }
                }
            }

            item(key = "control_tail_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }

        VerticalScrollBar(
            adapter = rememberScrollBarAdapter(listState),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight(),
            trackPadding = contentPadding,
        )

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

        PairedDeviceDetailDialog(
            device = selectedPairedDevice,
            busy = busy,
            onDismiss = { selectedPairedDevice = null },
            onUnpair = { target ->
                selectedPairedDevice = null
                onUnpairDevice(target)
            },
        )
    }
}

@Composable
private fun LiveStatusHeroCard(
    liveState: LiveAdbState,
    busy: Boolean,
    onToggleWirelessAdb: (Boolean) -> Unit,
    onOpenSystemWirelessSettings: () -> Unit,
    onCopy: (label: String, text: String, feedback: String) -> Unit,
) {
    // 顶部状态严格忠实于 Settings.Global.adb_wifi_enabled（无线调试开关），不被残留 tcp prop 误导
    val tlsOn = liveState.wirelessTlsEnabled
    val primaryAddr = liveState.primaryAddress
    val canToggleWireless = liveState.hookAlive && !busy
    val colors = COUITheme.colorScheme
    val textStyles = COUITheme.textStyles

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp),
        insideMargin = PaddingValues(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color = if (tlsOn) colors.success else colors.labelTertiary, sizeDp = 10)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (tlsOn) "无线调试已开启" else "无线调试已关闭",
                    style = textStyles.headlineS,
                    color = colors.labelPrimary,
                )
            }
            Text(
                text = when {
                    liveState.wifiSsid.isNotBlank() -> liveState.wifiSsid
                    liveState.lanIp.isNotBlank() -> "Wi-Fi 已连"
                    else -> "未连接 Wi-Fi"
                },
                style = textStyles.bodyS,
                color = colors.labelSecondary,
            )
        }

        Spacer(Modifier.height(10.dp))

        val headlineText = when {
            primaryAddr.isNotBlank() -> primaryAddr
            tlsOn && liveState.lanIp.isNotBlank() && !liveState.hookAlive ->
                "${liveState.lanIp}（端口待模块激活）"
            tlsOn && liveState.lanIp.isNotBlank() ->
                "${liveState.lanIp}（等待 TLS 端口）"
            liveState.lanIp.isNotBlank() -> liveState.lanIp
            else -> "— : —"
        }
        Text(
            text = headlineText,
            style = if (primaryAddr.isNotBlank()) textStyles.displayXS else textStyles.headlineS,
            color = if (primaryAddr.isNotBlank()) colors.primary else colors.labelSecondary,
        )

        Spacer(Modifier.height(6.dp))

        val detailLine = buildString {
            append("TLS 无线调试：")
            append(
                when {
                    !tlsOn -> "已关闭"
                    liveState.tlsPort != null -> "端口 ${liveState.tlsPort}"
                    !liveState.hookAlive -> "已开启（未激活模块无法读取端口）"
                    else -> "已开启（等待端口）"
                },
            )
            if (liveState.fixedTcpPort != null && liveState.fixedTcpVerified) {
                append("\n固定 TCP：端口 ${liveState.fixedTcpPort}（已实测监听）")
            } else if (!liveState.hasRoot && liveState.rawTcpPropPort != null) {
                append("\n固定 TCP：无 Root，未校验监听状态")
            }
        }
        Text(
            text = detailLine,
            style = textStyles.bodyS,
            color = colors.labelSecondary,
        )

        Spacer(Modifier.height(14.dp))

        // 主操作按钮：始终显式展示「开启无线调试 / 关闭无线调试」
        TextButton(
            text = when {
                !liveState.hookAlive -> if (tlsOn) "关闭无线调试（需先激活模块）" else "开启无线调试（需先激活模块）"
                tlsOn -> "关闭无线调试"
                else -> "开启无线调试"
            },
            onClick = { onToggleWirelessAdb(!tlsOn) },
            enabled = canToggleWireless,
            modifier = Modifier.fillMaxWidth(),
            colors = if (!tlsOn && canToggleWireless) {
                ButtonDefaults.textButtonColorsPrimary()
            } else {
                ButtonDefaults.textButtonColors()
            },
        )

        Spacer(Modifier.height(10.dp))

        // 快捷复制行：简洁定宽双按钮，绝不因长地址截断
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
            TextButton(
                text = "复制连接命令",
                onClick = {
                    if (primaryAddr.isNotBlank()) {
                        val cmd = "adb connect $primaryAddr"
                        onCopy("adb connect", cmd, "已复制命令：$cmd")
                    }
                },
                enabled = primaryAddr.isNotBlank(),
                modifier = Modifier.weight(1f),
                colors = if (primaryAddr.isNotBlank()) {
                    ButtonDefaults.textButtonColorsPrimary()
                } else {
                    ButtonDefaults.textButtonColors()
                },
            )
        }

        Spacer(Modifier.height(10.dp))

        TextButton(
            text = "打开系统无线调试",
            onClick = onOpenSystemWirelessSettings,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun PairedDeviceDetailDialog(
    device: PairedAdbDevice?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onUnpair: (PairedAdbDevice) -> Unit,
) {
    // 保留最近一次展示的设备信息，避免 OverlayDialog 退场动画期间文案瞬闪为空
    var lastShown by remember { mutableStateOf<PairedAdbDevice?>(null) }
    if (device != null) {
        lastShown = device
    }
    val display = device ?: lastShown
    val summary = remember(display) {
        if (display == null) {
            ""
        } else {
            buildString {
                append(if (display.connected) "状态：当前已通过无线调试连接" else "状态：已配对（当前未连接）")
                if (display.fingerprint.isNotBlank()) {
                    append("\n指纹：${display.fingerprint}")
                }
                append("\n取消配对后，该设备需重新输入配对码才能连接。")
            }
        }
    }

    OverlayDialog(
        show = device != null,
        title = display?.name.orEmpty(),
        summary = summary,
        onDismissRequest = onDismiss,
        content = {
            DialogButtonBar(
                negative = DialogButtonBarAction(
                    text = "关闭",
                    onClick = onDismiss,
                ),
                positive = DialogButtonBarAction(
                    text = "取消配对",
                    enabled = device != null && device.fingerprint.isNotBlank() && !busy,
                    recommended = false,
                    onClick = {
                        if (device != null) {
                            onUnpair(device)
                        }
                    },
                ),
            )
        },
    )
}

@Composable
private fun StatusDot(color: Color, sizeDp: Int = 8) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(color),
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
    val validNumber = text.toIntOrNull()?.takeIf { it in min..max }

    OverlayDialog(
        show = show,
        title = title,
        summary = summary,
        onDismissRequest = onDismiss,
        customContent = {
            TextField(
                value = text,
                onValueChange = { raw -> text = raw.filter { it.isDigit() }.take(5) },
                label = label,
                singleLine = true,
                showClearButton = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            )
        },
        content = {
            DialogButtonBar(
                negative = DialogButtonBarAction(
                    text = "取消",
                    onClick = onDismiss,
                ),
                positive = DialogButtonBarAction(
                    text = "保存",
                    enabled = validNumber != null,
                    recommended = true,
                    onClick = {
                        if (validNumber != null) {
                            onConfirm(validNumber)
                        }
                    },
                ),
            )
        },
    )
}
