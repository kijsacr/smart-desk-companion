package com.smartdesk.companion.phone.hub

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile ("Send clipboard") that always works without ADB grants:
 * launches [ClipboardCaptureActivity] to read the current clipboard in the foreground and
 * send it to the laptop Share Hub over Tailscale.
 */
class ClipboardSendTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val paired = HubPreferences(applicationContext).isPaired()
        tile.state = if (paired) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        tile.label = "Send clipboard"
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(applicationContext, ClipboardCaptureActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            putExtra(ClipboardCaptureActivity.EXTRA_EXPLICIT_USER_ACTION, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                7510,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
