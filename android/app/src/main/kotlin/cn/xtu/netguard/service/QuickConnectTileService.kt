package cn.xtu.netguard.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android Quick Settings Tile for one-tap campus Wi-Fi recovery (also breaks cooldown).
 */
class QuickConnectTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as XtuNetGuardApp

    override fun onStartListening() {
        super.onStartListening()
        updateTileFromSnapshot(app.coordinator.snapshot.value)
    }

    override fun onClick() {
        super.onClick()
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = "连接中..."
            updateTile()
        }
        scope.launch {
            val (snap, _) = app.coordinator.connect(HandoverTrigger.USER_MANUAL)
            updateTileFromSnapshot(snap)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun updateTileFromSnapshot(snap: GuardSnapshot) {
        val tile = qsTile ?: return
        tile.label = "湘大校园网"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = snap.title
        }
        tile.state = when (snap.uiState) {
            GuardUiState.ONLINE, GuardUiState.WORKING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, QuickConnectTileService::class.java))
            }
        }
    }
}
