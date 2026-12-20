package top.cbug.adbx.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.suqi8.coui.kmp.basic.COUIScrollBehavior
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.NavigationBar
import io.github.suqi8.coui.kmp.basic.NavigationBarDisplayMode
import io.github.suqi8.coui.kmp.basic.NavigationBarItem
import io.github.suqi8.coui.kmp.basic.Scaffold
import io.github.suqi8.coui.kmp.basic.SnackbarHost
import io.github.suqi8.coui.kmp.basic.SnackbarHostState
import io.github.suqi8.coui.kmp.basic.TopAppBar
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Link
import io.github.suqi8.coui.kmp.icon.extended.More
import io.github.suqi8.coui.kmp.icon.extended.Tune
import kotlinx.coroutines.launch
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract
import top.cbug.adbx.data.AdbRepository
import top.cbug.adbx.data.LiveAdbState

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

    fun refreshAll(withPing: Boolean = false, autoCopyIfConfigured: Boolean = false) {
        scope.launch {
            config = AdbRepository.loadConfig(context)
            val state = AdbRepository.inspectLiveState(context, withPing = withPing)
            liveState = state
            if (autoCopyIfConfigured && config.autoCopyAddress && state.preferredConnectAddress.isNotBlank()) {
                copyText("ADB 地址", state.preferredConnectAddress, "已自动复制：${state.preferredConnectAddress}")
            }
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

    // 首次启动时执行带心跳的完整刷新
    LaunchedEffect(Unit) {
        refreshAll(withPing = true)
    }

    // 回到前台时刷新实时状态
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAll(withPing = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 实时订阅 Settings.Global 变更（adb_wifi_enabled / hook 状态 / 拦截日志），告别定时轮询
    DisposableEffect(context) {
        val handler = Handler(Looper.getMainLooper())
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                refreshAll(withPing = false)
            }
        }
        val cr = context.contentResolver
        val uris = listOf(
            Settings.Global.getUriFor("adb_wifi_enabled"),
            Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_HOOK_STATE),
            Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_EVENTS),
            Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_CONFIG),
        )
        uris.forEach { uri ->
            runCatching { cr.registerContentObserver(uri, false, contentObserver) }
        }
        onDispose {
            runCatching { cr.unregisterContentObserver(contentObserver) }
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = TAB_TITLES[selectedTab],
                subtitle = when {
                    selectedTab == 0 && liveState.preferredConnectAddress.isNotBlank() ->
                        liveState.preferredConnectAddress
                    selectedTab == 0 && liveState.wirelessTlsEnabled -> "无线调试已开启"
                    selectedTab == 1 -> "MacroDroid / Tasker 广播与快捷磁贴"
                    selectedTab == 2 -> "共 ${liveState.recentEvents.size} 条系统审计记录"
                    else -> "ADB Tool"
                },
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(
                        onClick = {
                            refreshAll(withPing = true)
                            showTip("状态已刷新")
                        },
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        Icon(
                            imageVector = COUIIcons.More,
                            contentDescription = "刷新",
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar(
                mode = NavigationBarDisplayMode.IconAndText,
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = COUIIcons.Tune,
                    label = TAB_TITLES[0],
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = COUIIcons.Link,
                    label = TAB_TITLES[1],
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = COUIIcons.More,
                    label = TAB_TITLES[2],
                )
            }
        },
        snackbarHost = {
            SnackbarHost(state = snackbarHostState)
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            when (selectedTab) {
                0 -> ControlTab(
                    contentPadding = innerPadding,
                    config = config,
                    liveState = liveState,
                    busy = busy,
                    onUpdateConfig = ::updateConfig,
                    onToggleWirelessAdb = { target ->
                        scope.launch {
                            busy = true
                            val ok = AdbRepository.setWirelessAdb(context, target, source = "adbx_ui")
                            busy = false
                            if (ok) {
                                showTip(if (target) "已开启无线调试" else "已关闭无线调试")
                                refreshAll(withPing = false, autoCopyIfConfigured = target)
                            } else {
                                showTip("切换失败，请确认已在 LSPosed 启用 ADB Tool（system 作用域）并重启")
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
                            refreshAll(withPing = false, autoCopyIfConfigured = target && ok)
                        }
                    },
                    onPingHook = {
                        scope.launch {
                            val ok = AdbRepository.pingHook(context)
                            refreshAll(withPing = false)
                            showTip(if (ok) "system_server API 102 Hook 实时心跳正常" else "未收到 Hook 响应，请在 LSPosed 启用 ADB Tool 并重启")
                        }
                    },
                    onCopy = ::copyText,
                )
                1 -> AutomationTab(
                    contentPadding = innerPadding,
                    config = config,
                    liveState = liveState,
                    onUpdateConfig = ::updateConfig,
                    onCopy = ::copyText,
                    onShowTip = ::showTip,
                    onAfterTestBroadcast = { refreshAll(withPing = false) },
                )
                else -> LogsTab(
                    contentPadding = innerPadding,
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
    }
}
