package top.cbug.adbx.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
import io.github.suqi8.coui.kmp.blur.ViewBlurStyle
import io.github.suqi8.coui.kmp.blur.couiViewBlur
import io.github.suqi8.coui.kmp.blur.layerBackdrop
import io.github.suqi8.coui.kmp.blur.rememberLayerBackdrop
import io.github.suqi8.coui.kmp.effect.LocalMaterialBackdrop
import io.github.suqi8.coui.kmp.effect.MaterialBackdropProvider
import io.github.suqi8.coui.kmp.effect.MaterialBackdropSpec
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Link
import io.github.suqi8.coui.kmp.icon.extended.More
import io.github.suqi8.coui.kmp.icon.extended.Notes
import io.github.suqi8.coui.kmp.icon.extended.NotesFill
import io.github.suqi8.coui.kmp.icon.extended.Tune
import io.github.suqi8.coui.kmp.shader.isRuntimeShaderSupported
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
        // ① 解决场景：此前任意 Settings.Global 键变化都会无差别触发 inspectLiveState()（含 su -c ss -tlnp），
        //    单次状态变更写 3 个键会并发 fork 多次 Root 进程。
        // ② 分流边界：仅日志键变更时只读 recentEvents（零子进程）；仅配置键变更时同步配置；
        //    其余状态键（adb_wifi_enabled / hook_state）经 150ms 防抖合并后刷新。
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                when (uri) {
                    eventsUri -> {
                        liveState = liveState.copy(recentEvents = AdbRepository.readEvents(context))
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

    val pageColor = COUITheme.colorScheme.backgroundWithCard
    // ① 解决的真实场景与版本边界：本工程 minSdk=30，而 coui-blur 的 RuntimeShader 毛玻璃仅在
    //    Android 13 (API 33+) 可用；FloatingNavigationBar 一旦读到非空的 LocalMaterialBackdrop
    //    就会把自身底色置为 Transparent 交由 backdrop 绘制。
    // ② 防御边界：仅在 isRuntimeShaderSupported() 为 true 时才创建 LayerBackdrop（使用默认单次录制
    //    onDraw + backgroundColor 铺底，避免每帧双倍绘制并防止透明边缘色块）并注入 LocalMaterialBackdrop；
    //    API 30~32 完全跳过 coui-blur 类加载与离屏图层录制，LocalMaterialBackdrop 保持 null，
    //    自动触发 FloatingNavigationBar 内置兜底逻辑回退为不透明 ?couiColorBar。
    val blurSupported = remember { isRuntimeShaderSupported() }
    val pageBackdrop = if (blurSupported) {
        rememberLayerBackdrop(backgroundColor = pageColor)
    } else {
        null
    }
    val bottomBarBackdropProvider = remember(pageBackdrop) {
        pageBackdrop?.let { backdrop ->
            object : MaterialBackdropProvider {
                override fun materialBackdrop(spec: MaterialBackdropSpec, shape: Shape): Modifier =
                    Modifier.couiViewBlur(
                        backdrop = backdrop,
                        style = spec.toViewBlurStyle(),
                        shape = shape,
                    )

                override fun animatedMaterialBackdrop(spec: () -> MaterialBackdropSpec, shape: Shape): Modifier =
                    Modifier.couiViewBlur(
                        backdrop = backdrop,
                        style = { spec().toViewBlurStyle() },
                        shape = shape,
                    )
            }
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = pageColor,
        topBar = {
            TopAppBar(
                title = TAB_TITLES[selectedTab],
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
                actions = {
                    IconButton(
                        onClick = {
                            refreshAll(withPing = true, forceRootProbe = true)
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
            // 录制层（content 上的 layerBackdrop）与采样方（bottomBar）严格分离为兄弟节点，避免自采样闪烁。
            // FloatingNavigationBarScrim 置于正文之上、胶囊之下，为手势导航区提供 COUI 17 底部渐变淡出。
            CompositionLocalProvider(LocalMaterialBackdrop provides bottomBarBackdropProvider) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    FloatingNavigationBarScrim(
                        modifier = Modifier.align(Alignment.BottomCenter),
                        color = pageColor,
                    )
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
            }
        },
        snackbarHost = {
            SnackbarHost(state = snackbarHostState)
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop) else Modifier),
        ) {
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

private fun MaterialBackdropSpec.toViewBlurStyle(): ViewBlurStyle = ViewBlurStyle(
    blurRadiusPx = blurRadiusPx,
    layer1 = layer1,
    mode1 = mode1,
    layer2 = layer2,
    mode2 = mode2,
)
