package com.adbtool.xposed

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArrayList
import com.adbtool.BuildConfig
import com.adbtool.core.AdbxConfig
import com.adbtool.core.AdbxContract
import com.adbtool.core.BootId
import com.adbtool.core.ClosePolicy
import com.adbtool.core.GuardEvent
import com.adbtool.core.HookStateSnapshot
import com.adbtool.core.KeepAlivePolicy
import com.adbtool.core.PairedAdbDevice

/**
 * ADB Tool 系统级模块入口（基于 Modern Xposed API 102，运行在 system_server 内）。
 *
 * 核心能力：
 * 1. 选择性热重载（onHotReloading / onHotReloaded）：
 *    比对 BuildConfig.HOOK_FINGERPRINT 与新安装 APK 的 meta-data 指纹，
 *    仅在 xposed/、core/ 或 META-INF/xposed/ 发生变化时才热重载，改 UI 重装自动跳过，
 *    彻底避免 system_server 匿名 Dex 内存累积；热重载时原子替换活跃 Hook 并卸载废弃句柄。
 * 2. 双层无线调试防关闭与 Doze 安全延迟关闭：
 *    - AdbDebuggingManager$AdbDebuggingHandler$1.onReceive：处理锁屏 Wi-Fi 休眠断连与 BSSID 漫游；
 *    - SettingsProvider.mutateGlobalSetting：拦截系统内全部写入 adb_wifi_enabled=0 的来源；
 *    - AlarmManager.ELAPSED_REALTIME_WAKEUP：锁屏后精准延迟关闭，亮屏取消。
 * 3. 零后台自动化广播控制：
 *    - 在 system_server 原生注册外部广播接收器，MacroDroid 发给包名 `android`（或留空）即可
 *      在 ADB Tool 未启动/被 ColorOS 冻结时 <1ms 完成开关；
 *    - 同时注册 signature 权限保护的内部广播接收器，供 ADB Tool 界面零 Root 同步配置与控制。
 */
