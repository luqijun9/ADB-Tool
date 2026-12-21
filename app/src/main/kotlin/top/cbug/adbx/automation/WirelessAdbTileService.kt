package top.cbug.adbx.automation

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.cbug.adbx.data.AdbRepository

/**
 * 下拉通知栏快捷设置磁贴：一键开关无线调试，并在副标题展示实时端口。
 */
class WirelessAdbTileService : TileService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        scope.launch {
            val target = !AdbRepository.isWirelessAdbEnabled(applicationContext)
            AdbRepository.setWirelessAdb(applicationContext, enabled = target, source = "adbx_tile")
            refreshTileInternal()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshTile() {
        scope.launch { refreshTileInternal() }
    }

    private suspend fun refreshTileInternal() {
        val state = AdbRepository.inspectLiveState(applicationContext, withPing = false)
        withContext(Dispatchers.Main) {
            val tile = qsTile ?: return@withContext
            val active = state.wirelessTlsEnabled
            tile.state = when {
                !state.hookAlive -> Tile.STATE_UNAVAILABLE
                active -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            tile.label = "无线调试"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = when {
                    !state.hookAlive -> "未激活"
                    state.tlsPort != null -> "TLS:${state.tlsPort}"
                    active -> "已开启"
                    else -> "已关闭"
                }
            }
            tile.updateTile()
        }
    }
}
