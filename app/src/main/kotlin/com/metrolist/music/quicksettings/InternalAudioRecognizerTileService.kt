package com.metrolist.music.quicksettings

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.metrolist.music.R
import com.metrolist.music.recognition.RecognitionForegroundService
import com.metrolist.music.recognition.RecognitionLaunchActivity

class InternalAudioRecognizerTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            icon = Icon.createWithResource(this@InternalAudioRecognizerTileService, R.drawable.mic)
            state = if (RecognitionForegroundService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (RecognitionForegroundService.isRunning) {
            startService(
                Intent(this, RecognitionForegroundService::class.java)
                    .setAction(RecognitionForegroundService.ACTION_CANCEL_RECOGNITION),
            )
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                updateTile()
            }
            return
        }
        val launchIntent =
            Intent(this, RecognitionLaunchActivity::class.java).apply {
                putExtra(RecognitionLaunchActivity.EXTRA_INTERNAL_AUDIO, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent =
                PendingIntent.getActivity(
                    this,
                    0,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launchIntent)
        }
    }
}