@SuppressLint("PrivateApi")
class AdbxXposedModule : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        synchronized(LOCK) {
            sModuleInstance = this
            sProcessName = param.processName
            sIsSystemServer = param.isSystemServer
        }
        logInfo("Modern API ${safeApiVersion()} loaded in ${param.processName} (isSystemServer=${param.isSystemServer})")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        synchronized(LOCK) {
            sModuleInstance = this
            sIsSystemServer = true
            initAndInstall(
                systemCl = param.classLoader,
                settingsCl = null,
                isHotReload = false,
            )
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg = param.packageName
        synchronized(LOCK) {
            sModuleInstance = this
            when (pkg) {
                "android", "system" -> {
                    sIsSystemServer = true
                    initAndInstall(
                        systemCl = param.classLoader,
                        settingsCl = null,
                        isHotReload = false,
                    )
                }
                "com.android.providers.settings" -> {
                    sIsSystemServer = true
                    sSettingsClassLoader = param.classLoader
                    installSettingsProviderHooks(param.classLoader)
                }
            }
        }
    }

    /**
     * 热重载准备阶段（运行在旧代实例中）。
     *
     * ① 解决场景：开启 autoHotReload=true 后，每次覆盖安装都会把新 APK Dex 映射进 system_server。
     * ② 判定边界：读取刚安装完成 APK 的 `com.adbtool.hook_fingerprint`，与当前运行代
     *    `BuildConfig.HOOK_FINGERPRINT` 比对。若一致说明本次仅改了 UI/资源，直接返回 false 跳过。
     * ③ 兜底策略：若读取指纹异常或不一致，放行热重载：先安全停止旧线程与旧监听器，
     *    再将跨 ClassLoader 安全的纯标准类型状态快照交由框架传递给新代。
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        synchronized(LOCK) {
            if (!isInSystemServerProcess()) {
                logInfo("skip hot reload in non-system process: $sProcessName")
                return false
            }

            val installedFp = readInstalledHookFingerprint()
            if (!KeepAlivePolicy.shouldHotReloadForFingerprint(HOOK_FINGERPRINT, installedFp)) {
                logInfo("跳过热重载：系统 Hook 指纹未变更 (fp=$HOOK_FINGERPRINT)")
                recordEvent(
                    action = GuardEvent.ACTION_HOT_RELOAD_SKIPPED,
                    caller = "system_server",
                    detail = "仅 UI/资源更新，跳过热重载 (fp=$HOOK_FINGERPRINT)",
                )
                return false
            }

            logInfo("开始热重载：$HOOK_FINGERPRINT -> $installedFp (count=$sHotReloadCount)")
            stopActiveResourcesForHotReload()

            val state = HashMap<String, Any?>()
            val wirelessOnNow = sSystemContext?.let { isWirelessAdbEnabled(it) } ?: false
            state[STATE_CONTEXT] = sSystemContext
            state[STATE_SYSTEM_CL] = sSystemClassLoader
            state[STATE_SETTINGS_CL] = sSettingsClassLoader
            state[STATE_ADB_SERVICE] = sAdbServiceInstance
            state[STATE_HOT_RELOAD_COUNT] = sHotReloadCount
            state[STATE_LIVE_TLS_PORT] = KeepAlivePolicy.normalizeTlsPort(
                port = sStateSnapshot.liveTlsPort,
                wirelessEnabled = wirelessOnNow,
            )
            state[STATE_DEADLINE_ELAPSED] = sScreenOffDeadlineElapsedMs ?: 0L
            state[STATE_DEADLINE_EPOCH] = sStateSnapshot.screenOffDeadlineEpochMs
            state[STATE_CONFIG_B64] = sCurrentConfig.encode()
            state[STATE_EVENTS_B64] = GuardEvent.encodeList(sEventBuffer.toList())
            param.setSavedInstanceState(state)

            clearInMemoryStateForHotReload()
            return true
        }
    }

    /**
     * 热重载完成阶段（运行在新代实例中）。
     * 恢复上一代运行上下文与定时截止状态，原子重挂全部 Hook 并清理废弃旧句柄。
     */
    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        synchronized(LOCK) {
            sModuleInstance = this
            sProcessName = param.processName
            sIsSystemServer = param.isSystemServer

            restoreStateFromHotReload(param.savedInstanceState)
            sHotReloadCount += 1
            // 热重载发生时 system_server 早已完成启动，系统 Provider 与 Binder 服务均可安全访问
            sSystemProvidersReady = true

            val resolvedSystemCl = resolveClassLoader(
                oldHandles = param.oldHookHandles,
                targetPrefix = "com.android.server.adb.",
                fallback = sSystemClassLoader,
            )
            val resolvedSettingsCl = resolveClassLoader(
                oldHandles = param.oldHookHandles,
                targetPrefix = "com.android.providers.settings.",
                fallback = sSettingsClassLoader,
            )

            sInstalled = false
            sSettingsHooked = false
            sMountedHookIds.clear()

            initAndInstall(
                systemCl = resolvedSystemCl,
                settingsCl = resolvedSettingsCl,
                isHotReload = true,
            )

            val unhooked = unhookStaleHandles(param.oldHookHandles, sMountedHookIds)
            val unhookNote = if (unhooked.isEmpty()) "" else "，卸载残留=${unhooked.size}"
            recordEvent(
                action = GuardEvent.ACTION_HOT_RELOADED,
                caller = "system_server",
                detail = "API ${safeApiVersion()} 热重载完成（第${sHotReloadCount}次，fp=$HOOK_FINGERPRINT$unhookNote）",
            )
            logInfo("Hot reload #$sHotReloadCount done (fp=$HOOK_FINGERPRINT, unhooked=$unhooked)")
        }
    }

    private fun initAndInstall(
        systemCl: ClassLoader?,
        settingsCl: ClassLoader?,
        isHotReload: Boolean,
    ) {
        if (!sInstalled) {
            sInstalled = true
            startModuleWorkerThread(isHotReload)
        }

        if (systemCl != null) {
            sSystemClassLoader = systemCl
            installAndroidHooks(systemCl)
            if (settingsCl == null) {
                installSettingsProviderHooks(systemCl)
            }
        }
        if (settingsCl != null) {
            sSettingsClassLoader = settingsCl
            installSettingsProviderHooks(settingsCl)
        }
    }

    private fun startModuleWorkerThread(isHotReload: Boolean) {
        if (sHandlerThread?.isAlive == true && sHandler != null) return
        val thread = HandlerThread("ADBToolGuard")
        // system_server 默认未捕获异常会直接触发整机软重启，模块专用线程必须吞掉异常只降级保活
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
            runCatching { Log.e(AdbxContract.TAG, "ADBToolGuard thread uncaught exception", e) }
        }
        thread.start()
        sHandlerThread = thread
        val handler = Handler(thread.looper)
        sHandler = handler
        val delayMs = if (isHotReload) 150L else 6_000L
        handler.postDelayed({ bindSystemContextWithRetry(attempt = 0) }, delayMs)
    }

    private fun installAndroidHooks(cl: ClassLoader) {
        // 1. AdbService.systemReady() / broadcastPortInfo(int) / setAdbEnabled(boolean, byte)
        val adbServiceClass = findClassOrNull("com.android.server.adb.AdbService", cl)
        if (adbServiceClass != null) {
            findDeclaredMethod(adbServiceClass, "systemReady")?.let { method ->
                runCatching {
                    hook(method)
                        .setId(HOOK_ID_ADB_SYSTEM_READY)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val ret = chain.proceed()
                            val svc = chain.thisObject
                            sAdbServiceInstance = svc
                            sSystemProvidersReady = true
                            val ctx = runCatching { getFieldValue(svc, "mContext") as? Context }.getOrNull()
                            if (ctx != null) {
                                sHandler?.post { bindSystemContext(ctx) }
                            }
                            updateState { it.copy(adbServiceHooked = true) }
                            recordEvent(
                                action = GuardEvent.ACTION_HOOK_READY,
                                caller = "system_server",
                                detail = "AdbService.systemReady 已挂载 (API ${safeApiVersion()})",
                            )
                            ret
                        }
                    sMountedHookIds.add(HOOK_ID_ADB_SYSTEM_READY)
                    updateState { it.copy(adbServiceHooked = true) }
                }.onFailure { logErr("Hook AdbService.systemReady failed", it) }
            }

            findDeclaredMethod(adbServiceClass, "broadcastPortInfo", Int::class.javaPrimitiveType!!)?.let { method ->
                runCatching {
                    hook(method)
                        .setId(HOOK_ID_ADB_PORT_INFO)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val ret = chain.proceed()
                            chain.thisObject?.let { sAdbServiceInstance = it }
                            val port = (chain.args.getOrNull(0) as? Int) ?: 0
                            val normalized = KeepAlivePolicy.normalizeTlsPort(
                                port = port,
                                wirelessEnabled = port in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT,
                            )
                            if (normalized > 0) {
                                cancelTlsPortFollowUp()
                            }
                            if (sStateSnapshot.liveTlsPort != normalized) {
                                updateState { it.copy(liveTlsPort = normalized) }
                            }
                            ret
                        }
                    sMountedHookIds.add(HOOK_ID_ADB_PORT_INFO)
                }.onFailure { logErr("Hook AdbService.broadcastPortInfo failed", it) }
            }

            // ① 解决场景：AOSP AdbService.setAdbEnabled(false, ADB_TRANSPORT_WIFI) 仅重置内部
            //    mConnectionPort=-1 并取消 AdbConnectionPortPoller，不会回调 broadcastPortInfo(-1)，
            //    导致关闭无线调试后快照中残留上次旧端口，用户短时间内重开时 UI 立刻闪现旧端口。
            // ② 保护边界：仅处理 transportType == ADB_TRANSPORT_WIFI(1)，绝不干扰 USB ADB(0)。
            // ③ 兜底补偿：关闭时强制把 liveTlsPort 清零；开启时先清零再启动有限次轻量异步跟进探测，
            //    若 broadcastPortInfo 未触发或延迟到达也能尽快同步新端口，拿到后即停。
            findDeclaredMethod(
                adbServiceClass,
                "setAdbEnabled",
                Boolean::class.javaPrimitiveType!!,
                Byte::class.javaPrimitiveType!!,
            )?.let { method ->
                runCatching {
                    hook(method)
                        .setId(HOOK_ID_ADB_SET_ENABLED)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val svc = chain.thisObject
                            svc?.let { sAdbServiceInstance = it }
                            val enable = (chain.args.getOrNull(0) as? Boolean) ?: false
                            val transport = (chain.args.getOrNull(1) as? Byte) ?: -1
                            val prevWifiEnabled = if (transport == ADB_TRANSPORT_WIFI && svc != null) {
                                runCatching { getFieldValue(svc, "mIsAdbWifiEnabled") as? Boolean }.getOrNull()
                            } else {
                                null
                            }
                            val ret = chain.proceed()
                            if (transport == ADB_TRANSPORT_WIFI) {
                                if (!enable) {
                                    cancelTlsPortFollowUp()
                                    clearLiveTlsPortIfNeeded()
                                    sHandler?.postDelayed({ refreshPairedDevicesNow(forceDisconnected = true) }, 250L)
                                } else if (prevWifiEnabled != true) {
                                    clearLiveTlsPortIfNeeded()
                                    scheduleTlsPortFollowUp(attempt = 0)
                                    sHandler?.postDelayed({ refreshPairedDevicesNow() }, 400L)
                                }
                            }
                            ret
                        }
                    sMountedHookIds.add(HOOK_ID_ADB_SET_ENABLED)
                }.onFailure { logErr("Hook AdbService.setAdbEnabled failed", it) }
            }
        }

        // 2. AdbDebuggingManager$AdbDebuggingHandler.sendPairedDevicesToUI(Map)
        // ① 解决场景：ColorOS 15 系统无线调试页的 showDebuggingPreferences() 在首次进入时因列表尚未填充
        //    而把 mPairedDevicesCategory 设为不可见，且 updatePairedDevicePreferences() 未重新显示，导致
        //    系统页经常看不到已配对设备；通过 Hook sendPairedDevicesToUI(Map) 将每次配对/连接/断开/取消配对
        //    后的真实设备列表实时同步至 ADB Tool。
        // ② 保护边界：仅在原方法成功返回后以异步消息同步快照，绝不阻塞系统 Handler 或影响系统设置广播。
        val adbHandlerClass = findClassOrNull(
            "com.android.server.adb.AdbDebuggingManager\$AdbDebuggingHandler",
            cl,
        )
        if (adbHandlerClass != null) {
            findDeclaredMethod(adbHandlerClass, "sendPairedDevicesToUI", Map::class.java)?.let { method ->
                runCatching {
                    hook(method)
                        .setId(HOOK_ID_PAIRED_DEVICES_UI)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val ret = chain.proceed()
                            val rawMap = chain.args.getOrNull(0) as? Map<*, *>
                            if (rawMap != null) {
                                val devices = extractPairedDevicesFromMap(rawMap)
                                sHandler?.post { publishPairedDevices(devices) }
                            }
                            ret
                        }
                    sMountedHookIds.add(HOOK_ID_PAIRED_DEVICES_UI)
                }.onFailure { logErr("Hook AdbDebuggingHandler.sendPairedDevicesToUI failed", it) }
            }
        }

        // 3. AdbDebuggingManager$AdbDebuggingHandler$1.onReceive(Context, Intent)
        val wifiReceiverClass = findClassOrNull(
            "com.android.server.adb.AdbDebuggingManager\$AdbDebuggingHandler\$1",
            cl,
        )
        if (wifiReceiverClass != null) {
            findDeclaredMethod(
                wifiReceiverClass,
                "onReceive",
                Context::class.java,
                Intent::class.java,
            )?.let { method ->
                runCatching {
                    hook(method)
                        .setId(HOOK_ID_WIFI_RECEIVER)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            if (shouldInterceptAdbWifiReceiver(chain.thisObject, chain.args)) {
                                return@intercept null
                            }
                            chain.proceed()
                        }
                    sMountedHookIds.add(HOOK_ID_WIFI_RECEIVER)
                    updateState { it.copy(wifiReceiverHooked = true) }
                }.onFailure { logErr("Hook AdbDebuggingHandler$1.onReceive failed", it) }
            }
        }
    }

    /**
     * Hook SettingsProvider.mutateGlobalSetting(...) 的全部重载。
     * 拦截系统与 OEM 省电安全服务对 Settings.Global.adb_wifi_enabled 的写 0 操作。
     */
    private fun installSettingsProviderHooks(cl: ClassLoader) {
        if (sSettingsHooked) return
        val providerClass = findClassOrNull("com.android.providers.settings.SettingsProvider", cl) ?: return
        val methods = providerClass.declaredMethods.filter { it.name == "mutateGlobalSetting" }
        if (methods.isEmpty()) return

        var hookedCount = 0
        for (method in methods) {
            val hookId = "${HOOK_ID_SETTINGS_MUTATE_PREFIX}${method.parameterCount}"
            runCatching {
                hook(method)
                    .setId(hookId)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (shouldInterceptGlobalSettingWrite(chain.thisObject, chain.args)) {
                            return@intercept false
                        }
                        chain.proceed()
                    }
                sMountedHookIds.add(hookId)
                hookedCount += 1
            }.onFailure { logErr("Hook $hookId failed", it) }
        }
        if (hookedCount > 0) {
            sSettingsHooked = true
            sSettingsClassLoader = cl
            updateState { it.copy(settingsProviderHooked = true) }
            logInfo("Hooked SettingsProvider.mutateGlobalSetting ($hookedCount overloads)")
        }
    }

    /**
     * 评估 AdbDebuggingManager$AdbDebuggingHandler$1.onReceive 是否需要拦截。
     * 返回 true 表示直接跳过原 onReceive（防止关闭无线调试）。
     */
    private fun shouldInterceptAdbWifiReceiver(receiverObj: Any?, args: List<Any?>): Boolean {
        val ctx = (args.getOrNull(0) as? Context) ?: sSystemContext ?: return false
        val intent = (args.getOrNull(1) as? Intent) ?: return false
        if (sSystemContext == null) sHandler?.post { bindSystemContext(ctx) }

        if (!isWirelessAdbEnabled(ctx)) return false
        val cfg = sCurrentConfig
        if (!cfg.guardEnabled) return false

        val action = intent.action ?: return false
        val screenOn = isScreenInteractive(ctx)
        val decision = KeepAlivePolicy.evaluateDisable(
            config = cfg,
            req = KeepAlivePolicy.DisableRequest(
                callerPackage = "android",
                callingUid = 1000,
                isScreenInteractive = screenOn,
                internalBypass = false,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                screenOffDeadlineElapsedMs = sScreenOffDeadlineElapsedMs,
                sourceReason = "AdbDebuggingManager:$action",
            ),
        )
        if (decision != KeepAlivePolicy.DisableDecision.BLOCK_KEEP_ALIVE) {
            return false
        }

        if (action == WifiManager.WIFI_STATE_CHANGED_ACTION) {
            val wifiState = intent.getIntExtra(
                WifiManager.EXTRA_WIFI_STATE,
                WifiManager.WIFI_STATE_DISABLED,
            )
            if (wifiState == WifiManager.WIFI_STATE_DISABLED) {
                if (screenOn && cfg.allowManualCloseWhenScreenOn) return false
                recordEvent(
                    action = GuardEvent.ACTION_BLOCKED,
                    caller = "AdbDebuggingManager",
                    detail = "拦截 Wi-Fi 关闭触发的无线调试关闭",
                )
                return true
            }
            return false
        }

        if (action == WifiManager.NETWORK_STATE_CHANGED_ACTION) {
            @Suppress("DEPRECATION")
            val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
            @Suppress("DEPRECATION")
            val connected = netInfo != null && netInfo.isConnected
            if (!connected) {
                recordEvent(
                    action = GuardEvent.ACTION_BLOCKED,
                    caller = "AdbDebuggingManager",
                    detail = "拦截 Wi-Fi 休眠/断连触发的无线调试关闭",
                )
                return true
            }

            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val wifiInfo = wm?.connectionInfo
            val newBssid = wifiInfo?.bssid
            if (wifiInfo == null || wifiInfo.networkId == -1 || newBssid.isNullOrBlank()) {
                recordEvent(
                    action = GuardEvent.ACTION_BLOCKED,
                    caller = "AdbDebuggingManager",
                    detail = "拦截 Wi-Fi BSSID 暂时为空引发的无线调试关闭",
                )
                return true
            }

            // ① 解决场景：刚开启无线调试时 AdbDebuggingManager 注册监听会立刻收到粘性 Wi-Fi 广播，
            //    或日常网络状态广播中 BSSID 根本未发生变化；旧逻辑在 oldBssid == newBssid 时返回 false，
            //    导致误报“拦截 Wi-Fi BSSID 变化”并吞掉系统正常广播、同时反复触发 Settings.Global 写入。
            // ② 判断边界：先读取 mAdbConnectionInfo.mBssid 并交由 KeepAlivePolicy.evaluateBssidTransition
            //    判定；仅当 oldBssid 非空且确实不等于 newBssid 时才走漫游同步或拦截。
            // ③ 兜底补偿：若反射读取 connInfo 失败无法判断旧 BSSID，放行原广播以免误杀正常连接；
            //    若确认漫游但写回 mBssid 失败，则回退为拦截以保护无线调试不掉线。
            if (receiverObj == null) return false
            val oldBssid = readAdbConnectionBssid(receiverObj)
            return when (KeepAlivePolicy.evaluateBssidTransition(oldBssid, newBssid, cfg.allowBssidRoam)) {
                KeepAlivePolicy.BssidTransitionAction.PASS_THROUGH -> false
                KeepAlivePolicy.BssidTransitionAction.UPDATE_AND_ALLOW -> {
                    if (tryUpdateAdbConnectionBssid(receiverObj, newBssid)) {
                        recordEvent(
                            action = GuardEvent.ACTION_ROAM_KEPT,
                            caller = "AdbDebuggingManager",
                            detail = "Wi-Fi BSSID 漫游至 $newBssid，已同步保持不断连",
                        )
                        false
                    } else {
                        recordEvent(
                            action = GuardEvent.ACTION_BLOCKED,
                            caller = "AdbDebuggingManager",
                            detail = "拦截 Wi-Fi BSSID 变化触发的无线调试关闭",
                        )
                        true
                    }
                }
                KeepAlivePolicy.BssidTransitionAction.BLOCK_CHANGE -> {
                    recordEvent(
                        action = GuardEvent.ACTION_BLOCKED,
                        caller = "AdbDebuggingManager",
                        detail = "拦截 Wi-Fi BSSID 变化触发的无线调试关闭",
                    )
                    true
                }
            }
        }
        return false
    }

    /**
     * 评估 SettingsProvider.mutateGlobalSetting 写入是否需要拦截。
     * 返回 true 表示直接返回 false 阻断写入。
     */
    private fun shouldInterceptGlobalSettingWrite(providerObj: Any?, args: List<Any?>): Boolean {
        val name = args.getOrNull(0) as? String ?: return false
        if (name != "adb_wifi_enabled") return false

        val providerCtx = runCatching {
            providerObj?.javaClass?.getMethod("getContext")?.invoke(providerObj) as? Context
        }.getOrNull()
        val ctx = providerCtx ?: sSystemContext
        if (ctx != null && sSystemContext == null) {
            sHandler?.post { bindSystemContext(ctx) }
        }

        val value = args.getOrNull(1) as? String
        val isDisabling = value == "0" || value == null
        val callingUid = Binder.getCallingUid()
        val callerPkg = resolveCallerPackage(providerObj, ctx, callingUid)
        val screenOn = ctx?.let { isScreenInteractive(it) } ?: true

        if (!isDisabling) {
            if (value == "1" && ctx != null) {
                val preserveTimer = sPreserveTimerOnBypass.get() == true
                if (!preserveTimer) {
                    sBounceCanceledByUser = false
                }
                sHandler?.post {
                    if (!screenOn && (!preserveTimer || sScreenOffDeadlineElapsedMs == null)) {
                        armScreenOffTimerIfNeeded(ctx, reason = "锁屏下开启无线调试")
                    }
                    // 若开启瞬间快照里还是 0 或来自外部设置页开启，安排轻量端口跟进（不阻塞 mutateGlobalSetting）
                    if (sStateSnapshot.liveTlsPort == 0) {
                        scheduleTlsPortFollowUp(attempt = 0)
                    }
                }
            }
            return false
        }

        val bypass = sInternalBypass.get() == true
        val preserveTimer = bypass && sPreserveTimerOnBypass.get() == true
        val decision = KeepAlivePolicy.evaluateDisable(
            config = sCurrentConfig,
            req = KeepAlivePolicy.DisableRequest(
                callerPackage = callerPkg,
                callingUid = callingUid,
                isScreenInteractive = screenOn,
                internalBypass = bypass,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                screenOffDeadlineElapsedMs = sScreenOffDeadlineElapsedMs,
                sourceReason = "SettingsProvider.mutateGlobalSetting",
            ),
        )

        if (decision == KeepAlivePolicy.DisableDecision.BLOCK_KEEP_ALIVE) {
            recordEvent(
                action = GuardEvent.ACTION_BLOCKED,
                caller = formatCaller(callerPkg, callingUid),
                detail = "拦截写入 adb_wifi_enabled=$value",
            )
            return true
        }

        if (ctx != null) {
            sHandler?.post {
                if (!preserveTimer) {
                    // 真实关闭（手动/广播/倒计时到期）必须立刻中止任何挂起的软重开任务，绝不复活用户关掉的开关
                    cancelPendingWifiBounce(canceledByUser = true)
                    cancelScreenOffTimer(ctx, logIfCanceled = false)
                }
                cancelTlsPortFollowUp()
                clearLiveTlsPortIfNeeded()
            }
        }
        if (!bypass) {
            recordEvent(
                action = GuardEvent.ACTION_ALLOWED,
                caller = formatCaller(callerPkg, callingUid),
                detail = "放行关闭无线调试（亮屏手动或已超截止期）",
            )
        }
        return false
    }

    /**
     * 延迟重试绑定系统上下文，规避开机早期 system_server 尚未完成核心服务注册时的抢跑 NPE。
     *
     * ① 解决场景：模块在 onSystemServerStarting 阶段启动后台线程，6 秒后 ActivityManager /
     *    ContentService / SettingsProvider 在部分设备（如 RMX3800 热重启）上仍未安装完毕，
     *    旧实现直接调用 registerReceiver / Settings.Global 会连续抛 5 次 NPE + 1 次 IllegalStateException。
     * ② 保护边界：先无副作用探测 ServiceManager("activity")、"content" 与 Settings.Global 可读性，
     *    未就绪则静默延后重试，最多重试 MAX_INIT_RETRY 次（约 45 秒）。
     * ③ 兜底补偿：即便重试耗尽，AdbService.systemReady() 回调到达时也会直接触发 bindSystemContext()。
     */
    private fun bindSystemContextWithRetry(attempt: Int) {
        if (sReceiversRegistered) return
        val ctx = sSystemContext ?: acquireSystemContext()
        if (ctx == null || !isSystemServicesReady(ctx)) {
            if (attempt < MAX_INIT_RETRY) {
                sHandler?.postDelayed({ bindSystemContextWithRetry(attempt + 1) }, INIT_RETRY_DELAY_MS)
            }
            return
        }
        sSystemProvidersReady = true
        bindSystemContext(ctx)
    }

    private fun bindSystemContext(ctx: Context) {
        synchronized(LOCK) {
            val appCtx = ctx.applicationContext ?: ctx
            sSystemContext = appCtx
            if (sReceiversRegistered) return
            if (!sSystemProvidersReady && !isSystemServicesReady(appCtx)) {
                sHandler?.postDelayed({ bindSystemContextWithRetry(attempt = 0) }, INIT_RETRY_DELAY_MS)
                return
            }
            sSystemProvidersReady = true

            reloadConfig(appCtx)
            loadExistingEvents(appCtx)

            // 1. 监听 Settings.Global.adbx_v2_config 变更
            if (sConfigObserver == null) {
                runCatching {
                    val obs = object : ContentObserver(sHandler) {
                        override fun onChange(selfChange: Boolean) {
                            reloadConfig(appCtx)
                            reconcileTimerAfterConfigChange(appCtx)
                        }
                    }
                    appCtx.contentResolver.registerContentObserver(
                        Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_CONFIG),
                        false,
                        obs,
                    )
                    sConfigObserver = obs
                }.onFailure { logErr("registerContentObserver failed", it) }
            }

            // 2. 内部签名权限广播接收器（仅同签名 ADB Tool 可发，免 Root 保存配置、心跳与清日志）
            if (sInternalReceiver == null) {
                runCatching {
                    val internalFilter = IntentFilter().apply {
                        addAction(AdbxContract.ACTION_INTERNAL_PING)
                        addAction(AdbxContract.ACTION_INTERNAL_SAVE_CONFIG)
                        addAction(AdbxContract.ACTION_INTERNAL_SET_WIRELESS)
                        addAction(AdbxContract.ACTION_INTERNAL_CLEAR_LOGS)
                        addAction(AdbxContract.ACTION_INTERNAL_RELOAD_CONFIG)
                        addAction(AdbxContract.ACTION_INTERNAL_UNPAIR_DEVICE)
                        addAction(AdbxContract.ACTION_INTERNAL_OPEN_WIRELESS_SETTINGS)
                    }
                    val rcv = createInternalReceiver()
                    registerReceiverCompat(
                        ctx = appCtx,
                        receiver = rcv,
                        filter = internalFilter,
                        permission = AdbxContract.PERMISSION_INTERNAL_CMD,
                    )
                    sInternalReceiver = rcv
                }.onFailure { logErr("register internalReceiver failed", it) }
            }

            // 3. 系统生命周期广播（锁屏/亮屏 + 延迟关闭闹钟 + 独立 Wi-Fi 状态自愈监听）
            if (sLifecycleReceiver == null) {
                runCatching {
                    val lifecycleFilter = IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM)
                        // 独立监听 Wi-Fi 状态，避免开机早期 AdbDebuggingManager 未注册接收器时漏掉 Wi-Fi 就绪/漫游
                        addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                    }
                    val rcv = createLifecycleReceiver()
                    registerReceiverCompat(
                        ctx = appCtx,
                        receiver = rcv,
                        filter = lifecycleFilter,
                        permission = null,
                    )
                    sLifecycleReceiver = rcv
                }.onFailure { logErr("register lifecycleReceiver failed", it) }
            }

            // 4. 对外自动化广播接收器（MacroDroid / Tasker 发给 `android` 或留空包名，零后台直达 system_server）
            if (sExternalReceiver == null) {
                runCatching {
                    val extFilter = IntentFilter().apply {
                        addAction(AdbxContract.ACTION_ENABLE_WIRELESS_ADB)
                        addAction(AdbxContract.ACTION_DISABLE_WIRELESS_ADB)
                        addAction(AdbxContract.ACTION_TOGGLE_WIRELESS_ADB)
                        addAction(AdbxContract.ACTION_SET_WIRELESS_ADB)
                        addAction(AdbxContract.ACTION_SET_KEEP_ALIVE)
                    }
                    val rcv = createExternalAutomationReceiver()
                    registerReceiverCompat(
                        ctx = appCtx,
                        receiver = rcv,
                        filter = extFilter,
                        permission = null,
                    )
                    sExternalReceiver = rcv
                }.onFailure { logErr("register externalReceiver failed", it) }
            }

            val allRegistered = sInternalReceiver != null &&
                sLifecycleReceiver != null &&
                sExternalReceiver != null
            if (allRegistered) {
                sReceiversRegistered = true
                val wirelessOn = isWirelessAdbEnabled(appCtx)
                val livePort = if (wirelessOn) {
                    KeepAlivePolicy.normalizeTlsPort(
                        port = queryLiveTlsPortFromAdbService(allowSysPropFallback = true),
                        wirelessEnabled = true,
                    )
                } else {
                    0
                }
                updateState(immediate = true) {
                    it.copy(
                        broadcastReceiverRegistered = true,
                        liveTlsPort = livePort,
                    )
                }
                // 初始化 Wi-Fi 快照并做一次开机/热重载状态分裂自检，兜底错过首条 Wi-Fi 广播的场景
                sHandler?.postDelayed(
                    {
                        probeInitialWifiStateAndRecover(appCtx)
                        refreshPairedDevicesNow()
                    },
                    INITIAL_WIFI_PROBE_DELAY_MS,
                )
            } else {
                // 任一 Receiver 未成功注册时绝不置 sReceiversRegistered=true，稍后继续补齐
                sHandler?.postDelayed({ bindSystemContextWithRetry(attempt = 0) }, INIT_RETRY_DELAY_MS)
            }
        }
    }

    private fun createInternalReceiver(): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                AdbxContract.ACTION_INTERNAL_PING -> {
                    val nonce = intent.getStringExtra(AdbxContract.EXTRA_NONCE).orEmpty()
                    val wirelessOn = isWirelessAdbEnabled(context)
                    val queriedPort = if (wirelessOn) {
                        queryLiveTlsPortFromAdbService(allowSysPropFallback = true)
                            ?: sStateSnapshot.liveTlsPort
                    } else {
                        0
                    }
                    val normalizedPort = KeepAlivePolicy.normalizeTlsPort(queriedPort, wirelessOn)
                    refreshPairedDevicesNow(forceDisconnected = !wirelessOn)
                    updateState(immediate = true) {
                        it.copy(lastPingNonce = nonce, liveTlsPort = normalizedPort)
                    }
                }
                AdbxContract.ACTION_INTERNAL_SAVE_CONFIG -> {
                    val b64 = intent.getStringExtra(AdbxContract.EXTRA_CONFIG_B64) ?: return
                    val decoded = AdbxConfig.decode(b64).normalized()
                    sCurrentConfig = decoded
                    writeGlobalStringSafely(context, AdbxContract.GLOBAL_KEY_CONFIG, decoded.encode())
                    reconcileTimerAfterConfigChange(context)
                }
                AdbxContract.ACTION_INTERNAL_SET_WIRELESS -> {
                    val target = intent.getBooleanExtra(AdbxContract.EXTRA_ENABLED, false)
                    val source = intent.getStringExtra(AdbxContract.EXTRA_SOURCE).orEmpty().ifBlank { "adb_tool_ui" }
                    if (!target) {
                        cancelPendingWifiBounce(canceledByUser = true)
                        cancelScreenOffTimer(context, logIfCanceled = false)
                    } else {
                        sBounceCanceledByUser = false
                    }
                    setWirelessAdbWithBypass(context, enabled = target)
                    recordEvent(
                        GuardEvent.ACTION_BROADCAST_EXEC,
                        source,
                        if (target) "应用内开启无线调试" else "应用内关闭无线调试",
                    )
                }
                AdbxContract.ACTION_INTERNAL_RELOAD_CONFIG -> {
                    reloadConfig(context)
                    reconcileTimerAfterConfigChange(context)
                }
                AdbxContract.ACTION_INTERNAL_CLEAR_LOGS -> {
                    sEventBuffer.clear()
                    persistEvents(context, immediate = true)
                }
                AdbxContract.ACTION_INTERNAL_UNPAIR_DEVICE -> {
                    val fingerprint = intent.getStringExtra(AdbxContract.EXTRA_FINGERPRINT).orEmpty().trim()
                    if (fingerprint.isNotEmpty()) {
                        handleUnpairDevice(context, fingerprint)
                    }
                }
                AdbxContract.ACTION_INTERNAL_OPEN_WIRELESS_SETTINGS -> {
                    openSystemWirelessDebuggingSettings(context)
                }
            }
        }
    }

    private fun createLifecycleReceiver(): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (isWirelessAdbEnabled(context)) {
                        // 锁屏广播到达极短瞬间 PowerManager.isInteractive 可能尚未翻转，显式标记 screenOn=false
                        armScreenOffTimerIfNeeded(
                            ctx = context,
                            reason = "锁屏触发延迟关闭倒计时",
                            screenOnOverride = false,
                        )
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    cancelScreenOffTimer(context, logIfCanceled = true, screenOnOverride = true)
                }
                AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM -> {
                    handleDelayedCloseAlarm(context)
                }
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    handleWifiNetworkStateChanged(context, intent)
                }
            }
        }
    }

    private fun createExternalAutomationReceiver(): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            val source = intent.getStringExtra(AdbxContract.EXTRA_SOURCE).orEmpty().ifBlank { "ExternalBroadcast" }
            val token = intent.getStringExtra(AdbxContract.EXTRA_TOKEN)

            if (!KeepAlivePolicy.verifyBroadcastAccess(sCurrentConfig, token)) {
                recordEvent(
                    action = GuardEvent.ACTION_BROADCAST_DENIED,
                    caller = source,
                    detail = "拒绝外部广播 $action（已关闭外部广播或 Token 不匹配）",
                )
                return
            }

            when (action) {
                AdbxContract.ACTION_ENABLE_WIRELESS_ADB -> {
                    applyOptionalDelayOverride(context, intent)
                    handleExternalEnableRequest(context, intent, source, labelPrefix = "广播开启无线调试")
                }
                AdbxContract.ACTION_DISABLE_WIRELESS_ADB -> {
                    cancelPendingWifiBounce(canceledByUser = true)
                    cancelScreenOffTimer(context, logIfCanceled = false)
                    setWirelessAdbWithBypass(context, enabled = false)
                    recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播关闭无线调试")
                }
                AdbxContract.ACTION_TOGGLE_WIRELESS_ADB -> {
                    handleExternalToggleRequest(context, source)
                }
                AdbxContract.ACTION_SET_WIRELESS_ADB -> {
                    @Suppress("DEPRECATION")
                    val target = KeepAlivePolicy.parseFlexibleBoolean(intent.extras?.get(AdbxContract.EXTRA_ENABLED))
                    if (target == null) {
                        recordEvent(
                            GuardEvent.ACTION_BROADCAST_DENIED,
                            source,
                            "SET_WIRELESS_ADB 缺少有效 enabled 参数",
                        )
                        return
                    }
                    if (target) {
                        applyOptionalDelayOverride(context, intent)
                        handleExternalEnableRequest(context, intent, source, labelPrefix = "广播设置无线调试 = 开启")
                    } else {
                        cancelPendingWifiBounce(canceledByUser = true)
                        cancelScreenOffTimer(context, logIfCanceled = false)
                        setWirelessAdbWithBypass(context, enabled = false)
                        recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播设置无线调试 = 关闭")
                    }
                }
                AdbxContract.ACTION_SET_KEEP_ALIVE -> {
                    @Suppress("DEPRECATION")
                    val enabledOverride = KeepAlivePolicy.parseFlexibleBoolean(
                        intent.extras?.get(AdbxContract.EXTRA_ENABLED),
                    )
                    val delayMinutes = parseDelayExtra(intent)
                    var next = sCurrentConfig
                    if (enabledOverride != null) next = next.copy(guardEnabled = enabledOverride)
                    if (delayMinutes != null) {
                        next = if (delayMinutes <= 0) {
                            next.copy(closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
                        } else {
                            next.copy(
                                closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                                screenOffDelayMinutes = delayMinutes,
                            )
                        }
                    }
                    next = next.normalized()
                    sCurrentConfig = next
                    writeGlobalStringSafely(context, AdbxContract.GLOBAL_KEY_CONFIG, next.encode())
                    reconcileTimerAfterConfigChange(context)
                    val summary = when {
                        !next.guardEnabled -> "暂停锁屏保护"
                        next.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE -> "永不自动关闭"
                        else -> "锁屏 ${next.screenOffDelayMinutes} 分钟后关闭"
                    }
                    recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播更新策略：$summary")
                }
            }
        }
    }

    private fun reconcileTimerAfterConfigChange(ctx: Context) {
        if (!isScreenInteractive(ctx) && isWirelessAdbEnabled(ctx)) {
            armScreenOffTimerIfNeeded(ctx, reason = "配置热更新重算倒计时")
        } else if (!sCurrentConfig.guardEnabled ||
            sCurrentConfig.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF
        ) {
            cancelScreenOffTimer(ctx, logIfCanceled = false)
        }
    }

    private fun armScreenOffTimerIfNeeded(
        ctx: Context,
        reason: String,
        screenOnOverride: Boolean? = null,
    ) {
        val cfg = sCurrentConfig
        val nowElapsed = SystemClock.elapsedRealtime()
        val deadlineElapsed = KeepAlivePolicy.computeScreenOffDeadline(cfg, nowElapsed)
        if (deadlineElapsed == null) {
            cancelScreenOffTimer(ctx, logIfCanceled = false)
            return
        }
        sScreenOffDeadlineElapsedMs = deadlineElapsed
        val deltaMs = (deadlineElapsed - nowElapsed).coerceAtLeast(1_000L)
        val deadlineEpoch = System.currentTimeMillis() + deltaMs

        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(ctx)
        if (am != null && pi != null) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadlineElapsed, pi)
            }.onFailure {
                sHandler?.postDelayed({ handleDelayedCloseAlarm(ctx) }, deltaMs)
                logErr("AlarmManager fallback to Handler", it)
            }
        } else {
            sHandler?.postDelayed({ handleDelayedCloseAlarm(ctx) }, deltaMs)
        }

        updateState { it.copy(screenOffDeadlineEpochMs = deadlineEpoch) }
        recordEvent(
            action = GuardEvent.ACTION_TIMER_ARMED,
            caller = "system_server",
            detail = "$reason：${cfg.screenOffDelayMinutes} 分钟后自动关闭",
            screenOnOverride = screenOnOverride,
        )
    }

    private fun cancelScreenOffTimer(
        ctx: Context,
        logIfCanceled: Boolean,
        screenOnOverride: Boolean? = null,
    ) {
        val hadTimer = sScreenOffDeadlineElapsedMs != null
        sScreenOffDeadlineElapsedMs = null
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(ctx)
        if (am != null && pi != null) {
            runCatching { am.cancel(pi) }
        }
        if (sStateSnapshot.screenOffDeadlineEpochMs != 0L) {
            updateState { it.copy(screenOffDeadlineEpochMs = 0L) }
        }
        if (hadTimer && logIfCanceled) {
            recordEvent(
                action = GuardEvent.ACTION_TIMER_CANCELED,
                caller = "system_server",
                detail = "屏幕已点亮，取消锁屏自动关闭倒计时",
                screenOnOverride = screenOnOverride,
            )
        }
    }

    private fun handleDelayedCloseAlarm(ctx: Context) {
        val deadline = sScreenOffDeadlineElapsedMs ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed + 2_000L < deadline) return

        sScreenOffDeadlineElapsedMs = null
        updateState { it.copy(screenOffDeadlineEpochMs = 0L) }

        if (isScreenInteractive(ctx)) return
        if (!isWirelessAdbEnabled(ctx)) return
        if (!sCurrentConfig.guardEnabled || sCurrentConfig.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF) return

        cancelPendingWifiBounce(canceledByUser = true)
        setWirelessAdbWithBypass(ctx, enabled = false)
        recordEvent(
            action = GuardEvent.ACTION_DELAYED_CLOSE,
            caller = "system_server",
            detail = "锁屏延迟 ${sCurrentConfig.screenOffDelayMinutes} 分钟已到期，自动关闭无线调试",
        )
    }

    private fun applyOptionalDelayOverride(ctx: Context, intent: Intent) {
        val delayMinutes = parseDelayExtra(intent) ?: return
        val next = if (delayMinutes <= 0) {
            sCurrentConfig.copy(guardEnabled = true, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        } else {
            sCurrentConfig.copy(
                guardEnabled = true,
                closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                screenOffDelayMinutes = delayMinutes,
            )
        }.normalized()
        sCurrentConfig = next
        writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_CONFIG, next.encode())
    }

    private fun parseDelayExtra(intent: Intent): Int? {
        @Suppress("DEPRECATION")
        val raw = intent.extras?.get(AdbxContract.EXTRA_DELAY_MINUTES) ?: return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun setWirelessAdbWithBypass(
        ctx: Context,
        enabled: Boolean,
        preserveScreenOffTimer: Boolean = false,
    ) {
        val wasEnabled = isWirelessAdbEnabled(ctx)
        if (!enabled) {
            cancelTlsPortFollowUp()
            clearLiveTlsPortIfNeeded(immediate = true)
        } else if (!wasEnabled) {
            // 从关闭切到开启时立即清空可能残留的旧端口，避免 UI 在新端口上报前误显示上次端口
            clearLiveTlsPortIfNeeded(immediate = true)
        }
        sInternalBypass.set(true)
        if (preserveScreenOffTimer) sPreserveTimerOnBypass.set(true)
        try {
            Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", if (enabled) 1 else 0)
        } catch (t: Throwable) {
            logErr("setWirelessAdbWithBypass($enabled) failed", t)
        } finally {
            if (preserveScreenOffTimer) sPreserveTimerOnBypass.set(false)
            sInternalBypass.set(false)
        }
        if (enabled && !wasEnabled) {
            scheduleTlsPortFollowUp(attempt = 0)
        }
    }

    /**
     * 处理外部「开启无线调试」广播请求：
     * - 正在软重开窗口中：复用当前进行中的 0→350ms→1 流程，避免截断关机间隙；
     * - 开关原为关闭：先按安全边界补齐同 SSID 漫游 AP 信任，再直接开启；
     * - 开关原已开启：交由 [KeepAlivePolicy.shouldBounceOnEnableBroadcast] 基于实测状态判定，
     *   在显式要求 force_refresh=true、检测到状态分裂、当前无有效 TLS 端口、或实测当前无任何已连接客户端时
     *   执行 0→1 软重开刷新端口与 mDNS；若已有设备正常连接则保持不断连。
     */
    private fun handleExternalEnableRequest(
        ctx: Context,
        intent: Intent,
        source: String,
        labelPrefix: String,
    ) {
        if (sBounceInProgress) {
            sBounceCanceledByUser = false
            recordEvent(
                GuardEvent.ACTION_BROADCAST_EXEC,
                source,
                "$labelPrefix（正在软重开刷新，已复用当前流程）",
            )
            return
        }

        @Suppress("DEPRECATION")
        val forceRefresh = KeepAlivePolicy.parseFlexibleBoolean(
            intent.extras?.get(AdbxContract.EXTRA_FORCE_REFRESH),
        ) == true
        val wasEnabled = isWirelessAdbEnabled(ctx)
        val dmActive = if (wasEnabled) isAdbDebuggingManagerWifiActive() else null
        val livePort = if (wasEnabled) {
            KeepAlivePolicy.normalizeTlsPort(
                port = queryLiveTlsPortFromAdbService(allowSysPropFallback = false) ?: sStateSnapshot.liveTlsPort,
                wirelessEnabled = true,
            )
        } else {
            0
        }
        val hasConnectedClient = if (wasEnabled) {
            queryPairedDevicesFromAdbService()?.any { it.connected }
        } else {
            null
        }
        val shouldBounce = KeepAlivePolicy.shouldBounceOnEnableBroadcast(
            wasWirelessEnabled = wasEnabled,
            forceRefreshExtra = forceRefresh,
            debuggingManagerActive = dmActive,
            liveTlsPort = livePort,
            hasConnectedClient = hasConnectedClient,
        )
        if (!shouldBounce) {
            if (!wasEnabled) {
                sBounceCanceledByUser = false
                tryAutoTrustSameSsidIfNeeded(ctx)
                setWirelessAdbWithBypass(ctx, enabled = true)
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, labelPrefix)
            } else {
                recordEvent(
                    GuardEvent.ACTION_BROADCAST_EXEC,
                    source,
                    "$labelPrefix（已开启且有设备连接，保持现有连接）",
                )
            }
            return
        }

        val currSnap = queryCurrentWifiSnapshot(ctx)
        val prevSsid = sLastWifiSnapshot?.ssid.orEmpty()
        if (currSnap.connected && currSnap.bssid.isNotBlank()) {
            if (!ensureBssidSafeForBounce(currSnap, prevSsid, allowFallbackIfUnknown = true)) {
                recordEvent(
                    GuardEvent.ACTION_BROADCAST_EXEC,
                    source,
                    "$labelPrefix（当前 AP 未在受信任列表，跳过软重开以防弹窗关闭）",
                )
                return
            }
        }
        val reasonNote = when {
            forceRefresh -> "$labelPrefix（已执行强制软重开刷新端口与 mDNS）"
            dmActive == false -> "$labelPrefix（检测到状态未同步，已软重开恢复）"
            livePort == 0 -> "$labelPrefix（未检测到有效 TLS 端口，已软重开刷新）"
            hasConnectedClient == false -> "$labelPrefix（当前无已连接设备，已软重开刷新端口与 mDNS）"
            else -> "$labelPrefix（已软重开刷新端口与 mDNS）"
        }
        executeBounceWirelessAdb(
            ctx = ctx,
            eventAction = GuardEvent.ACTION_BROADCAST_EXEC,
            caller = source,
            detail = reasonNote,
            preserveScreenOffTimer = false,
        )
    }

    /**
     * 处理外部「切换无线调试」广播请求：
     * 结合 Settings 开关位、软重开瞬态窗口、AdbDebuggingManager 活跃态与实时 TLS 端口做实测判定，
     * 避免在假开启或 0→1 软重开窗口内反向误操作。
     */
    private fun handleExternalToggleRequest(ctx: Context, source: String) {
        val settingEnabled = isWirelessAdbEnabled(ctx)
        val bounceInProgress = sBounceInProgress
        val dmActive = if (settingEnabled && !bounceInProgress) isAdbDebuggingManagerWifiActive() else null
        val livePort = if (settingEnabled && !bounceInProgress) {
            KeepAlivePolicy.normalizeTlsPort(
                port = queryLiveTlsPortFromAdbService(allowSysPropFallback = false) ?: sStateSnapshot.liveTlsPort,
                wirelessEnabled = true,
            )
        } else {
            0
        }

        when (
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = settingEnabled,
                bounceInProgress = bounceInProgress,
                debuggingManagerActive = dmActive,
                liveTlsPort = livePort,
            )
        ) {
            KeepAlivePolicy.ToggleBroadcastAction.ENABLE -> {
                sBounceCanceledByUser = false
                tryAutoTrustSameSsidIfNeeded(ctx)
                setWirelessAdbWithBypass(ctx, enabled = true)
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播切换：开启无线调试")
            }
            KeepAlivePolicy.ToggleBroadcastAction.DISABLE -> {
                cancelPendingWifiBounce(canceledByUser = true)
                cancelScreenOffTimer(ctx, logIfCanceled = false)
                setWirelessAdbWithBypass(ctx, enabled = false)
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播切换：关闭无线调试")
            }
            KeepAlivePolicy.ToggleBroadcastAction.RECOVER_BY_BOUNCE -> {
                val currSnap = queryCurrentWifiSnapshot(ctx)
                if (!currSnap.connected) {
                    // 未连接 Wi-Fi 时无法重启无线调试，直接清理残留的假开启状态
                    cancelPendingWifiBounce(canceledByUser = true)
                    cancelScreenOffTimer(ctx, logIfCanceled = false)
                    setWirelessAdbWithBypass(ctx, enabled = false)
                    recordEvent(
                        GuardEvent.ACTION_BROADCAST_EXEC,
                        source,
                        "广播切换：未连接 Wi-Fi，已清理假开启状态",
                    )
                    return
                }
                val prevSsid = sLastWifiSnapshot?.ssid.orEmpty()
                if (currSnap.bssid.isNotBlank() &&
                    !ensureBssidSafeForBounce(currSnap, prevSsid, allowFallbackIfUnknown = true)
                ) {
                    recordEvent(
                        GuardEvent.ACTION_BROADCAST_EXEC,
                        source,
                        "广播切换：检测到假开启，但当前 AP 未在受信任列表，跳过软重开",
                    )
                    return
                }
                val reason = if (dmActive == false) {
                    "广播切换：检测到状态未同步，已软重开恢复"
                } else {
                    "广播切换：未检测到有效 TLS 端口，已软重开恢复"
                }
                executeBounceWirelessAdb(
                    ctx = ctx,
                    eventAction = GuardEvent.ACTION_BROADCAST_EXEC,
                    caller = source,
                    detail = reason,
                    preserveScreenOffTimer = false,
                )
            }
        }
    }

    /**
     * 从关闭态开启无线调试（0→1）前，若当前处于同 SSID 漫游后的新 BSSID，提前同步加入系统信任列表，
     * 防止 AOSP verifyWifiNetwork 弹窗并回滚写 0（进而被本模块防关闭钩子拦截造成假开启分裂态）。
     */
    private fun tryAutoTrustSameSsidIfNeeded(ctx: Context) {
        val currSnap = queryCurrentWifiSnapshot(ctx)
        val prevSsid = sLastWifiSnapshot?.ssid.orEmpty()
        if (currSnap.connected && currSnap.bssid.isNotBlank()) {
            ensureBssidSafeForBounce(currSnap, prevSsid, allowFallbackIfUnknown = true)
        }
    }

    /**
     * 模块首次绑定系统上下文完成后的 Wi-Fi 基线采样与状态分裂自检。
     *
     * ① 解决场景：开机速度极快或热重载后，Wi-Fi 往往在注册 sLifecycleReceiver 之前就已完成连接；
     *    此时补采一次基线快照，并立即检查是否残留 Settings=1 但 AdbDebuggingManager 未激活的分裂状态。
     */
    private fun probeInitialWifiStateAndRecover(ctx: Context) {
        val curr = queryCurrentWifiSnapshot(ctx)
        if (curr.connected && curr.bssid.isNotBlank()) {
            sLastWifiSnapshot = curr
        } else if (sLastWifiSnapshot == null) {
            sLastWifiSnapshot = curr
        }
        val action = KeepAlivePolicy.evaluateWifiRecovery(
            config = sCurrentConfig,
            wirelessEnabled = isWirelessAdbEnabled(ctx),
            debuggingManagerActive = isAdbDebuggingManagerWifiActive(),
            previous = null,
            current = curr,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            lastBounceElapsedMs = sLastBounceElapsedMs,
            cooldownMs = WIFI_BOUNCE_COOLDOWN_MS,
        )
        if (action == KeepAlivePolicy.WifiRecoveryAction.RECOVER_SPLIT_STATE) {
            scheduleWifiRecoveryBounce(ctx, action, curr, previousSsid = curr.ssid)
        }
    }

    /**
     * 独立 Wi-Fi 状态广播处理（运行在 sHandler 专用线程）：
     * 追踪断连/恢复、IPv4 变更、Mesh/双频 BSSID 漫游以及开机状态分裂，按需安排防抖软重开。
     */
    private fun handleWifiNetworkStateChanged(ctx: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
        @Suppress("DEPRECATION")
        val connected = netInfo != null && netInfo.isConnected

        val prev = sLastWifiSnapshot
        if (!connected) {
            // 保留断连前已知 SSID/IP，仅将 connected 置 false，供恢复连网后触发 BOUNCE_AFTER_DISCONNECT
            sLastWifiSnapshot = (prev ?: KeepAlivePolicy.WifiNetworkSnapshot()).copy(connected = false)
            return
        }

        val curr = queryCurrentWifiSnapshot(ctx)
        if (!curr.connected || curr.bssid.isBlank()) return

        // 广播连发时先记下前值再刷新内存基线，避免下一次广播重复触发同一事件
        val previousSsid = prev?.ssid.orEmpty()
        sLastWifiSnapshot = curr

        if (sBounceInProgress) return

        val action = KeepAlivePolicy.evaluateWifiRecovery(
            config = sCurrentConfig,
            wirelessEnabled = isWirelessAdbEnabled(ctx),
            debuggingManagerActive = isAdbDebuggingManagerWifiActive(),
            previous = prev,
            current = curr,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            lastBounceElapsedMs = sLastBounceElapsedMs,
            cooldownMs = WIFI_BOUNCE_COOLDOWN_MS,
        )
        if (action != KeepAlivePolicy.WifiRecoveryAction.NONE) {
            scheduleWifiRecoveryBounce(ctx, action, curr, previousSsid = previousSsid)
        }
    }

    /**
     * 安排防抖软重开任务（WIFI_RECOVERY_DEBOUNCE_MS = 2s），合并网络切换瞬间的连续广播。
     *
     * ① 解决场景：Wi-Fi 漫游或 DHCP 获取 IP 瞬间常在几百毫秒内连续发送多条 STATE_CHANGE 广播；
     *    直接立即软重开容易撞在网络尚未稳定时，且会触发重复重启 adbd。
     * ② 保护边界：防抖到期后重新校验无线调试开关、Wi-Fi 在线状态、冷却窗口与 BSSID 信任状态；
     *    绝不向陌生 SSID 自动授予信任，若无法保证免弹窗则安全放弃软重开。
     * ③ 兜底补偿：软重开全程保留既有锁屏倒计时，不被网络抖动清空或无限续命；
     *    若期间用户主动关闭无线调试，立即取消挂起任务绝不复活开关。
     */
    private fun scheduleWifiRecoveryBounce(
        ctx: Context,
        action: KeepAlivePolicy.WifiRecoveryAction,
        triggerSnapshot: KeepAlivePolicy.WifiNetworkSnapshot,
        previousSsid: String,
    ) {
        val handler = sHandler ?: return
        cancelPendingWifiBounce(canceledByUser = false)
        // 当前已确认处于无线调试开启状态，重置历史用户取消标记，仅拦截本次防抖等待期间新发生的关闭
        sBounceCanceledByUser = false
        val runnable = Runnable {
            sPendingBounceRunnable = null
            if (sBounceCanceledByUser || sBounceInProgress) return@Runnable
            if (!isWirelessAdbEnabled(ctx)) return@Runnable

            val now = SystemClock.elapsedRealtime()
            if (sLastBounceElapsedMs > 0L && (now - sLastBounceElapsedMs) < WIFI_BOUNCE_COOLDOWN_MS) {
                return@Runnable
            }

            val liveSnap = queryCurrentWifiSnapshot(ctx)
            if (!liveSnap.connected || liveSnap.bssid.isBlank()) return@Runnable
            sLastWifiSnapshot = liveSnap

            // 若是状态分裂自愈，二次确认此时确实仍处于未激活状态
            if (action == KeepAlivePolicy.WifiRecoveryAction.RECOVER_SPLIT_STATE &&
                isAdbDebuggingManagerWifiActive() == true
            ) {
                return@Runnable
            }

            val effectivePrevSsid = previousSsid.ifBlank { triggerSnapshot.ssid }
            val safeToBounce = ensureBssidSafeForBounce(
                currSnap = liveSnap,
                previousSsid = effectivePrevSsid,
                allowFallbackIfUnknown = action == KeepAlivePolicy.WifiRecoveryAction.RECOVER_SPLIT_STATE,
            )
            if (!safeToBounce) {
                recordEvent(
                    action = GuardEvent.ACTION_AUTO_REFRESH,
                    caller = "system_server",
                    detail = "Wi-Fi 切至未受信任 AP (${liveSnap.bssid})，跳过自动软重开以防弹窗关闭",
                )
                return@Runnable
            }

            val detail = when (action) {
                KeepAlivePolicy.WifiRecoveryAction.RECOVER_SPLIT_STATE ->
                    "检测到无线调试状态未同步（${liveSnap.bssid}），已自动重开恢复"
                KeepAlivePolicy.WifiRecoveryAction.BOUNCE_AFTER_DISCONNECT ->
                    "Wi-Fi 断连恢复（${liveSnap.bssid}），已软重开刷新 TLS 端口与 mDNS"
                KeepAlivePolicy.WifiRecoveryAction.BOUNCE_ON_IP_CHANGE ->
                    "局域网 IP 变更为 ${liveSnap.lanIp}，已软重开刷新 TLS 端口与 mDNS"
                KeepAlivePolicy.WifiRecoveryAction.BOUNCE_ON_BSSID_ROAM ->
                    "Wi-Fi 漫游至 ${liveSnap.bssid}，已软重开刷新 TLS 端口与 mDNS"
                KeepAlivePolicy.WifiRecoveryAction.NONE -> return@Runnable
            }
            executeBounceWirelessAdb(
                ctx = ctx,
                eventAction = GuardEvent.ACTION_AUTO_REFRESH,
                caller = "system_server",
                detail = detail,
                preserveScreenOffTimer = true,
            )
        }
        sPendingBounceRunnable = runnable
        handler.postDelayed(runnable, WIFI_RECOVERY_DEBOUNCE_MS)
    }

    /**
     * 执行两段式软重开（0 → 等待 350ms → 1），迫使 adbd 更换 TLS 监听端口并重新发布 mDNS 公告。
     */
    private fun executeBounceWirelessAdb(
        ctx: Context,
        eventAction: String,
        caller: String,
        detail: String,
        preserveScreenOffTimer: Boolean,
    ) {
        val handler = sHandler ?: return
        cancelPendingWifiBounce(canceledByUser = false)
        sLastBounceElapsedMs = SystemClock.elapsedRealtime()
        sBounceInProgress = true
        sBounceCanceledByUser = false

        setWirelessAdbWithBypass(ctx, enabled = false, preserveScreenOffTimer = preserveScreenOffTimer)

        val reenable = Runnable {
            sPendingBounceReenableRunnable = null
            val aborted = sBounceCanceledByUser
            sBounceInProgress = false
            if (aborted) return@Runnable
            setWirelessAdbWithBypass(ctx, enabled = true, preserveScreenOffTimer = preserveScreenOffTimer)
            recordEvent(
                action = eventAction,
                caller = caller,
                detail = detail,
            )
        }
        sPendingBounceReenableRunnable = reenable
        handler.postDelayed(reenable, BOUNCE_OFF_ON_DELAY_MS)
    }

    private fun cancelPendingWifiBounce(canceledByUser: Boolean) {
        if (canceledByUser) {
            sBounceCanceledByUser = true
            sBounceInProgress = false
        }
        val pending = sPendingBounceRunnable
        sPendingBounceRunnable = null
        if (pending != null) sHandler?.removeCallbacks(pending)

        val reenable = sPendingBounceReenableRunnable
        sPendingBounceReenableRunnable = null
        if (reenable != null) sHandler?.removeCallbacks(reenable)
    }

    /**
     * 确保当前 AP BSSID 在软重开（0→1）时不会触发 AOSP verifyWifiNetwork 授权弹窗而导致开关被置 0。
     *
     * ① 解决场景：Mesh / 双频路由器同一 SSID 下不同 AP 的 BSSID 不同，系统 AdbKeyStore 可能只记了主节点；
     * ② 安全边界：严格通过 [KeepAlivePolicy.shouldTrustBssidForBounce] 校验，仅对已信任 AP 或同 SSID 漫游
     *    节点放行/同步写入信任列表，绝不向陌生 SSID 授信。
     */
    private fun ensureBssidSafeForBounce(
        currSnap: KeepAlivePolicy.WifiNetworkSnapshot,
        previousSsid: String,
        allowFallbackIfUnknown: Boolean,
    ): Boolean {
        val trusted = isBssidTrustedInAdbKeyStore(currSnap.bssid)
        if (trusted == true) return true
        if (trusted == null) return allowFallbackIfUnknown

        val mayAutoTrust = KeepAlivePolicy.shouldTrustBssidForBounce(
            isAlreadyTrusted = false,
            allowBssidRoam = sCurrentConfig.allowBssidRoam,
            previousSsid = previousSsid,
            currentSsid = currSnap.ssid,
        )
        if (!mayAutoTrust) return false
        return tryAddTrustedBssid(currSnap.bssid)
    }

    private fun queryCurrentWifiSnapshot(ctx: Context): KeepAlivePolicy.WifiNetworkSnapshot {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        var wifiConnected = false
        var lanIp = ""
        var capWifiInfo: WifiInfo? = null

        if (cm != null) {
            val networks = runCatching {
                val active = cm.activeNetwork
                val all = cm.allNetworks.toList()
                if (active != null) listOf(active) + all.filter { it != active } else all
            }.getOrDefault(emptyList())
            for (net in networks) {
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                wifiConnected = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && capWifiInfo == null) {
                    capWifiInfo = caps.transportInfo as? WifiInfo
                }
                val lp = runCatching { cm.getLinkProperties(net) }.getOrNull()
                val ipv4 = lp?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?.hostAddress
                if (!ipv4.isNullOrBlank()) {
                    lanIp = ipv4
                    break
                }
            }
        }

        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val legacyWifiInfo = runCatching { wm?.connectionInfo }.getOrNull()
        val info = legacyWifiInfo?.takeIf { it.networkId != -1 } ?: capWifiInfo

        val rawBssid = info?.bssid?.trim().orEmpty()
        val validBssid = if (rawBssid.isBlank() || rawBssid == "02:00:00:00:00:00" || rawBssid == "00:00:00:00:00:00") {
            ""
        } else {
            rawBssid
        }
        val ssid = cleanWifiSsid(info?.ssid)
        val isConnected = wifiConnected || (legacyWifiInfo != null && legacyWifiInfo.networkId != -1 && validBssid.isNotEmpty())
        return KeepAlivePolicy.WifiNetworkSnapshot(
            connected = isConnected,
            bssid = validBssid,
            ssid = ssid,
            lanIp = lanIp,
        )
    }

    private fun cleanWifiSsid(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val s = raw.trim().removeSurrounding("\"").trim()
        if (s.isBlank() || s == "<unknown ssid>" || s == "0x" || s.equals("null", ignoreCase = true)) {
            return ""
        }
        return s
    }

    /**
     * 读取 AdbDebuggingManager.mAdbWifiEnabled 真实内部状态，用于识别 Settings=1 但管理器未初始化的分裂态。
     */
    private fun isAdbDebuggingManagerWifiActive(): Boolean? = runCatching {
        val svc = sAdbServiceInstance ?: return null
        val dm = getFieldValue(svc, "mDebuggingManager") ?: return null
        getFieldValue(dm, "mAdbWifiEnabled") as? Boolean
    }.getOrNull()

    private fun resolveAdbKeyStore(): Any? = runCatching {
        val svc = sAdbServiceInstance ?: return null
        val dm = getFieldValue(svc, "mDebuggingManager") ?: return null
        val handler = getFieldValue(dm, "mHandler") ?: return null
        var ks = getFieldValue(handler, "mAdbKeyStore")
        if (ks == null) {
            findDeclaredMethod(handler.javaClass, "initKeyStore")?.invoke(handler)
            ks = getFieldValue(handler, "mAdbKeyStore")
        }
        ks
    }.getOrNull()

    private fun isBssidTrustedInAdbKeyStore(bssid: String): Boolean? = runCatching {
        val ks = resolveAdbKeyStore() ?: return null
        val method = findDeclaredMethod(ks.javaClass, "isTrustedNetwork", String::class.java) ?: return null
        method.invoke(ks, bssid) as? Boolean
    }.getOrNull()

    private fun tryAddTrustedBssid(bssid: String): Boolean = runCatching {
        val ks = resolveAdbKeyStore() ?: return false
        val method = findDeclaredMethod(ks.javaClass, "addTrustedNetwork", String::class.java) ?: return false
        method.invoke(ks, bssid)
        true
    }.getOrDefault(false)

    /**
     * 主动从 AdbDebuggingManager 拉取当前已配对设备快照并写入 Settings.Global。
     *
     * ① 解决场景：无线调试关闭时或系统刚启动时不会触发 sendPairedDevicesToUI 广播，且 ColorOS 15
     *    系统页本身存在首次进入不显示已配对列表的 UI Bug；主动读取 mDebuggingManager.getPairedDevices()
     *    可保证无论无线调试开或关，ADB Tool 均能零 Root 展示准确列表。
     * ② 保护边界：若反射尚未就绪返回 null 则跳过写入，绝不拿空列表覆盖已有快照；当无线调试处于关闭态
     *    时强制将 connected 置 false，防止 adbd 关闭瞬间 mWifiConnectedKeys 尚未清空引发误显“已连接”。
     */
    private fun refreshPairedDevicesNow(forceDisconnected: Boolean = false) {
        val ctx = sSystemContext ?: return
        if (!sSystemProvidersReady) return
        val queried = queryPairedDevicesFromAdbService() ?: return
        val wirelessOn = !forceDisconnected && isWirelessAdbEnabled(ctx)
        val normalized = if (wirelessOn) {
            queried
        } else {
            queried.map { if (it.connected) it.copy(connected = false) else it }
        }
        publishPairedDevices(normalized)
    }

    private fun queryPairedDevicesFromAdbService(): List<PairedAdbDevice>? = runCatching {
        val svc = sAdbServiceInstance ?: return null
        val dm = getFieldValue(svc, "mDebuggingManager") ?: return null
        val method = findDeclaredMethod(dm.javaClass, "getPairedDevices") ?: return null
        val map = method.invoke(dm) as? Map<*, *> ?: return null
        extractPairedDevicesFromMap(map)
    }.getOrNull()

    /**
     * 将 AdbDebuggingManager 返回的 `Map<publicKey, PairDevice>` 转换为纯数据列表。
     * 兼容 Android 14–16+ AIDL 公开字段（name/guid/connected）与 Android 11–13 getter/私有字段。
     */
    private fun extractPairedDevicesFromMap(rawMap: Map<*, *>): List<PairedAdbDevice> {
        val result = ArrayList<PairedAdbDevice>(rawMap.size)
        for ((keyObj, valObj) in rawMap.entries) {
            if (valObj == null) continue
            val name = readPairDeviceString(valObj, "name", "getDeviceName", "mName")
                .ifBlank { parsePublicKeyComment(keyObj as? String) }
                .ifBlank { "未知设备" }
            val fingerprint = readPairDeviceString(valObj, "guid", "getGuid", "mGuid")
            val connected = readPairDeviceBoolean(valObj, "connected", "isConnected", "mConnected")
            result.add(
                PairedAdbDevice(
                    name = name,
                    fingerprint = fingerprint,
                    connected = connected,
                ),
            )
        }
        return PairedAdbDevice.sortForDisplay(result)
    }

    private fun readPairDeviceString(
        target: Any,
        fieldName: String,
        getterName: String,
        legacyFieldName: String,
    ): String {
        val direct = (getFieldValue(target, fieldName) as? String)?.trim()
        if (!direct.isNullOrEmpty()) return direct
        val fromGetter = runCatching {
            findDeclaredMethod(target.javaClass, getterName)?.invoke(target) as? String
        }.getOrNull()?.trim()
        if (!fromGetter.isNullOrEmpty()) return fromGetter
        return (getFieldValue(target, legacyFieldName) as? String)?.trim().orEmpty()
    }

    private fun readPairDeviceBoolean(
        target: Any,
        fieldName: String,
        getterName: String,
        legacyFieldName: String,
    ): Boolean {
        (getFieldValue(target, fieldName) as? Boolean)?.let { return it }
        val fromGetter = runCatching {
            findDeclaredMethod(target.javaClass, getterName)?.invoke(target) as? Boolean
        }.getOrNull()
        if (fromGetter != null) return fromGetter
        return (getFieldValue(target, legacyFieldName) as? Boolean) ?: false
    }

    private fun parsePublicKeyComment(rawKey: String?): String {
        if (rawKey.isNullOrBlank()) return ""
        val parts = rawKey.trim().split(Regex("\\s+"))
        return if (parts.size > 1) parts[1].trim() else ""
    }

    private fun publishPairedDevices(devices: List<PairedAdbDevice>) {
        val ctx = sSystemContext ?: return
        if (!sSystemProvidersReady) return
        val encoded = PairedAdbDevice.encodeList(devices)
        if (encoded == sLastPairedDevicesEncoded) return
        sLastPairedDevicesEncoded = encoded
        writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_PAIRED_DEVICES, encoded)
    }

    private fun handleUnpairDevice(ctx: Context, fingerprint: String) {
        val invoked = runCatching {
            val svc = sAdbServiceInstance ?: return@runCatching false
            val dm = getFieldValue(svc, "mDebuggingManager") ?: return@runCatching false
            val method = findDeclaredMethod(dm.javaClass, "unpairDevice", String::class.java)
                ?: return@runCatching false
            method.invoke(dm, fingerprint)
            true
        }.getOrDefault(false)
        if (invoked) {
            recordEvent(
                action = GuardEvent.ACTION_BROADCAST_EXEC,
                caller = "adb_tool_ui",
                detail = "取消配对设备（$fingerprint）",
            )
            // unpairDevice 为异步 Handler 消息，延迟兜底回读确保即便未命中 UI 广播钩子也能及时同步
            sHandler?.postDelayed({ refreshPairedDevicesNow() }, 250L)
        } else {
            logInfo("unpairDevice($fingerprint) failed: AdbDebuggingManager unavailable")
        }
    }

    /**
     * 在 system_server（UID 1000）内直接拉起系统「无线调试」子页。
     *
     * ① 解决场景：Android 11+ / ColorOS 15 的 `com.android.settings/.SubSettings` 为非导出组件，
     *    第三方普通 App 直接启动会触发 SecurityException，只能跳到「开发者选项」再手动翻找；
     *    借助 system_server 自身权限可直接定位到 `WirelessDebuggingFragment`，实现零 Root 一键直达。
     * ② 兜底策略：若部分非标准 ROM 不存在该 Fragment 或启动异常，自动降级跳转「开发者选项」页，
     *    保证点击永不崩溃、必有响应。
     */
    private fun openSystemWirelessDebuggingSettings(ctx: Context) {
        val identity = Binder.clearCallingIdentity()
        try {
            val directIntent = Intent().apply {
                component = ComponentName("com.android.settings", "com.android.settings.SubSettings")
                putExtra(":settings:show_fragment", "com.android.settings.development.WirelessDebuggingFragment")
                putExtra(":settings:show_fragment_title", "无线调试")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (tryStartActivityAsCurrentUser(ctx, directIntent)) {
                return
            }
            val fallbackIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            tryStartActivityAsCurrentUser(ctx, fallbackIntent)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun tryStartActivityAsCurrentUser(ctx: Context, intent: Intent): Boolean {
        val startedAsUser = runCatching {
            val currentUser = getStaticFieldValue(UserHandle::class.java, "CURRENT") as? UserHandle
                ?: return@runCatching false
            val method = findDeclaredMethod(
                ctx.javaClass,
                "startActivityAsUser",
                Intent::class.java,
                UserHandle::class.java,
            ) ?: return@runCatching false
            method.invoke(ctx, intent, currentUser)
            true
        }.getOrDefault(false)
        if (startedAsUser) return true
        return runCatching {
            ctx.startActivity(intent)
            true
        }.onFailure {
            logErr("startActivity(${intent.component ?: intent.action}) failed", it)
        }.getOrDefault(false)
    }

    private fun stopActiveResourcesForHotReload() {
        cancelTlsPortFollowUp()
        cancelPendingWifiBounce(canceledByUser = false)
        val handler = sHandler
        sHandler = null
        runCatching { handler?.removeCallbacksAndMessages(null) }

        val thread = sHandlerThread
        sHandlerThread = null
        if (thread != null) {
            runCatching {
                thread.quitSafely()
                if (Thread.currentThread() !== thread && thread.isAlive) {
                    thread.join(HOT_RELOAD_JOIN_TIMEOUT_MS)
                }
            }
        }

        val ctx = sSystemContext
        val obs = sConfigObserver
        sConfigObserver = null
        if (obs != null && ctx != null) {
            runCatching { ctx.contentResolver.unregisterContentObserver(obs) }
        }
        val rcvs = listOfNotNull(sInternalReceiver, sLifecycleReceiver, sExternalReceiver)
        sInternalReceiver = null
        sLifecycleReceiver = null
        sExternalReceiver = null
        sReceiversRegistered = false
        if (ctx != null) {
            for (r in rcvs) {
                runCatching { ctx.unregisterReceiver(r) }
            }
        }
    }

    private fun clearInMemoryStateForHotReload() {
        sInstalled = false
        sSettingsHooked = false
        sSystemProvidersReady = false
        sMountedHookIds.clear()
        sSystemContext = null
        sSystemClassLoader = null
        sSettingsClassLoader = null
        sAdbServiceInstance = null
        sScreenOffDeadlineElapsedMs = null
        sLastWifiSnapshot = null
        sLastBounceElapsedMs = 0L
        sBounceInProgress = false
        sBounceCanceledByUser = false
        sLastPairedDevicesEncoded = null
        sEventBuffer.clear()
    }

    private fun restoreStateFromHotReload(savedObj: Any?) {
        val state = savedObj as? Map<*, *> ?: return
        (state[STATE_CONTEXT] as? Context)?.let { sSystemContext = it }
        (state[STATE_SYSTEM_CL] as? ClassLoader)?.let { sSystemClassLoader = it }
        (state[STATE_SETTINGS_CL] as? ClassLoader)?.let { sSettingsClassLoader = it }
        state[STATE_ADB_SERVICE]?.let { sAdbServiceInstance = it }
        (state[STATE_HOT_RELOAD_COUNT] as? Int)?.let { sHotReloadCount = it }
        (state[STATE_DEADLINE_ELAPSED] as? Long)?.let {
            sScreenOffDeadlineElapsedMs = if (it > 0L) it else null
        }
        val tlsPort = (state[STATE_LIVE_TLS_PORT] as? Int) ?: 0
        val deadlineEpoch = (state[STATE_DEADLINE_EPOCH] as? Long) ?: 0L
        (state[STATE_CONFIG_B64] as? String)?.let { sCurrentConfig = AdbxConfig.decode(it) }
        (state[STATE_EVENTS_B64] as? String)?.let {
            sEventBuffer.clear()
            sEventBuffer.addAll(GuardEvent.decodeList(it))
        }
        sStateSnapshot = sStateSnapshot.copy(
            liveTlsPort = tlsPort,
            screenOffDeadlineEpochMs = deadlineEpoch,
            hotReloadCount = sHotReloadCount,
            hookFingerprint = HOOK_FINGERPRINT,
            apiVersion = safeApiVersion(),
        )
    }

    private fun readInstalledHookFingerprint(): String? {
        val ctx = sSystemContext ?: acquireSystemContext() ?: return null
        return runCatching {
            val appInfo = ctx.packageManager.getApplicationInfo(
                AdbxContract.PACKAGE_NAME,
                PackageManager.GET_META_DATA,
            )
            val raw = appInfo.metaData?.get(AdbxContract.META_HOOK_FINGERPRINT)
            raw?.toString()?.trim()
        }.getOrNull()
    }

    private fun isInSystemServerProcess(): Boolean {
        if (sIsSystemServer) return true
        val p = sProcessName ?: return true
        return p == "system" || p == "android" || p == "system_server"
    }

    private fun safeApiVersion(): Int = runCatching { apiVersion }.getOrDefault(102)

    private fun updateState(
        immediate: Boolean = false,
        transform: (HookStateSnapshot) -> HookStateSnapshot,
    ) {
        sStateSnapshot = transform(sStateSnapshot).copy(
            bootId = BootId.current(),
            updatedAtEpochMs = System.currentTimeMillis(),
            apiVersion = safeApiVersion(),
            hookFingerprint = HOOK_FINGERPRINT,
            hotReloadCount = sHotReloadCount,
        )
        val ctx = sSystemContext ?: return
        if (!sSystemProvidersReady) return
        publishState(ctx, immediate = immediate)
    }

    /**
     * 将 Hook 状态快照发布到 Settings.Global。
     *
     * ① 解决场景：避免在 SettingsProvider.mutateGlobalSetting / AdbService 等被 Hook 的系统热路径内
     *    同步重入 SettingsProvider 写锁，同时合并同毫秒内的连续状态变更，降低 IPC 与 App 刷新开销。
     * ② 保护边界：仅当已在 ADBToolGuard 专用线程且调用方要求立即回执（如 PING）时才同步落盘；
     *    其余一律切到 sHandler 并去重合并（30ms 窗口）。
     */
    private fun publishState(ctx: Context, immediate: Boolean = false) {
        if (!sSystemProvidersReady) return
        val handler = sHandler
        if (immediate && (handler == null || Thread.currentThread() === sHandlerThread)) {
            handler?.removeCallbacks(sPublishStateRunnable)
            writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_HOOK_STATE, sStateSnapshot.encode())
            return
        }
        if (handler != null) {
            handler.removeCallbacks(sPublishStateRunnable)
            handler.postDelayed(sPublishStateRunnable, STATE_PUBLISH_COALESCE_MS)
        } else {
            writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_HOOK_STATE, sStateSnapshot.encode())
        }
    }

    private fun recordEvent(
        action: String,
        caller: String,
        detail: String,
        screenOnOverride: Boolean? = null,
    ) {
        val ctx = sSystemContext
        val screenOn = screenOnOverride ?: ctx?.let { isScreenInteractive(it) } ?: true
        sEventBuffer.add(
            GuardEvent(
                timestampMs = System.currentTimeMillis(),
                action = action,
                caller = caller,
                detail = detail,
                screenOn = screenOn,
            ),
        )
        while (sEventBuffer.size > GuardEvent.MAX_EVENTS) {
            sEventBuffer.removeAt(0)
        }
        if (ctx != null && sSystemProvidersReady) persistEvents(ctx)
    }

    private fun persistEvents(ctx: Context, immediate: Boolean = false) {
        if (!sSystemProvidersReady) return
        val handler = sHandler
        if (immediate && (handler == null || Thread.currentThread() === sHandlerThread)) {
            handler?.removeCallbacks(sPersistEventsRunnable)
            writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_EVENTS, GuardEvent.encodeList(sEventBuffer.toList()))
            return
        }
        if (handler != null) {
            handler.removeCallbacks(sPersistEventsRunnable)
            handler.postDelayed(sPersistEventsRunnable, EVENT_PERSIST_COALESCE_MS)
        } else {
            writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_EVENTS, GuardEvent.encodeList(sEventBuffer.toList()))
        }
    }

    private fun clearLiveTlsPortIfNeeded(immediate: Boolean = false) {
        if (sStateSnapshot.liveTlsPort != 0) {
            updateState(immediate = immediate) { it.copy(liveTlsPort = 0) }
        }
    }

    private fun cancelTlsPortFollowUp() {
        val prev = sPortFollowUpRunnable
        sPortFollowUpRunnable = null
        if (prev != null) {
            sHandler?.removeCallbacks(prev)
        }
    }

    /**
     * 无线调试开启后的轻量级异步端口跟进探测。
     *
     * ① 解决场景：无线调试开启瞬间 adbd 需数百毫秒绑定随机端口并写回属性，若部分 OEM 路径未及时触发
     *    AdbService.broadcastPortInfo 或 App 在端口就绪前已完成刷新，UI 会长时间停留在“等待 TLS 端口”。
     * ② 保护边界：最多探测 4 次（300ms / 500ms / 900ms / 1500ms，总计约 3.2s）；首次仅信任
     *    AdbService 实时字段（排除关闭前可能尚未清除的 service.adb.tls.port 瞬态），一旦 broadcastPortInfo
     *    已送达有效端口或无线调试已关闭立即停止，零常驻轮询开销。
     */
    private fun scheduleTlsPortFollowUp(attempt: Int) {
        val handler = sHandler ?: return
        if (attempt >= PORT_FOLLOWUP_DELAYS_MS.size) {
            sPortFollowUpRunnable = null
            return
        }
        cancelTlsPortFollowUp()
        val runnable = Runnable {
            sPortFollowUpRunnable = null
            val ctx = sSystemContext ?: return@Runnable
            if (!isWirelessAdbEnabled(ctx)) {
                clearLiveTlsPortIfNeeded()
                return@Runnable
            }
            if (sStateSnapshot.liveTlsPort in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) {
                return@Runnable
            }
            val queried = queryLiveTlsPortFromAdbService(allowSysPropFallback = attempt >= 1)
            val normalized = KeepAlivePolicy.normalizeTlsPort(queried, wirelessEnabled = true)
            if (normalized > 0) {
                updateState(immediate = true) { it.copy(liveTlsPort = normalized) }
            } else {
                scheduleTlsPortFollowUp(attempt + 1)
            }
        }
        sPortFollowUpRunnable = runnable
        handler.postDelayed(runnable, PORT_FOLLOWUP_DELAYS_MS[attempt])
    }

    private fun reloadConfig(ctx: Context) {
        val raw = runCatching {
            Settings.Global.getString(ctx.contentResolver, AdbxContract.GLOBAL_KEY_CONFIG)
        }.getOrNull()
        sCurrentConfig = AdbxConfig.decode(raw)
    }

    private fun loadExistingEvents(ctx: Context) {
        val raw = runCatching {
            Settings.Global.getString(ctx.contentResolver, AdbxContract.GLOBAL_KEY_EVENTS)
        }.getOrNull()
        val existing = GuardEvent.decodeList(raw)
        if (existing.isNotEmpty() && sEventBuffer.isEmpty()) {
            sEventBuffer.addAll(existing)
        }
    }

    /**
     * 在 system_server 内多源查询无线调试实时 TLS 端口：
     * 1. 优先调 AdbService.getAdbWirelessPort()；
     * 2. 回退读取 AdbService.mConnectionPort (AtomicInteger)；
     * 3. 可选回退读取 SystemProperties.getInt("service.adb.tls.port", -1)（system_server 原生具备读取权限）。
     */
    private fun queryLiveTlsPortFromAdbService(allowSysPropFallback: Boolean = false): Int? {
        val svc = sAdbServiceInstance
        if (svc != null) {
            val fromMethod = runCatching {
                val m = findDeclaredMethod(svc.javaClass, "getAdbWirelessPort") ?: return@runCatching null
                m.invoke(svc) as? Int
            }.getOrNull()
            if (fromMethod != null) {
                return if (fromMethod in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) fromMethod else 0
            }
            val fromAtomic = runCatching {
                val atomic = getFieldValue(svc, "mConnectionPort") as? java.util.concurrent.atomic.AtomicInteger
                atomic?.get()
            }.getOrNull()
            if (fromAtomic != null) {
                return if (fromAtomic in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) fromAtomic else 0
            }
        }
        if (allowSysPropFallback) {
            val fromProp = readTlsPortSystemProperty()
            if (fromProp != null) {
                return if (fromProp in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) fromProp else 0
            }
        }
        return null
    }

    private fun readTlsPortSystemProperty(): Int? = runCatching {
        val spClass = Class.forName("android.os.SystemProperties")
        val getInt = spClass.getDeclaredMethod(
            "getInt",
            String::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        getInt.invoke(null, "service.adb.tls.port", -1) as? Int
    }.getOrNull()

    /**
     * 无副作用探测 ActivityManager / ContentService 与 SettingsProvider 是否已完成开机安装。
     */
    private fun isSystemServicesReady(ctx: Context): Boolean {
        val servicesPublished = runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val checkService = smClass.getDeclaredMethod("checkService", String::class.java)
                .apply { isAccessible = true }
            checkService.invoke(null, "activity") != null &&
                checkService.invoke(null, "content") != null
        }.getOrDefault(false)
        if (!servicesPublished) return false
        return runCatching {
            Settings.Global.getString(ctx.contentResolver, "adb_wifi_enabled")
            true
        }.getOrDefault(false)
    }

    private fun buildAlarmPendingIntent(ctx: Context): PendingIntent? = runCatching {
        PendingIntent.getBroadcast(
            ctx,
            0xADB2,
            Intent(AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM).setPackage(AdbxContract.SYSTEM_PACKAGE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }.getOrNull()

    private fun registerReceiverCompat(
        ctx: Context,
        receiver: BroadcastReceiver,
        filter: IntentFilter,
        permission: String?,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, permission, sHandler, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            ctx.registerReceiver(receiver, filter, permission, sHandler)
        }
    }

    private fun readAdbConnectionBssid(receiverObj: Any): String? = runCatching {
        val handler = getFieldValue(receiverObj, "this\$1") ?: return null
        val manager = getFieldValue(handler, "this\$0") ?: return null
        val connInfo = getFieldValue(manager, "mAdbConnectionInfo") ?: return null
        synchronized(connInfo) {
            (findDeclaredMethod(connInfo.javaClass, "getBSSID")?.invoke(connInfo) as? String)
                ?: (getFieldValue(connInfo, "mBssid") as? String)
        }
    }.getOrNull()

    private fun tryUpdateAdbConnectionBssid(receiverObj: Any, newBssid: String): Boolean {
        return runCatching {
            val handler = getFieldValue(receiverObj, "this\$1") ?: return false
            val manager = getFieldValue(handler, "this\$0") ?: return false
            val connInfo = getFieldValue(manager, "mAdbConnectionInfo") ?: return false
            synchronized(connInfo) {
                val oldBssid = (findDeclaredMethod(connInfo.javaClass, "getBSSID")?.invoke(connInfo) as? String)
                    ?: (getFieldValue(connInfo, "mBssid") as? String)
                if (oldBssid.equals(newBssid, ignoreCase = true)) return true
                setFieldValue(connInfo, "mBssid", newBssid)
                true
            }
        }.getOrElse { false }
    }

    private fun resolveCallerPackage(providerObj: Any?, ctx: Context?, uid: Int): String {
        val fromProvider = runCatching {
            providerObj?.javaClass?.getMethod("getCallingPackage")?.invoke(providerObj) as? String
        }.getOrNull()
        if (!fromProvider.isNullOrBlank()) return fromProvider
        if (uid == 1000) return "android"
        if (uid == 2000) return "com.android.shell"
        if (uid == 0) return ""
        return runCatching { ctx?.packageManager?.getPackagesForUid(uid)?.firstOrNull().orEmpty() }
            .getOrDefault("")
    }

    private fun formatCaller(pkg: String, uid: Int): String =
        if (pkg.isBlank()) "uid:$uid" else "$pkg($uid)"

    private fun isWirelessAdbEnabled(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrDefault(false)

    private fun isScreenInteractive(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive ?: true
    }.getOrDefault(true)

    private fun writeGlobalStringSafely(ctx: Context, key: String, value: String) {
        val identity = Binder.clearCallingIdentity()
        try {
            Settings.Global.putString(ctx.contentResolver, key, value)
        } catch (t: Throwable) {
            logErr("writeGlobalStringSafely($key) failed", t)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun acquireSystemContext(): Context? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val currentAt = atClass.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }.invoke(null)
            ?: return null
        atClass.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(currentAt) as? Context
    }.getOrNull()

    private fun logInfo(msg: String) {
        runCatching { log(Log.INFO, AdbxContract.TAG, msg) }
    }

    private fun logErr(msg: String, t: Throwable) {
        runCatching { log(Log.ERROR, AdbxContract.TAG, "$msg: ${t.javaClass.simpleName}: ${t.message}", t) }
    }

    companion object {
        private val LOCK = Any()

        private const val HOOK_FINGERPRINT = BuildConfig.HOOK_FINGERPRINT
        private const val MAX_INIT_RETRY = 15
        private const val INIT_RETRY_DELAY_MS = 3_000L
        private const val HOT_RELOAD_JOIN_TIMEOUT_MS = 500L
        private const val STATE_PUBLISH_COALESCE_MS = 30L
        private const val EVENT_PERSIST_COALESCE_MS = 80L
        private const val INITIAL_WIFI_PROBE_DELAY_MS = 1_500L
        private const val WIFI_RECOVERY_DEBOUNCE_MS = 2_000L
        private const val WIFI_BOUNCE_COOLDOWN_MS = 15_000L
        private const val BOUNCE_OFF_ON_DELAY_MS = 350L
        private const val ADB_TRANSPORT_WIFI: Byte = 1
        private val PORT_FOLLOWUP_DELAYS_MS = longArrayOf(300L, 500L, 900L, 1_500L)

        const val HOOK_ID_ADB_SYSTEM_READY = "adbtool_adb_system_ready"
        const val HOOK_ID_ADB_PORT_INFO = "adbtool_adb_port_info"
        const val HOOK_ID_ADB_SET_ENABLED = "adbtool_adb_set_enabled"
        const val HOOK_ID_PAIRED_DEVICES_UI = "adbtool_paired_devices_ui"
        const val HOOK_ID_WIFI_RECEIVER = "adbtool_wifi_receiver"
        const val HOOK_ID_SETTINGS_MUTATE_PREFIX = "adbtool_settings_mutate_"

        // 跨 ClassLoader 安全的纯标准类型热重载状态键
        private const val STATE_CONTEXT = "ctx"
        private const val STATE_SYSTEM_CL = "sys_cl"
        private const val STATE_SETTINGS_CL = "settings_cl"
        private const val STATE_ADB_SERVICE = "adb_svc"
        private const val STATE_HOT_RELOAD_COUNT = "hot_reload_count"
        private const val STATE_LIVE_TLS_PORT = "live_tls_port"
        private const val STATE_DEADLINE_ELAPSED = "deadline_elapsed"
        private const val STATE_DEADLINE_EPOCH = "deadline_epoch"
        private const val STATE_CONFIG_B64 = "config_b64"
        private const val STATE_EVENTS_B64 = "events_b64"

        @Volatile private var sModuleInstance: AdbxXposedModule? = null
        @Volatile private var sProcessName: String? = null
        @Volatile private var sIsSystemServer: Boolean = false
        @Volatile private var sInstalled: Boolean = false
        @Volatile private var sSettingsHooked: Boolean = false
        @Volatile private var sSystemProvidersReady: Boolean = false
        @Volatile private var sReceiversRegistered: Boolean = false
        @Volatile private var sHotReloadCount: Int = 0

        @Volatile private var sSystemContext: Context? = null
        @Volatile private var sSystemClassLoader: ClassLoader? = null
        @Volatile private var sSettingsClassLoader: ClassLoader? = null
        @Volatile private var sAdbServiceInstance: Any? = null
        @Volatile private var sScreenOffDeadlineElapsedMs: Long? = null
        @Volatile private var sCurrentConfig: AdbxConfig = AdbxConfig()
        @Volatile private var sStateSnapshot: HookStateSnapshot = HookStateSnapshot(
            bootId = BootId.current(),
            hookFingerprint = HOOK_FINGERPRINT,
        )

        @Volatile private var sHandlerThread: HandlerThread? = null
        @Volatile private var sHandler: Handler? = null
        @Volatile private var sPortFollowUpRunnable: Runnable? = null
        @Volatile private var sPendingBounceRunnable: Runnable? = null
        @Volatile private var sPendingBounceReenableRunnable: Runnable? = null
        @Volatile private var sLastWifiSnapshot: KeepAlivePolicy.WifiNetworkSnapshot? = null
        @Volatile private var sLastBounceElapsedMs: Long = 0L
        @Volatile private var sBounceInProgress: Boolean = false
        @Volatile private var sBounceCanceledByUser: Boolean = false
        @Volatile private var sLastPairedDevicesEncoded: String? = null
        @Volatile private var sConfigObserver: ContentObserver? = null
        @Volatile private var sInternalReceiver: BroadcastReceiver? = null
        @Volatile private var sLifecycleReceiver: BroadcastReceiver? = null
        @Volatile private var sExternalReceiver: BroadcastReceiver? = null

        private val sPublishStateRunnable = Runnable {
            val ctx = sSystemContext ?: return@Runnable
            if (!sSystemProvidersReady) return@Runnable
            val identity = Binder.clearCallingIdentity()
            try {
                Settings.Global.putString(ctx.contentResolver, AdbxContract.GLOBAL_KEY_HOOK_STATE, sStateSnapshot.encode())
            } catch (t: Throwable) {
                runCatching { Log.e(AdbxContract.TAG, "async publishState failed", t) }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        private val sPersistEventsRunnable = Runnable {
            val ctx = sSystemContext ?: return@Runnable
            if (!sSystemProvidersReady) return@Runnable
            val identity = Binder.clearCallingIdentity()
            try {
                Settings.Global.putString(
                    ctx.contentResolver,
                    AdbxContract.GLOBAL_KEY_EVENTS,
                    GuardEvent.encodeList(sEventBuffer.toList()),
                )
            } catch (t: Throwable) {
                runCatching { Log.e(AdbxContract.TAG, "async persistEvents failed", t) }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        private val sMountedHookIds = LinkedHashSet<String>()
        private val sEventBuffer = CopyOnWriteArrayList<GuardEvent>()

        private val sInternalBypass = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }

        private val sPreserveTimerOnBypass = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }

        /**
         * 卸载热重载后新代不再挂载的旧代 Hook 句柄，防止僵尸钩子残留。
         */
        internal fun unhookStaleHandles(
            oldHandles: List<XposedInterface.HookHandle>?,
            activeHookIds: Set<String>,
        ): List<String> {
            val unhooked = mutableListOf<String>()
            if (oldHandles.isNullOrEmpty()) return unhooked
            for (handle in oldHandles) {
                val id = runCatching { handle.id }.getOrNull()
                if (id != null && id in activeHookIds) continue
                val label = id?.takeIf { it.isNotEmpty() } ?: handle.executable.toString()
                runCatching {
                    handle.unhook()
                    unhooked.add(label)
                }
            }
            return unhooked
        }

        private fun resolveClassLoader(
            oldHandles: List<XposedInterface.HookHandle>?,
            targetPrefix: String,
            fallback: ClassLoader?,
        ): ClassLoader? {
            if (!oldHandles.isNullOrEmpty()) {
                for (handle in oldHandles) {
                    val cls = runCatching { handle.executable.declaringClass }.getOrNull() ?: continue
                    if (cls.name.startsWith(targetPrefix)) {
                        return cls.classLoader
                    }
                }
            }
            return fallback
        }

        private fun findClassOrNull(name: String, cl: ClassLoader): Class<*>? = runCatching {
            Class.forName(name, false, cl)
        }.getOrNull()

        private fun findDeclaredMethod(
            clazz: Class<*>,
            name: String,
            vararg paramTypes: Class<*>,
        ): Method? {
            var cur: Class<*>? = clazz
            while (cur != null) {
                runCatching {
                    return cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
                }
                cur = cur.superclass
            }
            return null
        }

        private fun getFieldValue(target: Any, fieldName: String): Any? {
            var cur: Class<*>? = target.javaClass
            while (cur != null) {
                runCatching {
                    val f = cur.getDeclaredField(fieldName)
                    f.isAccessible = true
                    return f.get(target)
                }
                cur = cur.superclass
            }
            return null
        }

        private fun setFieldValue(target: Any, fieldName: String, value: Any?) {
            var cur: Class<*>? = target.javaClass
            while (cur != null) {
                runCatching {
                    val f = cur.getDeclaredField(fieldName)
                    f.isAccessible = true
                    f.set(target, value)
                    return
                }
                cur = cur.superclass
            }
        }

        private fun getStaticFieldValue(clazz: Class<*>, fieldName: String): Any? {
            var cur: Class<*>? = clazz
            while (cur != null) {
                runCatching {
                    val f = cur.getDeclaredField(fieldName)
                    f.isAccessible = true
                    return f.get(null)
                }
                cur = cur.superclass
            }
            return null
        }
    }
}
