package com.adbtool.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.suqi8.coui.kmp.basic.COUIScrollBehavior
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBar
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBarItem
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBarScrim
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.Scaffold
import io.github.suqi8.coui.kmp.basic.SnackbarHost
import io.github.suqi8.coui.kmp.basic.SnackbarHostState
import io.github.suqi8.coui.kmp.basic.TopAppBar
import io.github.suqi8.coui.kmp.blur.TopAppBarGlow
import io.github.suqi8.coui.kmp.blur.layerBackdrop
import io.github.suqi8.coui.kmp.effect.LocalMaterialBackdrop
import io.github.suqi8.coui.kmp.effect.LocalPanelMaterialBlur
import io.github.suqi8.coui.kmp.effect.LocalPopupMaterialBlur
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Link
import io.github.suqi8.coui.kmp.icon.extended.Notes
import io.github.suqi8.coui.kmp.icon.extended.NotesFill
import io.github.suqi8.coui.kmp.icon.extended.Refresh
import io.github.suqi8.coui.kmp.icon.extended.Tune
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.adbtool.core.AdbxConfig
import com.adbtool.core.AdbxContract
import com.adbtool.data.AdbRepository
import com.adbtool.data.LiveAdbState
import com.adbtool.data.OpenWirelessSettingsResult

private val TAB_TITLES = listOf("无线调试", "自动化", "拦截日志")

