@file:OptIn(ExperimentalScrollBarApi::class)

package com.adbtool.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.EmptyState
import io.github.suqi8.coui.kmp.basic.EmptyStateSizeType
import io.github.suqi8.coui.kmp.basic.ScrollBehavior
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.basic.VerticalScrollBar
import io.github.suqi8.coui.kmp.basic.rememberScrollBarAdapter
import io.github.suqi8.coui.kmp.interfaces.ExperimentalScrollBarApi
import io.github.suqi8.coui.kmp.preference.PreferenceCategory
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.utils.rememberCOUIFlingBehavior
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.adbtool.core.GuardEvent

@Composable
fun LogsTab(
    contentPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    events: List<GuardEvent>,
    hookAlive: Boolean,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onCopyAll: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val listState = rememberLazyListState()
    val colors = COUITheme.colorScheme
    val textStyles = COUITheme.textStyles

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.couiListScroll(scrollBehavior),
            contentPadding = contentPadding,
            flingBehavior = rememberCOUIFlingBehavior(),
        ) {
            item(key = "actions") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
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
                    EmptyState(
                        title = if (hookAlive) "暂无拦截或自动化事件" else "Hook 尚未在本次开机激活",
                        subtitle = if (hookAlive) {
                            "锁屏后若系统或 Wi-Fi 波动试图关闭无线调试，或外部发送广播时，会在这里实时显示调用方与处理结果。"
                        } else {
                            "请在 LSPosed 管理器启用 ADB Tool（API 102 静态作用域 system）并重启手机，之后即可记录所有关闭来源。"
                        },
                        sizeType = EmptyStateSizeType.Small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 240.dp)
                            .padding(horizontal = 16.dp),
                    )
                }
            } else {
                item(key = "header") {
                    PreferenceCategory(title = "最近记录（按时间倒序，最多保留 40 条）")
                }
                items(events.size, key = { "${events[it].timestampMs}_$it" }) { idx ->
                    val e = events[idx]
                    val ts = formatter.format(Date(e.timestampMs))
                    val (badgeLabel, badgeColor) = when (e.action) {
                        GuardEvent.ACTION_BLOCKED -> "已拦截" to colors.success
                        GuardEvent.ACTION_ROAM_KEPT -> "漫游保活" to colors.blue
                        GuardEvent.ACTION_AUTO_REFRESH -> "自动刷新" to colors.mint
                        GuardEvent.ACTION_DELAYED_CLOSE -> "到期关闭" to colors.orange
                        GuardEvent.ACTION_TIMER_ARMED -> "开始倒计时" to colors.violet
                        GuardEvent.ACTION_TIMER_CANCELED -> "取消倒计时" to colors.labelSecondary
                        GuardEvent.ACTION_BROADCAST_EXEC -> "广播执行" to colors.azure
                        GuardEvent.ACTION_BROADCAST_DENIED -> "广播拒绝" to colors.error
                        GuardEvent.ACTION_ALLOWED -> "放行关闭" to colors.labelSecondary
                        GuardEvent.ACTION_HOT_RELOADED -> "热重载生效" to colors.mint
                        GuardEvent.ACTION_HOT_RELOAD_SKIPPED -> "跳过热重载" to colors.labelSecondary
                        else -> e.action to colors.labelSecondary
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 12.dp),
                        insideMargin = PaddingValues(16.dp),
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "$badgeLabel · ${if (e.screenOn) "亮屏" else "锁屏"}",
                                    style = textStyles.description,
                                    color = badgeColor,
                                )
                                Text(
                                    text = ts,
                                    style = textStyles.bodyXS,
                                    color = colors.labelSecondary,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = e.detail,
                                style = textStyles.bodyM,
                                color = colors.labelPrimary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "来源：${e.caller}",
                                style = textStyles.bodyXS,
                                color = colors.labelSecondary,
                            )
                        }
                    }
                }
            }

            item(key = "logs_tail_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }

        VerticalScrollBar(
            adapter = rememberScrollBarAdapter(listState),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight(),
            trackPadding = contentPadding,
        )
    }
}
