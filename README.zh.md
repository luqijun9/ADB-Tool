# ADB Tool — 无线调试锁屏防关闭 & 自动化控制模块

基于 **Modern Xposed API 102 (`libxposed:api:102.0.0`)** + **Jetpack Compose + [suqi8/coui](https://github.com/suqi8/coui)（ColorOS 原生设计语言）** 完全重写的无线调试增强工具。

## 核心特性

- **Modern Xposed API 102 + 仅系统 Hook 变更时热重载**
  - 采用 `META-INF/xposed/{module.prop, java_init.list, scope.list}`（`minApiVersion=101` / `targetApiVersion=102` / `staticScope=true` / `exceptionMode=protective` / `autoHotReload=true`）。
  - 构建期对 `xposed/`、`core/` 与 `META-INF/xposed/` 计算 SHA-256 指纹写入 `BuildConfig.HOOK_FINGERPRINT` 与 Manifest `meta-data`；覆盖安装 APK 时在 `onHotReloading()` 自动比对：
    - **仅改动 UI / 资源**：返回 `false` 跳过热重载，避免向 `system_server` 重复映射匿名 DEX 造成内存累积；
    - **改动系统 Hook 逻辑**：平滑热重载、跨 ClassLoader 保留上下文/定时截止状态，并自动 `unhook` 废弃旧句柄，无需重启手机。
- **锁屏防关闭与自定义延迟关闭**
  - 双层拦截 `AdbDebuggingManager$AdbDebuggingHandler$1.onReceive`（Wi-Fi 休眠断连 & 2.4G/5G/Mesh BSSID 漫游保活）与 `SettingsProvider.mutateGlobalSetting`（全局拦截系统/OEM 写入 `adb_wifi_enabled = 0`）。
  - 基于 Doze 安全的 `AlarmManager.ELAPSED_REALTIME_WAKEUP` (`setExactAndAllowWhileIdle`) 实现精确锁屏倒计时（`15 / 30 / 60 / 120 分钟`、自定义 `1–1440 分钟` 或 `永不自动关闭`），亮屏自动取消倒计时并放行手动关闭。
- **零后台外部广播控制（MacroDroid / Tasker）**
  - 常规开关无线调试与调整锁屏策略的广播**直接发给包名 `android`（或留空）**，直达 `system_server` 动态接收器，**即使 ADB Tool 不在后台运行/被强停/被 ColorOS 冻结也能 <1ms 生效**。
  - 固定 TCP 端口切换（涉及 Root 重启 `adbd`）可显式发给 `top.cbug.adbx`，由系统按需拉起后台协程完成。
- **精准地址复制、固定 TCP 端口与通知栏磁贴**
  - 结合 `AdbService.getAdbWirelessPort()`、`ss -tlnp` 实测 `adbd` 监听端口与 `ConnectivityManager.LinkProperties` IPv4，准确区分实时 TLS 端口与固定 TCP 端口。

## MacroDroid 广播配置速查

| Action | 目标包名（Package） | 说明 / Extra |
| :--- | :--- | :--- |
| `top.cbug.adbx.action.ENABLE_WIRELESS_ADB` | `android`（推荐，零后台） | 开启无线调试；可选 `delay_minutes(Int)`, `token` |
| `top.cbug.adbx.action.DISABLE_WIRELESS_ADB` | `android`（推荐，零后台） | 关闭无线调试（始终放行）；可选 `token` |
| `top.cbug.adbx.action.TOGGLE_WIRELESS_ADB` | `android`（推荐，零后台） | 切换无线调试开关；可选 `token` |
| `top.cbug.adbx.action.SET_WIRELESS_ADB` | `android`（推荐，零后台） | 必填 `enabled(Boolean/Int/String)`；可选 `delay_minutes`, `token` |
| `top.cbug.adbx.action.SET_KEEP_ALIVE` | `android`（推荐，零后台） | 动态修改延迟策略：`enabled`, `delay_minutes(<=0 为永不自动关闭)` |
| `top.cbug.adbx.action.ENABLE_FIXED_TCP` | `top.cbug.adbx`（显式拉起） | 开启固定 TCP 端口；可选 `port(Int, 默认 5555)`, `token` |
| `top.cbug.adbx.action.DISABLE_FIXED_TCP` | `top.cbug.adbx`（显式拉起） | 关闭固定 TCP 端口切回 TLS；可选 `token` |
