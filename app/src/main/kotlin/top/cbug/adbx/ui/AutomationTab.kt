package top.cbug.adbx.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.SmallTitle
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.cbug.adbx.automation.BroadcastCommandBuilder
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract
import top.cbug.adbx.data.LiveAdbState

private data class BroadcastActionDoc(
    val title: String,
    val action: String,
    val extrasHint: String,
    val shellCommand: String,
    val buildTestIntent: (AdbxConfig) -> Intent,
)

@Composable
fun AutomationTab(
    contentPadding: PaddingValues,
    config: AdbxConfig,
    liveState: LiveAdbState,
    onUpdateConfig: ((AdbxConfig) -> AdbxConfig) -> Unit,
    onCopy: (label: String, text: String, feedback: String) -> Unit,
    onShowTip: (String) -> Unit,
    onAfterTestBroadcast: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showTokenDialog by remember { mutableStateOf(false) }

    val docs = remember(config.fixedTcpPort, config.broadcastToken) {
        val tlsTargetPkg = AdbxContract.SYSTEM_PACKAGE
        listOf(
            BroadcastActionDoc(
                title = "开启无线调试",
                action = AdbxContract.ACTION_ENABLE_WIRELESS_ADB,
                extrasHint = "零后台直达 system_server｜可选 extra：delay_minutes(Int), token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_ENABLE_WIRELESS_ADB,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_ENABLE_WIRELESS_ADB).apply {
                        setPackage(tlsTargetPkg)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "关闭无线调试",
                action = AdbxContract.ACTION_DISABLE_WIRELESS_ADB,
                extrasHint = "始终放行，不受锁屏防关闭拦截｜可选 extra：token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_DISABLE_WIRELESS_ADB,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_DISABLE_WIRELESS_ADB).apply {
                        setPackage(tlsTargetPkg)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "切换无线调试开关",
                action = AdbxContract.ACTION_TOGGLE_WIRELESS_ADB,
                extrasHint = "当前开则关，当前关则开｜可选 extra：token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_TOGGLE_WIRELESS_ADB,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_TOGGLE_WIRELESS_ADB).apply {
                        setPackage(tlsTargetPkg)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "统一设置开关（参数化）",
                action = AdbxContract.ACTION_SET_WIRELESS_ADB,
                extrasHint = "必填 extra：enabled=true/false（兼容 1/0）｜可选 delay_minutes, token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_SET_WIRELESS_ADB,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_SET_WIRELESS_ADB).apply {
                        setPackage(tlsTargetPkg)
                        putExtra(AdbxContract.EXTRA_ENABLED, true)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "动态调整锁屏延迟策略",
                action = AdbxContract.ACTION_SET_KEEP_ALIVE,
                extrasHint = "extra：enabled(Boolean), delay_minutes(Int, <=0 表示永不自动关闭), token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_SET_KEEP_ALIVE,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_SET_KEEP_ALIVE).apply {
                        setPackage(tlsTargetPkg)
                        putExtra(AdbxContract.EXTRA_ENABLED, true)
                        putExtra(AdbxContract.EXTRA_DELAY_MINUTES, 30)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "开启固定 TCP 端口",
                action = AdbxContract.ACTION_ENABLE_FIXED_TCP,
                extrasHint = "包名需填 ${AdbxContract.PACKAGE_NAME}（走 Root 重启 adbd）｜可选 port(Int, 默认 ${config.fixedTcpPort}), token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_ENABLE_FIXED_TCP,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_ENABLE_FIXED_TCP).apply {
                        setPackage(AdbxContract.PACKAGE_NAME)
                        putExtra(AdbxContract.EXTRA_PORT, cfg.fixedTcpPort)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
            BroadcastActionDoc(
                title = "关闭固定 TCP 端口",
                action = AdbxContract.ACTION_DISABLE_FIXED_TCP,
                extrasHint = "包名需填 ${AdbxContract.PACKAGE_NAME}（走 Root 切回 TLS 模式）｜可选 token",
                shellCommand = BroadcastCommandBuilder.buildShellCommand(
                    AdbxContract.ACTION_DISABLE_FIXED_TCP,
                    config,
                ),
                buildTestIntent = { cfg ->
                    Intent(AdbxContract.ACTION_DISABLE_FIXED_TCP).apply {
                        setPackage(AdbxContract.PACKAGE_NAME)
                        if (cfg.broadcastToken.isNotBlank()) putExtra(AdbxContract.EXTRA_TOKEN, cfg.broadcastToken)
                    }
                },
            ),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
    ) {
        item(key = "broadcast_config") {
            SmallTitle(text = "外部广播控制（MacroDroid / Tasker）")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            ) {
                SwitchPreference(
                    title = "允许外部广播控制",
                    summary = "直连 system_server：零 Root、即使 ADB Tool 被强行停止或冻结也能即时响应",
                    checked = liveState.hookAlive && config.broadcastControlEnabled,
                    enabled = liveState.hookAlive,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(broadcastControlEnabled = checked) }
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = "安全校验密钥（token）",
                    summary = if (config.broadcastToken.isBlank()) {
                        "未设置（任意应用发送上述广播均可生效，便于调试）"
                    } else {
                        "已启用密钥校验：发送广播时需附带字符串 extra token"
                    },
                    enabled = liveState.hookAlive,
                    endActions = {
                        Text(
                            text = if (config.broadcastToken.isBlank()) "免校验" else "已设置",
                            color = COUITheme.colorScheme.labelTertiary,
                            fontSize = 14.sp,
                        )
                    },
                    onClick = if (liveState.hookAlive) {
                        { showTokenDialog = true }
                    } else {
                        null
                    },
                )
            }
        }

        item(key = "macrodroid_guide") {
            SmallTitle(text = "自动化配置指南")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
                insideMargin = PaddingValues(16.dp),
            ) {
                Text(
                    text = "方式一：发送 Intent（推荐，免 Root）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = COUITheme.colorScheme.labelPrimary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "1. 在 MacroDroid / Tasker 选择「发送 Intent」\n" +
                        "2. 目标（Target）选择「广播（Broadcast）」\n" +
                        "3. 动作（Action）粘贴下方接口名，包名默认留空即可\n" +
                        "4. 仅固定 TCP 端口需填包名 ${AdbxContract.PACKAGE_NAME}（需 Root 重启 adbd）",
                    fontSize = 13.sp,
                    color = COUITheme.colorScheme.labelSecondary,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "方式二：Shell 命令（Root / Shizuku / Termux）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = COUITheme.colorScheme.labelPrimary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "点击下方「复制命令」可直接粘贴执行（不含 adb shell 前缀，已自动带入当前密钥与固定端口号）。",
                    fontSize = 13.sp,
                    color = COUITheme.colorScheme.labelSecondary,
                )
            }
        }

        item(key = "actions_title") {
            SmallTitle(text = "支持的广播 Action 清单")
        }

        items(docs.size, key = { docs[it].action }) { idx ->
            val doc = docs[idx]
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
                insideMargin = PaddingValues(16.dp),
            ) {
                Column {
                    Text(
                        text = doc.title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = COUITheme.colorScheme.labelPrimary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = doc.action,
                        fontSize = 12.sp,
                        color = COUITheme.colorScheme.primary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = doc.extrasHint,
                        fontSize = 12.sp,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(
                            text = "复制 Action",
                            onClick = { onCopy("Broadcast Action", doc.action, "已复制：${doc.action}") },
                            modifier = Modifier.weight(1.15f),
                        )
                        TextButton(
                            text = "复制命令",
                            onClick = {
                                onCopy("Shell Command", doc.shellCommand, "已复制命令：${doc.shellCommand}")
                            },
                            modifier = Modifier.weight(1f),
                        )
                        val isFixedTcpAction = doc.action == AdbxContract.ACTION_ENABLE_FIXED_TCP ||
                            doc.action == AdbxContract.ACTION_DISABLE_FIXED_TCP
                        val canTest = if (isFixedTcpAction) liveState.hasRoot else liveState.hookAlive
                        TextButton(
                            text = "测试",
                            enabled = canTest,
                            onClick = {
                                if (!config.broadcastControlEnabled) {
                                    onShowTip("请先开启「允许外部广播控制」")
                                    return@TextButton
                                }
                                context.sendBroadcast(doc.buildTestIntent(config))
                                onShowTip("已发送测试广播：${doc.title}")
                                scope.launch {
                                    delay(500)
                                    onAfterTestBroadcast()
                                }
                            },
                            modifier = Modifier.weight(0.75f),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
        }
    }

    TokenDialog(
        show = showTokenDialog,
        initialToken = config.broadcastToken,
        onDismiss = { showTokenDialog = false },
        onConfirm = { newToken ->
            onUpdateConfig { it.copy(broadcastToken = newToken) }
            showTokenDialog = false
        },
    )
}

@Composable
private fun TokenDialog(
    show: Boolean,
    initialToken: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(show, initialToken) { mutableStateOf(initialToken) }
    OverlayDialog(
        show = show,
        title = "广播校验密钥（token）",
        summary = "留空则免校验；设置后，发送 Intent 或 Shell 命令需附带 String extra：token = 密钥",
        onDismissRequest = onDismiss,
        content = {
            TextField(
                value = text,
                onValueChange = { text = it.take(64) },
                label = "输入密钥（留空表示关闭校验）",
                singleLine = true,
                showClearButton = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 16.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(16.dp))
                TextButton(
                    text = "保存",
                    onClick = { onConfirm(text.trim()) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        },
    )
}
