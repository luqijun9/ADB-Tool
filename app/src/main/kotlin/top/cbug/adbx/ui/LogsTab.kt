package top.cbug.adbx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.SmallTitle
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.theme.COUITheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.cbug.adbx.core.GuardEvent

@Composable
fun LogsTab(
    contentPadding: PaddingValues,
    events: List<GuardEvent>,
    hookAlive: Boolean,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onCopyAll: (String) -> Unit,
) {
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
    ) {
        item(key = "actions") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = "刷新",
                    onClick = onRefresh,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                TextButton(
                    text = "复制日志",
                    onClick = {
                        val full = events.joinToString("\n") { e ->
                            val ts = formatter.format(Date(e.timestampMs))
                            val scr = if (e.screenOn) "亮屏" else "锁屏"
                            "[$ts][$scr][${e.action}] ${e.caller}: ${e.detail}"
                        }
                        if (full.isNotBlank()) onCopyAll(full)
                    },
                    enabled = events.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "清空",
                    onClick = onClear,
                    enabled = events.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (events.isEmpty()) {
            item(key = "empty") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    insideMargin = PaddingValues(18.dp),
                ) {
                    Text(
                        text = if (hookAlive) {
                            "暂无拦截或自动化事件。\n锁屏后若系统或 Wi-Fi 波动试图关闭无线调试，或外部发送广播时，会在这里实时显示调用方包名与处理结果。"
                        } else {
                            "Hook 尚未在本次开机激活。\n请在 LSPosed 管理器启用 ADB Tool（API 102 静态作用域 system）并重启手机，之后即可记录所有关闭无线调试的来源。"
                        },
                        fontSize = 14.sp,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
            }
        } else {
            item(key = "header") {
                SmallTitle(text = "最近记录（按时间倒序，最多保留 40 条）")
            }
            items(events.size, key = { "${events[it].timestampMs}_$it" }) { idx ->
                val e = events[idx]
                val ts = formatter.format(Date(e.timestampMs))
                val (badgeLabel, badgeColor) = when (e.action) {
                    GuardEvent.ACTION_BLOCKED -> "已拦截" to Color(0xFF1F9D55)
                    GuardEvent.ACTION_ROAM_KEPT -> "漫游保活" to Color(0xFF2563EB)
                    GuardEvent.ACTION_DELAYED_CLOSE -> "到期关闭" to Color(0xFFD97706)
                    GuardEvent.ACTION_TIMER_ARMED -> "开始倒计时" to Color(0xFF7C3AED)
                    GuardEvent.ACTION_TIMER_CANCELED -> "取消倒计时" to Color(0xFF6B7280)
                    GuardEvent.ACTION_BROADCAST_EXEC -> "广播执行" to Color(0xFF0284C7)
                    GuardEvent.ACTION_BROADCAST_DENIED -> "广播拒绝" to Color(0xFFDC2626)
                    GuardEvent.ACTION_ALLOWED -> "放行关闭" to Color(0xFF6B7280)
                    GuardEvent.ACTION_HOT_RELOADED -> "热重载生效" to Color(0xFF059669)
                    GuardEvent.ACTION_HOT_RELOAD_SKIPPED -> "跳过热重载" to Color(0xFF64748B)
                    else -> e.action to Color(0xFF4B5563)
                }
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 10.dp),
                    insideMargin = PaddingValues(14.dp),
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$badgeLabel · ${if (e.screenOn) "亮屏" else "锁屏"}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = badgeColor,
                            )
                            Text(
                                text = ts,
                                fontSize = 12.sp,
                                color = COUITheme.colorScheme.labelSecondary,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = e.detail,
                            fontSize = 14.sp,
                            color = COUITheme.colorScheme.labelPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "来源：${e.caller}",
                            fontSize = 12.sp,
                            color = COUITheme.colorScheme.labelSecondary,
                        )
                    }
                }
            }
        }
    }
}
