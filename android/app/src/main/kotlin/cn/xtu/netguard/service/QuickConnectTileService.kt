package cn.xtu.netguard.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverTrigger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android Quick Settings Tile for one-tap campus Wi-Fi recovery (also breaks cooldown).
 * Launches connect() on process-wide [XtuNetGuardApp.applicationScope] so closing the
 * Quick Settings shade never cancels an in-flight 30s multi-device handover.
 */
class QuickConnectTileService : TileService() {
    private val app get() = application as XtuNetGuardApp

    @Volatile
    private var listening: Boolean = false

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        updateTileFromSnapshot(app.coordinator.snapshot.value)
    }

    override fun onStopListening() {
        listening = false
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        runCatching {
            qsTile?.apply {
                state = Tile.STATE_ACTIVE
                label = "连接中..."
                updateTile()
            }
        }
        app.applicationScope.launch {
            val snap = try {
                app.coordinator.connect(HandoverTrigger.USER_MANUAL).first
            } catch (_: Exception) {
                app.coordinator.snapshot.value
            }
            if (listening) {
                withContext(Dispatchers.Main.immediate) {
                    runCatching { updateTileFromSnapshot(snap) }
                }
            }
        }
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
