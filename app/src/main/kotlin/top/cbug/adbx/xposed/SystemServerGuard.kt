package top.cbug.adbx.xposed

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract
import top.cbug.adbx.core.BootId
import top.cbug.adbx.core.ClosePolicy
import top.cbug.adbx.core.GuardEvent
import top.cbug.adbx.core.HookStateSnapshot
import top.cbug.adbx.core.KeepAlivePolicy

/**
 * 运行在 system_server 进程内的无线调试守护核心。
 *
 * 三层协同机制：
 * 1. AdbDebuggingManager$AdbDebuggingHandler$1.onReceive Hook：
 *    处理锁屏 Doze 引起的 Wi-Fi 短暂断连，以及双频/Mesh 路由下的 BSSID 漫游。
 *    在保护窗口内，BSSID 漫游时直接同步更新 mAdbConnectionInfo 的 BSSID 而不中断 adbd；
 *    短暂断连时阻止其将 adb_wifi_enabled 置 0。
 * 2. SettingsProvider.mutateGlobalSetting Hook：
 *    拦截整个系统（包括 ColorOS / Realme UI 省电、安全守护或系统框架）对
 *    Settings.Global.adb_wifi_enabled 写入 0 的所有通道，交由 KeepAlivePolicy 统一裁决。
 * 3. system_server 原生屏灭定时与广播控制：
 *    - 监听 ACTION_SCREEN_OFF / ACTION_SCREEN_ON，使用 AlarmManager.ELAPSED_REALTIME_WAKEUP
 *      + setExactAndAllowWhileIdle 实现深度休眠（Doze）下依然准点触发的锁屏延迟关闭；
 *    - 直接在 system_server 注册动态广播接收器响应 MacroDroid / Tasker 广播，
 *      即使 App 进程被 ColorOS 墓碑/冻结（o-kill）也能在 <1ms 内生效。
 */
@SuppressLint("PrivateApi")
object SystemServerGuard {

    private val androidHooksInstalled = AtomicBoolean(false)
    private val settingsProviderHooked = AtomicBoolean(false)
    private val systemServicesBound = AtomicBoolean(false)

    @Volatile private var systemContext: Context? = null
    @Volatile private var adbServiceInstance: Any? = null
    @Volatile private var currentConfig: AdbxConfig = AdbxConfig()
    @Volatile private var stateSnapshot: HookStateSnapshot = HookStateSnapshot(bootId = BootId.current())

    /** 锁屏延迟关闭截止时间（elapsedRealtime 毫秒），用于与 SystemClock.elapsedRealtime() 精确比对 */
    @Volatile private var screenOffDeadlineElapsedMs: Long? = null

    /**
     * 同线程内部放行标记。
     *
     * ① 解决场景：当本模块自身（锁屏倒计时到期、MacroDroid 广播要求关闭）在 system_server
     *    内部调用 Settings.Global.putInt("adb_wifi_enabled", 0) 时，Binder 本地调用会在同一线程
     *    同步重入 SettingsProvider.mutateGlobalSetting。
     * ② 保护边界：仅在 try/finally 包裹的同步写入期间为 true，写入完成后立即清零，
     *    不会放行其它并发线程的关闭请求。
     */
    private val internalBypassThreadLocal = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private val eventBuffer = CopyOnWriteArrayList<GuardEvent>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun installAndroidHooks(lpparam: LoadPackageParam) {
        if (!androidHooksInstalled.compareAndSet(false, true)) return
        val cl = lpparam.classLoader

        hookAdbService(cl)
        hookAdbWifiReceiver(cl)
    }

