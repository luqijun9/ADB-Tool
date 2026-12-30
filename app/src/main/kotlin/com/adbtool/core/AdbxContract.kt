package com.adbtool.core

/**
 * ADB Tool 统一跨进程契约（App ↔ system_server API 102 Hook ↔ MacroDroid/Tasker 广播接口）。
 */
object AdbxContract {
    const val PACKAGE_NAME = "com.adbtool"
    const val SYSTEM_PACKAGE = "android"
    const val TAG = "ADBTool"

    /** AndroidManifest.xml 中写入的系统 Hook 指纹 meta-data 键名（供 onHotReloading 比对） */
    const val META_HOOK_FINGERPRINT = "com.adbtool.hook_fingerprint"

    /** 同签名内部命令权限（仅 ADB Tool 自身可发送内部配置/清日志/控制广播） */
    const val PERMISSION_INTERNAL_CMD = "com.adbtool.permission.INTERNAL_CMD"

    // ---------------- Settings.Global 统一 IPC 键 ----------------
    /** 持久化用户配置（Base64 URL-safe 编码，原生跨重启持久化） */
    const val GLOBAL_KEY_CONFIG = "adbx_v2_config"

    /** system_server Hook 实时状态快照（含 bootId、API 版本、指纹、热重载次数、TLS 端口、截止时间） */
    const val GLOBAL_KEY_HOOK_STATE = "adbx_v2_hook_state"

    /** system_server Hook 写入的最近拦截/自动化事件环形日志 */
    const val GLOBAL_KEY_EVENTS = "adbx_v2_events"

    /** system_server Hook 实时同步的已配对无线调试设备列表（Base64 URL-safe 编码） */
    const val GLOBAL_KEY_PAIRED_DEVICES = "adbx_v2_paired_devices"

    // ---------------- 对外开放的自动化广播（MacroDroid / Tasker / adb am broadcast） ----------------
    // 常规开关与策略类推荐发给包名 `android`（或留空），直达 system_server，无需 ADB Tool 在后台运行；
    // 固定 TCP 端口类涉及重启 adbd，推荐显式发给包名 `com.adbtool` 由后台 Root 协程执行。
    const val ACTION_ENABLE_WIRELESS_ADB = "com.adbtool.action.ENABLE_WIRELESS_ADB"
    const val ACTION_DISABLE_WIRELESS_ADB = "com.adbtool.action.DISABLE_WIRELESS_ADB"
    const val ACTION_TOGGLE_WIRELESS_ADB = "com.adbtool.action.TOGGLE_WIRELESS_ADB"
    const val ACTION_SET_WIRELESS_ADB = "com.adbtool.action.SET_WIRELESS_ADB"
    const val ACTION_SET_KEEP_ALIVE = "com.adbtool.action.SET_KEEP_ALIVE"
    const val ACTION_ENABLE_FIXED_TCP = "com.adbtool.action.ENABLE_FIXED_TCP"
    const val ACTION_DISABLE_FIXED_TCP = "com.adbtool.action.DISABLE_FIXED_TCP"

    // ---------------- 内部控制广播（签名权限保护，直达 system_server） ----------------
    const val ACTION_INTERNAL_PING = "com.adbtool.internal.PING"
    const val ACTION_INTERNAL_SAVE_CONFIG = "com.adbtool.internal.SAVE_CONFIG"
    const val ACTION_INTERNAL_SET_WIRELESS = "com.adbtool.internal.SET_WIRELESS"
    const val ACTION_INTERNAL_CLEAR_LOGS = "com.adbtool.internal.CLEAR_LOGS"
    const val ACTION_INTERNAL_RELOAD_CONFIG = "com.adbtool.internal.RELOAD_CONFIG"
    const val ACTION_INTERNAL_DELAYED_CLOSE_ALARM = "com.adbtool.internal.DELAYED_CLOSE_ALARM"
    const val ACTION_INTERNAL_UNPAIR_DEVICE = "com.adbtool.internal.UNPAIR_DEVICE"
    const val ACTION_INTERNAL_OPEN_WIRELESS_SETTINGS = "com.adbtool.internal.OPEN_WIRELESS_SETTINGS"

    // ---------------- 广播 Extra 键名 ----------------
    const val EXTRA_ENABLED = "enabled"
    const val EXTRA_FORCE_REFRESH = "force_refresh"
    const val EXTRA_DELAY_MINUTES = "delay_minutes"
    const val EXTRA_PORT = "port"
    const val EXTRA_MODE = "mode"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_NONCE = "nonce"
    const val EXTRA_SOURCE = "source"
    const val EXTRA_CONFIG_B64 = "config_b64"
    const val EXTRA_FINGERPRINT = "fingerprint"
}
