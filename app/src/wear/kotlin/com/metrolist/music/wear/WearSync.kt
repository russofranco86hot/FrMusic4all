/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.wear

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.metrolist.music.radio.RadioFavoritesManager
import org.json.JSONObject
import timber.log.Timber

/** Keeps radio favorites in sync between phone and watch through the Wearable Data Layer. */
object WearSync {
    const val PATH = "/frmusic4all/radio_favorites"

    fun push(context: Context, favoritesJson: String, updatedAt: Long) {
        runCatching {
            val payload = JSONObject().put("updatedAt", updatedAt).put("favorites", favoritesJson)
            val request = PutDataRequest.create(PATH)
                .setData(payload.toString().toByteArray(Charsets.UTF_8))
                .setUrgent()
            Wearable.getDataClient(context.applicationContext).putDataItem(request)
        }.onFailure { Timber.w(it, "WearSync push failed") }
    }

    /** Catches up with the latest item the other device already delivered. */
    fun pull(context: Context) {
        runCatching {
            val uri = Uri.Builder().scheme("wear").path(PATH).build()
            Wearable.getDataClient(context.applicationContext).getDataItems(uri)
                .addOnSuccessListener { items ->
                    try {
                        items.forEach { applyItem(context, it.data) }
                    } finally {
                        items.release()
                    }
                }
        }.onFailure { Timber.w(it, "WearSync pull failed") }
    }

    internal fun applyItem(context: Context, bytes: ByteArray?) {
        if (bytes == null) return
        runCatching {
            val payload = JSONObject(String(bytes, Charsets.UTF_8))
            RadioFavoritesManager(context.applicationContext)
                .applyRemote(payload.getString("favorites"), payload.getLong("updatedAt"))
        }.onFailure { Timber.w(it, "WearSync apply failed") }
    }
}

class WearSyncService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        events.forEach { event ->
            if (event.type == DataEvent.TYPE_CHANGED && event.dataItem.uri.path == WearSync.PATH) {
                WearSync.applyItem(this, event.dataItem.data)
            }
        }
    }
}