@Composable
fun AdbxApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = COUIScrollBehavior()

    var selectedTab by remember { mutableIntStateOf(0) }
    var config by remember { mutableStateOf(AdbRepository.loadConfig(context)) }
    var liveState by remember { mutableStateOf(LiveAdbState()) }
    var busy by remember { mutableStateOf(false) }
    var debouncedRefreshJob by remember { mutableStateOf<Job?>(null) }
    var pendingAutoCopyOnPortReady by remember { mutableStateOf(false) }

    fun showTip(msg: String) {
        scope.launch {
            snackbarHostState.showSnackbar(msg)
        }
    }

    fun copyText(label: String, text: String, feedback: String = "已复制：$text") {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        showTip(feedback)
    }

    fun refreshAll(
        withPing: Boolean = false,
        forceRootProbe: Boolean = false,
        autoCopyIfConfigured: Boolean = false,
    ) {
        scope.launch {
            config = AdbRepository.loadConfig(context)
            val state = AdbRepository.inspectLiveState(
                context = context,
                withPing = withPing,
                forceRootProbe = forceRootProbe,
            )
            liveState = state
            if (autoCopyIfConfigured && config.autoCopyAddress && state.primaryAddress.isNotBlank()) {
                pendingAutoCopyOnPortReady = false
                copyText("ADB 地址", state.primaryAddress, "已自动复制：${state.primaryAddress}")
            }
        }
    }

    /**
     * 对高频 Settings.Global 变更做 150ms 防抖合并，避免短时间内连续触发多次 Root `ss -tlnp`。
     */
    fun scheduleDebouncedRefresh() {
        debouncedRefreshJob?.cancel()
        debouncedRefreshJob = scope.launch {
            delay(150L)
            refreshAll(withPing = false)
        }
    }

    fun updateConfig(transform: (AdbxConfig) -> AdbxConfig) {
        val next = transform(config).normalized()
        config = next
        scope.launch {
            val synced = AdbRepository.saveConfig(context, next)
            if (!synced) {
                showTip("已保存到本地，但 system_server 未响应（请确认已在 LSPosed 启用 ADB Tool 并重启）")
            }
            liveState = AdbRepository.inspectLiveState(context, withPing = false)
        }
    }

    LaunchedEffect(Unit) {
        refreshAll(withPing = true, forceRootProbe = false)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAll(withPing = true, forceRootProbe = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 当无线调试已开启且尚未拿到 TLS 端口时，做有限次轻量自动复查（350/550/900/1400ms），
    // 拿到端口或开关关闭/离开页面即自动取消，彻底消除一直停在“等待 TLS 端口”的困扰。
    LaunchedEffect(liveState.hookAlive, liveState.wirelessTlsEnabled, liveState.tlsPort) {
        if (!liveState.hookAlive || !liveState.wirelessTlsEnabled || liveState.tlsPort != null) {
            return@LaunchedEffect
        }
        val delaysMs = longArrayOf(350L, 550L, 900L, 1_400L)
        for ((idx, waitMs) in delaysMs.withIndex()) {
            delay(waitMs)
            val state = AdbRepository.inspectLiveState(
                context = context,
                withPing = idx >= 1,
                forceRootProbe = false,
            )
            liveState = state
            if (!state.wirelessTlsEnabled || state.tlsPort != null) {
                if (pendingAutoCopyOnPortReady && config.autoCopyAddress && state.primaryAddress.isNotBlank()) {
                    pendingAutoCopyOnPortReady = false
                    copyText("ADB 地址", state.primaryAddress, "已自动复制：${state.primaryAddress}")
                }
                break
            }
        }
    }

    DisposableEffect(context) {
        val handler = Handler(Looper.getMainLooper())
        val eventsUri = Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_EVENTS)
        val configUri = Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_CONFIG)
        val pairedDevicesUri = Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_PAIRED_DEVICES)
        // ① 解决场景：此前任意 Settings.Global 键变化都会无差别触发 inspectLiveState()（含 su -c ss -tlnp），
        //    单次状态变更写 3 个键会并发 fork 多次 Root 进程。
        // ② 分流边界：仅日志/已配对设备键变更时轻量直读（零子进程）；仅配置键变更时同步配置；
        //    其余状态键（adb_wifi_enabled / hook_state）经 150ms 防抖合并后刷新。
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                when (uri) {
                    eventsUri -> {
                        liveState = liveState.copy(recentEvents = AdbRepository.readEvents(context))
                    }
                    pairedDevicesUri -> {
                        liveState = liveState.copy(
                            pairedDevices = if (liveState.hookAlive) {
                                AdbRepository.readPairedDevices(context)
                            } else {
                                emptyList()
                            },
                        )
                    }
                    configUri -> {
                        config = AdbRepository.loadConfig(context)
                    }
                    else -> {
                        scheduleDebouncedRefresh()
                    }
                }
            }

            override fun onChange(selfChange: Boolean) {
                scheduleDebouncedRefresh()
            }
        }
        val cr = context.contentResolver
        val uris = listOf(
            Settings.Global.getUriFor("adb_wifi_enabled"),
            Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_HOOK_STATE),
            eventsUri,
            pairedDevicesUri,
            configUri,
        )
        uris.forEach { uri ->
            runCatching { cr.registerContentObserver(uri, false, contentObserver) }
        }
        onDispose {
            debouncedRefreshJob?.cancel()
            runCatching { cr.unregisterContentObserver(contentObserver) }
        }
    }

    val colors = COUITheme.colorScheme
    val pageColor = colors.backgroundWithCard
    val pageBackdrop = rememberPageBackdrop()
    val materialBackdrop = rememberMaterialBackdropProvider(pageBackdrop)
    val popupBlur = rememberPopupMaterialBlur(pageBackdrop)

    // 顶栏接入 COUI 17 凝光渐进模糊：有 backdrop 时顶栏自身透明并抑制分割线，由 TopAppBarGlow 随滚动淡入；
    // 无 backdrop（API 30~32 降级）时保持实色背景并恢复默认分割线行为。
    val topBarColor = if (pageBackdrop != null) Color.Transparent else pageColor
    val topBarGlow: (@Composable BoxScope.() -> Unit)? = if (pageBackdrop != null) {
        {
            TopAppBarGlow(
                backdrop = pageBackdrop,
                scrollOffsetPx = { scrollBehavior.state.glowScrollOffsetPx },
                isDark = colors.isDark,
                baseColor = pageColor,
                enabled = true,
            )
        }
    } else {
        null
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = pageColor,
        topBar = {
            TopAppBar(
                title = TAB_TITLES[selectedTab],
                color = topBarColor,
                subtitle = when {
                    selectedTab == 0 && !liveState.hookAlive -> "模块未激活 · 需重启生效"
                    selectedTab == 0 && liveState.primaryAddress.isNotBlank() -> liveState.primaryAddress
                    selectedTab == 0 && liveState.wirelessTlsEnabled -> "无线调试已开启"
                    selectedTab == 0 -> "无线调试已关闭"
                    selectedTab == 1 -> "广播、Shell 命令与快捷磁贴"
                    selectedTab == 2 -> "共 ${liveState.recentEvents.size} 条系统审计记录"
                    else -> "ADB Tool"
                },
                scrollBehavior = scrollBehavior,
                glow = topBarGlow,
                actions = {
                    IconButton(
                        onClick = {
                            refreshAll(withPing = true, forceRootProbe = true)
                            showTip("状态已刷新")
                        },
                    ) {
                        Icon(
                            imageVector = COUIIcons.Refresh,
                            contentDescription = "刷新",
                            tint = colors.labelPrimary,
                        )
                    }
                },
            )
        },
        bottomBar = {
            // 录制层（content 上的 layerBackdrop）与采样方（bottomBar）严格分离为兄弟节点，避免自采样闪烁。
            CompositionLocalProvider(LocalMaterialBackdrop provides materialBackdrop) {
                FloatingNavigationBar {
                    FloatingNavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = COUIIcons.Tune,
                        label = TAB_TITLES[0],
                    )
                    FloatingNavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = COUIIcons.Link,
                        label = TAB_TITLES[1],
                    )
                    FloatingNavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = COUIIcons.Notes,
                        selectedIcon = COUIIcons.NotesFill,
                        label = TAB_TITLES[2],
                    )
                }
            }
        },
        snackbarHost = {
            SnackbarHost(state = snackbarHostState)
        },
    ) { innerPadding ->
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val pagePadding = remember(innerPadding, navBottom) {
            PageContentPadding(innerPadding, navBottom)
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop) else Modifier),
        ) {
            // 向正文子树注入弹窗与下拉菜单的 COUI 17 毛玻璃材质（OverlayDialog / OverlayDropdownPreference 自动生效）。
            CompositionLocalProvider(
                LocalPopupMaterialBlur provides popupBlur,
                LocalPanelMaterialBlur provides popupBlur,
            ) {
                when (selectedTab) {
                    0 -> ControlTab(
                        contentPadding = pagePadding,
                        scrollBehavior = scrollBehavior,
                        config = config,
                        liveState = liveState,
                        busy = busy,
                        onUpdateConfig = ::updateConfig,
                        onToggleWirelessAdb = { target ->
                            scope.launch {
                                busy = true
                                val ok = AdbRepository.setWirelessAdb(context, target, source = "adb_tool_ui")
                                busy = false
                                if (ok) {
                                    showTip(if (target) "已开启无线调试" else "已关闭无线调试")
                                    pendingAutoCopyOnPortReady = target && config.autoCopyAddress
                                    refreshAll(withPing = false, autoCopyIfConfigured = target)
                                } else {
                                    pendingAutoCopyOnPortReady = false
                                    showTip("切换失败，请确认已在 LSPosed 启用 ADB Tool 并重启")
                                    refreshAll(withPing = false)
                                }
                            }
                        },
                        onToggleFixedTcp = { target ->
                            scope.launch {
                                busy = true
                                showTip(if (target) "正在切换至固定 TCP:${config.fixedTcpPort}（adbd 将短暂重启）" else "正在关闭固定 TCP 模式…")
                                val ok = if (target) {
                                    AdbRepository.enableFixedTcpPort(config.fixedTcpPort)
                                } else {
                                    AdbRepository.disableFixedTcpPort(liveState.fixedTcpPort ?: config.fixedTcpPort)
                                }
                                busy = false
                                showTip(
                                    when {
                                        target && ok -> "固定 TCP 端口 ${config.fixedTcpPort} 已生效"
                                        target -> "开启固定 TCP 失败（需 Root 权限）"
                                        ok -> "已关闭固定 TCP，切回 TLS 模式"
                                        else -> "关闭固定 TCP 失败"
                                    },
                                )
                                refreshAll(withPing = false, forceRootProbe = true, autoCopyIfConfigured = target && ok)
                            }
                        },
                        onPingHook = {
                            scope.launch {
                                val ok = AdbRepository.pingHook(context)
                                refreshAll(withPing = false)
                                showTip(if (ok) "system_server API 102 Hook 实时心跳正常" else "未收到 Hook 响应，请在 LSPosed 启用 ADB Tool 并重启")
                            }
                        },
                        onRecheckRoot = {
                            scope.launch {
                                refreshAll(withPing = false, forceRootProbe = true)
                                val granted = AdbRepository.inspectLiveState(context, forceRootProbe = false).hasRoot
                                showTip(if (granted) "已检测到 Root 权限，固定 TCP 端口已解锁" else "仍未获取到 Root 权限，固定 TCP 相关设置保持禁用")
                            }
                        },
                        onOpenSystemWirelessSettings = {
                            when (AdbRepository.openSystemWirelessDebugging(context, liveState.hookAlive)) {
                                OpenWirelessSettingsResult.DIRECT_WIRELESS -> Unit
                                OpenWirelessSettingsResult.FALLBACK_DEV_OPTIONS ->
                                    showTip("模块未激活，已打开开发者选项，请手动进入无线调试")
                                OpenWirelessSettingsResult.FAILED ->
                                    showTip("无法打开系统无线调试设置")
                            }
                        },
                        onUnpairDevice = { device ->
                            scope.launch {
                                busy = true
                                val ok = AdbRepository.unpairDevice(context, device.fingerprint)
                                busy = false
                                showTip(
                                    if (ok) {
                                        "已取消配对：${device.name}"
                                    } else {
                                        "取消配对未生效，请确认模块已激活"
                                    },
                                )
                                refreshAll(withPing = true)
                            }
                        },
                        onCopy = ::copyText,
                    )
                    1 -> AutomationTab(
                        contentPadding = pagePadding,
                        scrollBehavior = scrollBehavior,
                        config = config,
                        liveState = liveState,
                        onUpdateConfig = ::updateConfig,
                        onCopy = ::copyText,
                        onShowTip = ::showTip,
                        onAfterTestBroadcast = { refreshAll(withPing = false) },
                    )
                    else -> LogsTab(
                        contentPadding = pagePadding,
                        scrollBehavior = scrollBehavior,
                        events = liveState.recentEvents,
                        hookAlive = liveState.hookAlive,
                        onRefresh = { refreshAll(withPing = true) },
                        onClear = {
                            scope.launch {
                                AdbRepository.clearEvents(context)
                                refreshAll(withPing = false)
                                showTip("已清空拦截日志")
                            }
                        },
                        onCopyAll = { text -> copyText("ADB Tool 日志", text, "已复制全部日志") },
                    )
                }
            }
            // 按 COUI 17 规范将底部渐变淡出层放在 pageBackdrop 录制容器内（正文之上、悬浮底栏之下），
            // 使底栏胶囊采样到柔和淡向页面底色的背景并弱化手势导航区穿透干扰。
            FloatingNavigationBarScrim(
                modifier = Modifier.align(Alignment.BottomCenter),
                color = pageColor,
            )
        }
    }
}
