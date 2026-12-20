# ADB_X v2 — 无线调试锁屏防关闭 & 自动化控制模块

基于 **Jetpack Compose + [suqi8/coui](https://github.com/suqi8/coui)（ColorOS 原生设计语言）** 完全重写的轻量级 LSPosed + Root 无线调试增强工具。

## 核心功能

- **锁屏防关闭与自定义延迟关闭**
  - 在 `system_server` 中双层拦截：
    1. `AdbDebuggingManager$AdbDebuggingHandler$1.onReceive`：处理锁屏 Doze 引起的 Wi-Fi 短暂休眠/断连，以及 2.4G/5G/Mesh 路由 BSSID 漫游（漫游时同步更新 BSSID，保持无线调试不断线）。
    2. `SettingsProvider.mutateGlobalSetting`：全局拦截所有后台/OEM 省电安全服务将 `adb_wifi_enabled` 写为 `0` 的行为；亮屏状态下主动在系统设置/快捷磁贴/Shell 中手动关闭时自动放行。
  - 基于 Doze 安全的 `AlarmManager.ELAPSED_REALTIME_WAKEUP` (`setExactAndAllowWhileIdle`) 实现精确的锁屏延迟关闭（支持 15/30/60/120 分钟、自定义 1–1440 分钟或永不自动关闭），亮屏自动取消倒计时。
- **外部自动化广播接口（MacroDroid / Tasker / Shell）**
  - LSPosed 生效时直接在 `system_server` 响应广播，即使 App 被 ColorOS 墓碑/冻结也能 <1ms 生效；未激活 LSPosed 时自动降级由 App 侧通过 Root 兜底。
  - 支持可选安全校验密钥（`token`），App 内置全部 Action 说明、一键复制与本机测试按钮。
- **优化的连接地址复制 & 固定 TCP 端口**
  - 结合 `AdbService.getAdbWirelessPort()`、`ss -tlnp` 实测 `adbd` 监听端口、`ConnectivityManager.LinkProperties` 局域网 IPv4，精准区分并展示真实 TLS 端口与固定 TCP 端口。
  - 固定 TCP 端口切换严格校验 `getprop service.adb.tcp.port` 与 `ss -tlnp` 真实监听状态，绝不虚报成功。
- **下拉通知栏快捷磁贴 & 实时审计日志**
  - 提供系统 Quick Settings Tile 一键开关无线调试；
  - 实时展示最近 40 条来自 `system_server` 的拦截、漫游保活、定时关闭与广播执行审计记录（含调用方包名/UID 与亮锁屏状态）。

## 启用方式

1. 安装本 APK（需 Root 权限，建议 KernelSU / Magisk）。
2. 在 **LSPosed 管理器** 中启用 **ADB_X**，作用域仅勾选 **系统框架 (`android`)**，重启手机生效。
3. 打开 **ADB_X**，在「无线调试」页确认 LSPosed Hook 心跳与 Root 权限均正常，配置你的锁屏延迟关闭时长即可。

## MacroDroid / Tasker 广播接口清单

目标类型选择 **广播（Broadcast）**，可选附加 String Extra `token`（若你在 App 内设置了安全密钥）：

| Action | 说明 | 可选 / 必填 Extra |
| :--- | :--- | :--- |
| `top.cbug.adbx.action.ENABLE_WIRELESS_ADB` | 开启无线调试 | 可选：`delay_minutes` (Int) 覆盖本次锁屏延迟 |
| `top.cbug.adbx.action.DISABLE_WIRELESS_ADB` | 关闭无线调试（始终放行） | 无 |
| `top.cbug.adbx.action.TOGGLE_WIRELESS_ADB` | 切换无线调试开关 | 无 |
| `top.cbug.adbx.action.SET_WIRELESS_ADB` | 参数化设置开关 | 必填：`enabled` (Boolean/Int/String)；可选：`delay_minutes` |
| `top.cbug.adbx.action.SET_KEEP_ALIVE` | 动态调整锁屏延迟策略 | `enabled` (Boolean)，`delay_minutes` (Int，`<=0` 为永不自动关闭) |
| `top.cbug.adbx.action.ENABLE_FIXED_TCP` | 开启固定 TCP 端口模式 | 可选：`port` (Int，默认 5555)；建议显式填包名 `top.cbug.adbx` |
| `top.cbug.adbx.action.DISABLE_FIXED_TCP` | 关闭固定 TCP 切回 TLS | 建议显式填包名 `top.cbug.adbx` |
