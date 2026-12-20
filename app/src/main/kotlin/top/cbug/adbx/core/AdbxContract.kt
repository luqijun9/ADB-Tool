package top.cbug.adbx.core

/**
 * ADB Tool 统一跨进程契约（App ↔ system_server API 102 Hook ↔ MacroDroid/Tasker 广播接口）。
 */
object AdbxContract {
    const val PACKAGE_NAME = "top.cbug.adbx"
    const val SYSTEM_PACKAGE = "android"
    const val TAG = "ADBTool"

    /** AndroidManifest.xml 中写入的系统 Hook 指纹 meta-data 键名（供 onHotReloading 比对） */
    const val META_HOOK_FINGERPRINT = "top.cbug.adbx.hook_fingerprint"

    /** 同签名内部命令权限（仅 ADB Tool 自身可发送内部配置/清日志/控制广播） */
    const val PERMISSION_INTERNAL_CMD = "top.cbug.adbx.permission.INTERNAL_CMD"

    // ---------------- Settings.Global 统一 IPC 键 ----------------
    /** 持久化用户配置（Base64 URL-safe 编码，原生跨重启持久化） */
    const val GLOBAL_KEY_CONFIG = "adbx_v2_config"

    /** system_server Hook 实时状态快照（含 bootId、API 版本、指纹、热重载次数、TLS 端口、截止时间） */
    const val GLOBAL_KEY_HOOK_STATE = "adbx_v2_hook_state"

    /** system_server Hook 写入的最近拦截/自动化事件环形日志 */
    const val GLOBAL_KEY_EVENTS = "adbx_v2_events"

    // ---------------- 对外开放的自动化广播（MacroDroid / Tasker / adb am broadcast） ----------------
    // 常规开关与策略类推荐发给包名 `android`（或留空），直达 system_server，无需 ADB Tool 在后台运行；
    // 固定 TCP 端口类涉及重启 adbd，推荐显式发给包名 `top.cbug.adbx` 由后台 Root 协程执行。
    const val ACTION_ENABLE_WIRELESS_ADB = "top.cbug.adbx.action.ENABLE_WIRELESS_ADB"
    const val ACTION_DISABLE_WIRELESS_ADB = "top.cbug.adbx.action.DISABLE_WIRELESS_ADB"
    const val ACTION_TOGGLE_WIRELESS_ADB = "top.cbug.adbx.action.TOGGLE_WIRELESS_ADB"
    const val ACTION_SET_WIRELESS_ADB = "top.cbug.adbx.action.SET_WIRELESS_ADB"
    const val ACTION_SET_KEEP_ALIVE = "top.cbug.adbx.action.SET_KEEP_ALIVE"
    const val ACTION_ENABLE_FIXED_TCP = "top.cbug.adbx.action.ENABLE_FIXED_TCP"
    const val ACTION_DISABLE_FIXED_TCP = "top.cbug.adbx.action.DISABLE_FIXED_TCP"

    // ---------------- 内部控制广播（签名权限保护，直达 system_server） ----------------
    const val ACTION_INTERNAL_PING = "top.cbug.adbx.internal.PING"
    const val ACTION_INTERNAL_SAVE_CONFIG = "top.cbug.adbx.internal.SAVE_CONFIG"
    const val ACTION_INTERNAL_SET_WIRELESS = "top.cbug.adbx.internal.SET_WIRELESS"
    const val ACTION_INTERNAL_CLEAR_LOGS = "top.cbug.adbx.internal.CLEAR_LOGS"
    const val ACTION_INTERNAL_RELOAD_CONFIG = "top.cbug.adbx.internal.RELOAD_CONFIG"
    const val ACTION_INTERNAL_DELAYED_CLOSE_ALARM = "top.cbug.adbx.internal.DELAYED_CLOSE_ALARM"

    // ---------------- 广播 Extra 键名 ----------------
    const val EXTRA_ENABLED = "enabled"
    const val EXTRA_DELAY_MINUTES = "delay_minutes"
    const val EXTRA_PORT = "port"
    const val EXTRA_MODE = "mode"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_NONCE = "nonce"
    const val EXTRA_SOURCE = "source"
    const val EXTRA_CONFIG_B64 = "config_b64"
}
