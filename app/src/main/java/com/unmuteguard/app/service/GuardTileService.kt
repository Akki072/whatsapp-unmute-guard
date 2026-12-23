package com.unmuteguard.app.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.unmuteguard.app.data.GuardPreferences
import com.unmuteguard.app.data.GuardStateBus

/**
 * Quick Settings tile allowing one-tap Guard ON/OFF control directly from the Android 17
 * Quick Settings shade without leaving WhatsApp.
 */
class GuardTileService : TileService() {

    private val prefs by lazy { GuardPreferences(this) }

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val newEnabled = !prefs.isGuardEnabled
        prefs.isGuardEnabled = newEnabled
        GuardStateBus.setGuardEnabled(newEnabled)
        GuardStateBus.log(
            if (newEnabled) "Guard enabled from Quick Settings tile"
            else "Guard paused from Quick Settings tile"
        )
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val enabled = prefs.isGuardEnabled
        val uiState = GuardStateBus.state.value

        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !enabled -> "Paused"
                uiState.isSelfMutedPaused -> "Self-muted"
                uiState.isInWhatsAppCall -> "Live (${uiState.autoUnmuteCount}x)"
                else -> "Armed"
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, GuardTileService::class.java)
                )
            } catch (_: Exception) {
                // Ignore if tile has not been added by the user
            }
        }
    }
}