    private fun hookAdbService(cl: ClassLoader) {
        val adbServiceClass = XposedHelpers.findClassIfExists("com.android.server.adb.AdbService", cl)
        if (adbServiceClass == null) {
            XposedEntry.log("AdbService class not found")
            return
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                adbServiceClass,
                "systemReady",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        adbServiceInstance = param.thisObject
                        val ctx = runCatching {
                            XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                        }.getOrNull()
                        if (ctx != null) {
                            bindSystemContext(ctx)
                        }
                        updateState { it.copy(adbServiceHooked = true) }
                        recordEvent(
                            action = GuardEvent.ACTION_HOOK_READY,
                            caller = "system_server",
                            detail = "AdbService.systemReady 已挂载",
                        )
                    }
                },
            )
            XposedEntry.log("Hooked AdbService.systemReady")
        }.onFailure { XposedEntry.log("Failed to hook AdbService.systemReady", it) }

        runCatching {
            XposedHelpers.findAndHookMethod(
                adbServiceClass,
                "broadcastPortInfo",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val port = (param.args.getOrNull(0) as? Int) ?: 0
                        val normalizedPort = if (port in 1024..65535) port else 0
                        updateState { it.copy(liveTlsPort = normalizedPort) }
                    }
                },
            )
            XposedEntry.log("Hooked AdbService.broadcastPortInfo")
        }.onFailure { XposedEntry.log("Failed to hook AdbService.broadcastPortInfo", it) }
    }

    /**
     * Hook AOSP AdbDebuggingManager$AdbDebuggingHandler$1.onReceive(Context, Intent)。
     *
     * ① 解决场景：经 RMX3800 Android 15 services.jar 实测，该广播接收器会在
     *    Wi-Fi 休眠断连、或锁屏后 5G/2.4G/Mesh 切换 BSSID 时直接把 adb_wifi_enabled 写 0。
     * ② 保护边界：仅在无线调试当前处于开启状态、且 KeepAlivePolicy 裁决拦截时介入；
     *    若当前处于 Wi-Fi 已连接但仅 BSSID 变化（漫游场景）且开启了 allowBssidRoam，
     *    则同步刷新 mAdbConnectionInfo 中的 BSSID 字段并放行，避免后续重复触发；
     *    若为断连/空 BSSID，则直接吞掉本次广播防止关闭无线调试。
     * ③ 兜底策略：若某些 ROM 重命名内部类或混淆导致该 Hook 未命中，下方 SettingsProvider
     *    的 mutateGlobalSetting Hook 仍会拦截其对 adb_wifi_enabled=0 的写入。
     */
    private fun hookAdbWifiReceiver(cl: ClassLoader) {
        val receiverClass = XposedHelpers.findClassIfExists(
            "com.android.server.adb.AdbDebuggingManager\$AdbDebuggingHandler\$1",
            cl,
        )
        if (receiverClass == null) {
            XposedEntry.log("AdbDebuggingHandler$1 not found (will rely on SettingsProvider guard)")
            return
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                receiverClass,
                "onReceive",
                Context::class.java,
                Intent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctx = (param.args.getOrNull(0) as? Context) ?: systemContext ?: return
                        val intent = (param.args.getOrNull(1) as? Intent) ?: return
                        bindSystemContext(ctx)

                        if (!isWirelessAdbEnabled(ctx)) return
                        val cfg = currentConfig
                        if (!cfg.guardEnabled) return

                        val action = intent.action ?: return
                        val screenOn = isScreenInteractive(ctx)
                        val decision = KeepAlivePolicy.evaluateDisable(
                            config = cfg,
                            req = KeepAlivePolicy.DisableRequest(
                                callerPackage = "android",
                                callingUid = 1000,
                                isScreenInteractive = screenOn,
                                internalBypass = false,
                                nowElapsedMs = SystemClock.elapsedRealtime(),
                                screenOffDeadlineElapsedMs = screenOffDeadlineElapsedMs,
                                sourceReason = "AdbDebuggingManager:$action",
                            ),
                        )
                        if (decision != KeepAlivePolicy.DisableDecision.BLOCK_KEEP_ALIVE) {
                            return
                        }

                        if (action == WifiManager.WIFI_STATE_CHANGED_ACTION) {
                            val wifiState = intent.getIntExtra(
                                WifiManager.EXTRA_WIFI_STATE,
                                WifiManager.WIFI_STATE_DISABLED,
                            )
                            if (wifiState == WifiManager.WIFI_STATE_DISABLED) {
                                // 亮屏时用户手动关闭 Wi-Fi 应放行，锁屏/后台休眠导致的关闭则拦截
                                if (screenOn && cfg.allowManualCloseWhenScreenOn) return
                                param.result = null
                                recordEvent(
                                    action = GuardEvent.ACTION_BLOCKED,
                                    caller = "AdbDebuggingManager",
                                    detail = "拦截 Wi-Fi 关闭触发的无线调试关闭",
                                )
                            }
                            return
                        }

                        if (action == WifiManager.NETWORK_STATE_CHANGED_ACTION) {
                            @Suppress("DEPRECATION")
                            val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
                            val connected = netInfo != null && netInfo.isConnected
                            if (!connected) {
                                param.result = null
                                recordEvent(
                                    action = GuardEvent.ACTION_BLOCKED,
                                    caller = "AdbDebuggingManager",
                                    detail = "拦截 Wi-Fi 休眠/断连触发的无线调试关闭",
                                )
                                return
                            }

                            // Wi-Fi 仍处于连接态，检查是否发生 2.4G/5G/Mesh BSSID 漫游
                            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                            @Suppress("DEPRECATION")
                            val wifiInfo = wm?.connectionInfo
                            val newBssid = wifiInfo?.bssid
                            if (wifiInfo == null || wifiInfo.networkId == -1 || newBssid.isNullOrBlank()) {
                                param.result = null
                                recordEvent(
                                    action = GuardEvent.ACTION_BLOCKED,
                                    caller = "AdbDebuggingManager",
                                    detail = "拦截 Wi-Fi BSSID 暂时为空引发的无线调试关闭",
                                )
                                return
                            }

                            if (cfg.allowBssidRoam && tryUpdateAdbConnectionBssid(param.thisObject, newBssid)) {
                                // 更新 BSSID 后原方法对比将相等，不会关闭无线调试
                                recordEvent(
                                    action = GuardEvent.ACTION_ROAM_KEPT,
                                    caller = "AdbDebuggingManager",
                                    detail = "Wi-Fi BSSID 漫游至 $newBssid，已同步保持无线调试",
                                )
                            } else {
                                param.result = null
                                recordEvent(
                                    action = GuardEvent.ACTION_BLOCKED,
                                    caller = "AdbDebuggingManager",
                                    detail = "拦截 Wi-Fi 切换触发的无线调试关闭",
                                )
                            }
                        }
                    }
                },
            )
            updateState { it.copy(wifiReceiverHooked = true) }
            XposedEntry.log("Hooked AdbDebuggingHandler$1.onReceive")
        }.onFailure { XposedEntry.log("Failed to hook AdbDebuggingHandler$1.onReceive", it) }
    }

    /**
     * 尝试把 AdbDebuggingManager.mAdbConnectionInfo 中记录的旧 BSSID 更新为漫游后的新 BSSID。
     * 返回 true 表示确认发生了 BSSID 变化并已成功同步。
     */
    private fun tryUpdateAdbConnectionBssid(receiverObj: Any, newBssid: String): Boolean {
        return runCatching {
            val handler = XposedHelpers.getObjectField(receiverObj, "this$1") ?: return false
            val manager = XposedHelpers.getObjectField(handler, "this$0") ?: return false
            val connInfo = XposedHelpers.getObjectField(manager, "mAdbConnectionInfo") ?: return false
            synchronized(connInfo) {
                val oldBssid = XposedHelpers.callMethod(connInfo, "getBSSID") as? String
                if (oldBssid == newBssid) return false
                XposedHelpers.setObjectField(connInfo, "mBssid", newBssid)
                true
            }
        }.getOrElse { false }
    }

    /**
     * Hook SettingsProvider.mutateGlobalSetting(...) 的全部重载。
     *
     * ① 解决场景：无论关闭指令来自 AOSP AdbDebuggingManager、ColorOS 省电/安全管家、
     *    还是未知后台组件，只要修改 Settings.Global.adb_wifi_enabled，必经此方法。
     * ② 保护边界：
     *    - 参数 args[0] = name, args[1] = value（经 RMX3800 SettingsProvider.apk smali 验证）；
     *    - 仅当 name == "adb_wifi_enabled" 时介入，对其它设置项零开销直接放行；
     *    - 写入 "1" 时不拦截，且若当前已熄屏并处于延迟关闭模式，则重新挂载倒计时；
     *    - 写入 "0" 或 null（删除）时交由 KeepAlivePolicy 判定：拦截则直接 param.result = false。
     * ③ 异常兜底：反射异常时绝不吞掉原方法，保证系统设置读写不崩溃。
     */
    fun tryInstallSettingsProviderHooks(cl: ClassLoader) {
        if (settingsProviderHooked.get()) return
        val providerClass = XposedHelpers.findClassIfExists(
            "com.android.providers.settings.SettingsProvider",
            cl,
        ) ?: return

        if (!settingsProviderHooked.compareAndSet(false, true)) return

        runCatching {
            val hooks = XposedBridge.hookAllMethods(
                providerClass,
                "mutateGlobalSetting",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val name = param.args.getOrNull(0) as? String ?: return
                        if (name != "adb_wifi_enabled") return

                        val providerCtx = runCatching {
                            XposedHelpers.callMethod(param.thisObject, "getContext") as? Context
                        }.getOrNull()
                        val ctx = providerCtx ?: systemContext
                        if (ctx != null) bindSystemContext(ctx)

                        val value = param.args.getOrNull(1) as? String
                        val isDisabling = value == "0" || value == null
                        val callingUid = Binder.getCallingUid()
                        val callerPkg = resolveCallerPackage(param.thisObject, ctx, callingUid)
                        val screenOn = ctx?.let { isScreenInteractive(it) } ?: true

                        if (!isDisabling) {
                            // 无线调试被开启：如果此时屏幕是关闭的（例如 MacroDroid 在锁屏下开启），按策略挂上倒计时
                            if (value == "1" && ctx != null && !screenOn) {
                                armScreenOffTimerIfNeeded(ctx, reason = "锁屏下开启无线调试")
                            }
                            return
                        }

                        val bypass = internalBypassThreadLocal.get() == true
                        val decision = KeepAlivePolicy.evaluateDisable(
                            config = currentConfig,
                            req = KeepAlivePolicy.DisableRequest(
                                callerPackage = callerPkg,
                                callingUid = callingUid,
                                isScreenInteractive = screenOn,
                                internalBypass = bypass,
                                nowElapsedMs = SystemClock.elapsedRealtime(),
                                screenOffDeadlineElapsedMs = screenOffDeadlineElapsedMs,
                                sourceReason = "SettingsProvider.mutateGlobalSetting",
                            ),
                        )

                        if (decision == KeepAlivePolicy.DisableDecision.BLOCK_KEEP_ALIVE) {
                            param.result = false
                            recordEvent(
                                action = GuardEvent.ACTION_BLOCKED,
                                caller = formatCaller(callerPkg, callingUid),
                                detail = "拦截写入 adb_wifi_enabled=$value",
                            )
                        } else {
                            // 放行关闭：取消未到期的锁屏倒计时，避免状态残留
                            if (ctx != null) cancelScreenOffTimer(ctx, logIfCanceled = false)
                            if (!bypass) {
                                recordEvent(
                                    action = GuardEvent.ACTION_ALLOWED,
                                    caller = formatCaller(callerPkg, callingUid),
                                    detail = "放行关闭无线调试（亮屏手动/已超截止期）",
                                )
                            }
                        }
                    }
                },
            )
            if (hooks.isNotEmpty()) {
                updateState { it.copy(settingsProviderHooked = true) }
                XposedEntry.log("Hooked SettingsProvider.mutateGlobalSetting (${hooks.size} overloads)")
            } else {
                settingsProviderHooked.set(false)
            }
        }.onFailure {
            settingsProviderHooked.set(false)
            XposedEntry.log("Failed to hook SettingsProvider.mutateGlobalSetting", it)
        }
    }

    private fun bindSystemContext(ctx: Context) {
        if (systemContext == null) {
            systemContext = ctx.applicationContext ?: ctx
        }
        if (!systemServicesBound.compareAndSet(false, true)) return

        val appCtx = systemContext ?: ctx
        reloadConfig(appCtx)
        loadExistingEvents(appCtx)

        // 1. 监听 Settings.Global.adbx_v2_config 变化：App 保存配置后 1ms 内热生效，无需重启
        runCatching {
            val uri = Settings.Global.getUriFor(AdbxContract.GLOBAL_KEY_CONFIG)
            appCtx.contentResolver.registerContentObserver(
                uri,
                false,
                object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        reloadConfig(appCtx)
                        // 配置切换后，如果当前正处于锁屏且无线调试开着，动态重算倒计时
                        if (!isScreenInteractive(appCtx) && isWirelessAdbEnabled(appCtx)) {
                            armScreenOffTimerIfNeeded(appCtx, reason = "配置热更新重算倒计时")
                        } else if (!currentConfig.guardEnabled ||
                            currentConfig.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF
                        ) {
                            cancelScreenOffTimer(appCtx, logIfCanceled = false)
                        }
                    }
                },
            )
        }.onFailure { XposedEntry.log("Failed to register config ContentObserver", it) }

        // 2. 注册系统级动态广播：锁屏/亮屏事件 + 延迟关闭闹钟 + 内部命令 + MacroDroid 外部广播
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM)
                addAction(AdbxContract.ACTION_INTERNAL_PING)
                addAction(AdbxContract.ACTION_INTERNAL_CLEAR_LOGS)
                addAction(AdbxContract.ACTION_INTERNAL_RELOAD_CONFIG)
                addAction(AdbxContract.ACTION_ENABLE_WIRELESS_ADB)
                addAction(AdbxContract.ACTION_DISABLE_WIRELESS_ADB)
                addAction(AdbxContract.ACTION_TOGGLE_WIRELESS_ADB)
                addAction(AdbxContract.ACTION_SET_WIRELESS_ADB)
                addAction(AdbxContract.ACTION_SET_KEEP_ALIVE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(systemEventReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(systemEventReceiver, filter)
            }
            updateState { it.copy(broadcastReceiverRegistered = true) }
            XposedEntry.log("Registered system_server broadcast receiver")
        }.onFailure { XposedEntry.log("Failed to register system_server receiver", it) }

        // 同步读取一次当前 AdbService 端口（若开机时无线调试已开启）
        queryLiveTlsPortFromAdbService()?.let { port ->
            if (port in 1024..65535) updateState { it.copy(liveTlsPort = port) }
        }
        publishState(appCtx)
    }

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (isWirelessAdbEnabled(context)) {
                        armScreenOffTimerIfNeeded(context, reason = "锁屏触发延迟关闭倒计时")
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    cancelScreenOffTimer(context, logIfCanceled = true)
                }
                AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM -> {
                    handleDelayedCloseAlarm(context)
                }
                AdbxContract.ACTION_INTERNAL_PING -> {
                    val nonce = intent.getStringExtra(AdbxContract.EXTRA_NONCE).orEmpty()
                    val port = queryLiveTlsPortFromAdbService() ?: stateSnapshot.liveTlsPort
                    updateState { it.copy(lastPingNonce = nonce, liveTlsPort = port) }
                }
                AdbxContract.ACTION_INTERNAL_RELOAD_CONFIG -> {
                    reloadConfig(context)
                }
                AdbxContract.ACTION_INTERNAL_CLEAR_LOGS -> {
                    eventBuffer.clear()
                    persistEvents(context)
                }
                AdbxContract.ACTION_ENABLE_WIRELESS_ADB,
                AdbxContract.ACTION_DISABLE_WIRELESS_ADB,
                AdbxContract.ACTION_TOGGLE_WIRELESS_ADB,
                AdbxContract.ACTION_SET_WIRELESS_ADB,
                AdbxContract.ACTION_SET_KEEP_ALIVE -> {
                    handleExternalAutomationBroadcast(context, intent)
                }
            }
        }
    }

    /**
     * 挂载 Doze 安全的锁屏延迟关闭闹钟。
     *
     * ① 解决场景：Handler.postDelayed 基于 uptimeMillis，设备进入深度休眠（Doze）后时钟停走，
     *    会导致倒计时严重漂移甚至永不触发。因此使用 AlarmManager.ELAPSED_REALTIME_WAKEUP
     *    + setExactAndAllowWhileIdle，确保黑屏休眠期仍按真实流逝时间准点关闭。
     * ② 保护边界：仅在 guardEnabled=true 且 closePolicy=DELAY_AFTER_SCREEN_OFF 时挂载；
     *    若已有旧闹钟会先覆盖（FLAG_UPDATE_CURRENT）。
     */
    private fun armScreenOffTimerIfNeeded(ctx: Context, reason: String) {
        val cfg = currentConfig
        val nowElapsed = SystemClock.elapsedRealtime()
        val deadlineElapsed = KeepAlivePolicy.computeScreenOffDeadline(cfg, nowElapsed)
        if (deadlineElapsed == null) {
            cancelScreenOffTimer(ctx, logIfCanceled = false)
            return
        }
        screenOffDeadlineElapsedMs = deadlineElapsed
        val deltaMs = (deadlineElapsed - nowElapsed).coerceAtLeast(1_000L)
        val deadlineEpoch = System.currentTimeMillis() + deltaMs

        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(ctx)
        if (am != null && pi != null) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadlineElapsed, pi)
            }.onFailure {
                // 极端环境下若 AlarmManager 失败，兜底使用 Handler（且 KeepAlivePolicy 也会按截止时间兜底放行）
                mainHandler.postDelayed({ handleDelayedCloseAlarm(ctx) }, deltaMs)
                XposedEntry.log("AlarmManager fallback to Handler", it)
            }
        } else {
            mainHandler.postDelayed({ handleDelayedCloseAlarm(ctx) }, deltaMs)
        }

        updateState { it.copy(screenOffDeadlineEpochMs = deadlineEpoch) }
        recordEvent(
            action = GuardEvent.ACTION_TIMER_ARMED,
            caller = "system_server",
            detail = "$reason：${cfg.screenOffDelayMinutes} 分钟后自动关闭",
        )
    }

    private fun cancelScreenOffTimer(ctx: Context, logIfCanceled: Boolean) {
        val hadTimer = screenOffDeadlineElapsedMs != null
        screenOffDeadlineElapsedMs = null
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(ctx)
        if (am != null && pi != null) {
            runCatching { am.cancel(pi) }
        }
        if (stateSnapshot.screenOffDeadlineEpochMs != 0L) {
            updateState { it.copy(screenOffDeadlineEpochMs = 0L) }
        }
        if (hadTimer && logIfCanceled) {
            recordEvent(
                action = GuardEvent.ACTION_TIMER_CANCELED,
                caller = "system_server",
                detail = "屏幕已点亮，取消锁屏自动关闭倒计时",
            )
        }
    }

    private fun handleDelayedCloseAlarm(ctx: Context) {
        val deadline = screenOffDeadlineElapsedMs ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        // 防提前误触发（允许 2 秒系统唤醒抖动）
        if (nowElapsed + 2_000L < deadline) return

        screenOffDeadlineElapsedMs = null
        updateState { it.copy(screenOffDeadlineEpochMs = 0L) }

        if (isScreenInteractive(ctx)) {
            return
        }
        if (!isWirelessAdbEnabled(ctx)) {
            return
        }
        if (!currentConfig.guardEnabled || currentConfig.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF) {
            return
        }

        setWirelessAdbWithBypass(ctx, enabled = false)
        recordEvent(
            action = GuardEvent.ACTION_DELAYED_CLOSE,
            caller = "system_server",
            detail = "锁屏延迟 ${currentConfig.screenOffDelayMinutes} 分钟已到期，自动关闭无线调试",
        )
    }

    /**
     * 在 system_server 内直接响应 MacroDroid / Tasker / adb am broadcast 外部自动化广播。
     */
    private fun handleExternalAutomationBroadcast(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        val source = intent.getStringExtra(AdbxContract.EXTRA_SOURCE).orEmpty().ifBlank { "ExternalBroadcast" }
        val token = intent.getStringExtra(AdbxContract.EXTRA_TOKEN)

        // 来自 App 自身显式内部测试/快捷操作或已通过广播策略校验
        val isInternalSource = source == "adbx_ui" || source == "adbx_tile"
        if (!isInternalSource && !KeepAlivePolicy.verifyBroadcastAccess(currentConfig, token)) {
            recordEvent(
                action = GuardEvent.ACTION_BROADCAST_DENIED,
                caller = source,
                detail = "拒绝广播 $action（未开启外部广播控制或 Token 不匹配）",
            )
            return
        }

        when (action) {
            AdbxContract.ACTION_ENABLE_WIRELESS_ADB -> {
                applyOptionalDelayOverride(ctx, intent)
                setWirelessAdbWithBypass(ctx, enabled = true)
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播开启无线调试")
            }
            AdbxContract.ACTION_DISABLE_WIRELESS_ADB -> {
                cancelScreenOffTimer(ctx, logIfCanceled = false)
                setWirelessAdbWithBypass(ctx, enabled = false)
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播关闭无线调试")
            }
            AdbxContract.ACTION_TOGGLE_WIRELESS_ADB -> {
                val target = !isWirelessAdbEnabled(ctx)
                if (!target) cancelScreenOffTimer(ctx, logIfCanceled = false)
                setWirelessAdbWithBypass(ctx, enabled = target)
                recordEvent(
                    GuardEvent.ACTION_BROADCAST_EXEC,
                    source,
                    if (target) "广播切换：已开启无线调试" else "广播切换：已关闭无线调试",
                )
            }
            AdbxContract.ACTION_SET_WIRELESS_ADB -> {
                @Suppress("DEPRECATION")
                val raw = intent.extras?.get(AdbxContract.EXTRA_ENABLED)
                val target = KeepAlivePolicy.parseFlexibleBoolean(raw)
                if (target == null) {
                    recordEvent(
                        GuardEvent.ACTION_BROADCAST_DENIED,
                        source,
                        "SET_WIRELESS_ADB 缺少有效 enabled 参数",
                    )
                    return
                }
                if (target) applyOptionalDelayOverride(ctx, intent)
                else cancelScreenOffTimer(ctx, logIfCanceled = false)
                setWirelessAdbWithBypass(ctx, enabled = target)
                recordEvent(
                    GuardEvent.ACTION_BROADCAST_EXEC,
                    source,
                    if (target) "广播设置无线调试 = 开启" else "广播设置无线调试 = 关闭",
                )
            }
            AdbxContract.ACTION_SET_KEEP_ALIVE -> {
                @Suppress("DEPRECATION")
                val enabledRaw = intent.extras?.get(AdbxContract.EXTRA_ENABLED)
                val enabledOverride = KeepAlivePolicy.parseFlexibleBoolean(enabledRaw)
                val delayMinutes = parseDelayExtra(intent)

                var next = currentConfig
                if (enabledOverride != null) {
                    next = next.copy(guardEnabled = enabledOverride)
                }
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
                currentConfig = next
                writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_CONFIG, next.encode())
                if (!isScreenInteractive(ctx) && isWirelessAdbEnabled(ctx)) {
                    armScreenOffTimerIfNeeded(ctx, reason = "广播更新延迟策略")
                } else if (!next.guardEnabled || next.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF) {
                    cancelScreenOffTimer(ctx, logIfCanceled = false)
                }
                val summary = if (!next.guardEnabled) {
                    "已暂停锁屏保护"
                } else if (next.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE) {
                    "策略=永不自动关闭"
                } else {
                    "策略=锁屏 ${next.screenOffDelayMinutes} 分钟后关闭"
                }
                recordEvent(GuardEvent.ACTION_BROADCAST_EXEC, source, "广播更新保活策略：$summary")
            }
        }
    }

    private fun applyOptionalDelayOverride(ctx: Context, intent: Intent) {
        val delayMinutes = parseDelayExtra(intent) ?: return
        val next = if (delayMinutes <= 0) {
            currentConfig.copy(guardEnabled = true, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        } else {
            currentConfig.copy(
                guardEnabled = true,
                closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                screenOffDelayMinutes = delayMinutes,
            )
        }.normalized()
        currentConfig = next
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

    private fun setWirelessAdbWithBypass(ctx: Context, enabled: Boolean) {
        internalBypassThreadLocal.set(true)
        try {
            Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", if (enabled) 1 else 0)
        } catch (t: Throwable) {
            XposedEntry.log("setWirelessAdbWithBypass($enabled) failed", t)
        } finally {
            internalBypassThreadLocal.set(false)
        }
    }

    private fun buildAlarmPendingIntent(ctx: Context): PendingIntent? = runCatching {
        val intent = Intent(AdbxContract.ACTION_INTERNAL_DELAYED_CLOSE_ALARM)
        PendingIntent.getBroadcast(
            ctx,
            0xADB2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }.getOrNull()

    private fun reloadConfig(ctx: Context) {
        val raw = runCatching {
            Settings.Global.getString(ctx.contentResolver, AdbxContract.GLOBAL_KEY_CONFIG)
        }.getOrNull()
        currentConfig = AdbxConfig.decode(raw)
    }

    private fun loadExistingEvents(ctx: Context) {
        val raw = runCatching {
            Settings.Global.getString(ctx.contentResolver, AdbxContract.GLOBAL_KEY_EVENTS)
        }.getOrNull()
        val existing = GuardEvent.decodeList(raw)
        if (existing.isNotEmpty() && eventBuffer.isEmpty()) {
            eventBuffer.addAll(existing)
        }
    }

    private fun queryLiveTlsPortFromAdbService(): Int? {
        val svc = adbServiceInstance ?: return null
        return runCatching {
            val port = XposedHelpers.callMethod(svc, "getAdbWirelessPort") as? Int ?: 0
            if (port in 1024..65535) port else 0
        }.getOrNull()
    }

    private fun isWirelessAdbEnabled(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrDefault(false)

    private fun isScreenInteractive(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive ?: true
    }.getOrDefault(true)

    private fun resolveCallerPackage(providerObj: Any, ctx: Context?, uid: Int): String {
        val fromProvider = runCatching {
            XposedHelpers.callMethod(providerObj, "getCallingPackage") as? String
        }.getOrNull()
        if (!fromProvider.isNullOrBlank()) return fromProvider

        if (uid == 1000) return "android"
        if (uid == 2000) return "com.android.shell"
        if (uid == 0) return ""
        return runCatching {
            ctx?.packageManager?.getPackagesForUid(uid)?.firstOrNull().orEmpty()
        }.getOrDefault("")
    }

    private fun formatCaller(pkg: String, uid: Int): String =
        if (pkg.isBlank()) "uid:$uid" else "$pkg($uid)"

    private fun updateState(transform: (HookStateSnapshot) -> HookStateSnapshot) {
        stateSnapshot = transform(stateSnapshot).copy(
            bootId = BootId.current(),
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        systemContext?.let { publishState(it) }
    }

    private fun publishState(ctx: Context) {
        writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_HOOK_STATE, stateSnapshot.encode())
    }

    private fun recordEvent(action: String, caller: String, detail: String) {
        val ctx = systemContext
        val screenOn = ctx?.let { isScreenInteractive(it) } ?: true
        eventBuffer.add(
            GuardEvent(
                timestampMs = System.currentTimeMillis(),
                action = action,
                caller = caller,
                detail = detail,
                screenOn = screenOn,
            ),
        )
        while (eventBuffer.size > GuardEvent.MAX_EVENTS) {
            eventBuffer.removeAt(0)
        }
        if (ctx != null) persistEvents(ctx)
    }

    private fun persistEvents(ctx: Context) {
        writeGlobalStringSafely(ctx, AdbxContract.GLOBAL_KEY_EVENTS, GuardEvent.encodeList(eventBuffer.toList()))
    }

    private fun writeGlobalStringSafely(ctx: Context, key: String, value: String) {
        val identity = Binder.clearCallingIdentity()
        try {
            Settings.Global.putString(ctx.contentResolver, key, value)
        } catch (t: Throwable) {
            XposedEntry.log("writeGlobalStringSafely($key) failed", t)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }
}
