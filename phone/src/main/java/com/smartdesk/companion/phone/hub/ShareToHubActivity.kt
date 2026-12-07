package com.smartdesk.companion.phone.hub

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.smartdesk.companion.phone.service.PhonePresenceAndBatteryService

/**
 * Transparent Share Sheet target ("Send to Share Hub") for ACTION_SEND and ACTION_SEND_MULTIPLE.
 *
 * Transfers the temporary content URI read grants to [PhonePresenceAndBatteryService] via
 * ClipData + FLAG_GRANT_READ_URI_PERMISSION so the service can stage & queue streaming uploads
 * while this activity finishes immediately with a toast.
 */
class ShareToHubActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingShare(intent)
        finish()
    }

    private fun handleIncomingShare(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action ?: return

        val uris = ArrayList<Uri>()
        when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = getParcelableExtraCompat(incoming, Intent.EXTRA_STREAM, Uri::class.java)
                if (streamUri != null) {
                    uris.add(streamUri)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = getParcelableArrayListExtraCompat(incoming, Intent.EXTRA_STREAM, Uri::class.java)
                if (list != null) {
                    uris.addAll(list)
                }
            }
        }

        val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)
        val sharedSubject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)

        if (uris.isEmpty() && sharedText.isNullOrBlank()) {
            Toast.makeText(applicationContext, "Nothing to send to Share Hub", Toast.LENGTH_SHORT).show()
            return
        }

        val serviceIntent = Intent(applicationContext, PhonePresenceAndBatteryService::class.java).apply {
            this.action = PhonePresenceAndBatteryService.ACTION_ENQUEUE_SHARED_CONTENT
            if (uris.isNotEmpty()) {
                putParcelableArrayListExtra(PhonePresenceAndBatteryService.EXTRA_SHARED_URIS, uris)
                val clip = ClipData.newRawUri("share_hub", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!sharedText.isNullOrBlank()) {
                putExtra(PhonePresenceAndBatteryService.EXTRA_SHARED_TEXT, sharedText)
            }
            if (!sharedSubject.isNullOrBlank()) {
                putExtra(PhonePresenceAndBatteryService.EXTRA_SHARED_SUBJECT, sharedSubject)
            }
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(serviceIntent)
            } else {
                applicationContext.startService(serviceIntent)
            }
            val label = if (uris.isNotEmpty()) {
                "Sending ${uris.size} file${if (uris.size == 1) "" else "s"} to Share Hub"
            } else {
                "Sending text to Share Hub"
            }
            Toast.makeText(applicationContext, label, Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(applicationContext, "Could not queue upload", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> getParcelableExtraCompat(intent: Intent, name: String, clazz: Class<T>): T? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(name, clazz)
        } else {
            intent.getParcelableExtra(name)
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> getParcelableArrayListExtraCompat(
        intent: Intent,
        name: String,
        clazz: Class<T>
    ): ArrayList<T>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(name, clazz)
        } else {
            intent.getParcelableArrayListExtra(name)
        }
    }
}
