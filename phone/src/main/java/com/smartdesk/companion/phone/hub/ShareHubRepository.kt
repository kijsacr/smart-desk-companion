package com.smartdesk.companion.phone.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.smartdesk.companion.phone.MainActivity
import com.smartdesk.companion.phone.widget.ShareHubWidgetProvider
import com.smartdesk.companion.shared.HubClipboardItem
import com.smartdesk.companion.shared.HubConnectionState
import com.smartdesk.companion.shared.HubItem
import com.smartdesk.companion.shared.ParsedTailnetEndpoint
import com.smartdesk.companion.shared.PerformanceStorageAndCacheManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Shared coordinator for the phone-side Tailscale Share Hub (files + clipboard).
 * Never touches Firebase.
 */
object ShareHubRepository {

    const val NEW_FILE_CHANNEL_ID = "smart_desk_hub_new_files"
    const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

    private val api = HubApiClient()

    private val _connectionState = MutableStateFlow(HubConnectionState.NOT_PAIRED)
    val connectionState: StateFlow<HubConnectionState> = _connectionState.asStateFlow()

    private val _items = MutableStateFlow<List<HubItem>>(emptyList())
    val items: StateFlow<List<HubItem>> = _items.asStateFlow()

    private val _clipboardItems = MutableStateFlow<List<HubClipboardItem>>(emptyList())
    val clipboardItems: StateFlow<List<HubClipboardItem>> = _clipboardItems.asStateFlow()

    private val _currentRev = MutableStateFlow(0)
    val currentRev: StateFlow<Int> = _currentRev.asStateFlow()

    private val _errorBanner = MutableStateFlow<String?>(null)
    val errorBanner: StateFlow<String?> = _errorBanner.asStateFlow()

    @Volatile
    var isShareHubScreenVisible: Boolean = false

    fun apiClient(): HubApiClient = api

    fun syncStateFromPrefs(context: Context) {
        val prefs = HubPreferences(context)
        ShareHubOutbox.loadFromDisk(context)
        if (!prefs.isPaired()) {
            _connectionState.value = HubConnectionState.NOT_PAIRED
            _items.value = emptyList()
            _clipboardItems.value = emptyList()
        } else if (_connectionState.value == HubConnectionState.NOT_PAIRED) {
            _connectionState.value = if (prefs.getLastConnected()) {
                HubConnectionState.CONNECTED
            } else {
                HubConnectionState.UNREACHABLE
            }
        }
    }

    suspend fun pairAndVerify(
        context: Context,
        endpoint: ParsedTailnetEndpoint,
        token: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // Verify both reachability and token auth before saving
            val res = api.listItems(endpoint, token)
            val prefs = HubPreferences(context)
            prefs.savePairing(endpoint, token)
            prefs.setLastConnected(true)
            prefs.setLastSeenRev(res.rev)
            prefs.markShareHubOpened(res.items.firstOrNull()?.name)
            _currentRev.value = res.rev
            _items.value = res.items
            _connectionState.value = HubConnectionState.CONNECTED
            _errorBanner.value = null
            runCatching {
                val clipRes = api.listClipboard(endpoint, token)
                _clipboardItems.value = clipRes.items
            }
            ShareHubWidgetProvider.updateAllWidgets(context)
        }
    }

    fun unpair(context: Context) {
        HubPreferences(context).clearPairing()
        _connectionState.value = HubConnectionState.NOT_PAIRED
        _items.value = emptyList()
        _clipboardItems.value = emptyList()
        _currentRev.value = 0
        _errorBanner.value = null
        ShareHubWidgetProvider.updateAllWidgets(context)
    }

    /**
     * Fetches the latest items & clipboard from the hub.
     * When [fromBackgroundLoop] is true, posts low-priority notifications for newly arrived
     * `source == "pc"` files and updates the home-screen widget unread count.
     */
    suspend fun refreshNow(
        context: Context,
        fromBackgroundLoop: Boolean = false,
        onNewPcClipboard: (suspend (HubClipboardItem) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val prefs = HubPreferences(appCtx)
        val endpoint = prefs.getEndpoint()
        val token = prefs.getToken()
        if (endpoint == null || token.isNullOrBlank()) {
            _connectionState.value = HubConnectionState.NOT_PAIRED
            return@withContext false
        }

        try {
            val res = api.listItems(endpoint, token)
            val prevConnected = prefs.getLastConnected()
            prefs.setLastConnected(true)
            prefs.setLastSeenRev(res.rev)
            _currentRev.value = res.rev
            _items.value = res.items
            _connectionState.value = HubConnectionState.CONNECTED
            _errorBanner.value = null

            val latestName = res.items.firstOrNull()?.name.orEmpty()
            val prevLatestName = prefs.getLatestFileName()
            if (latestName != prevLatestName) {
                prefs.setLatestFileName(latestName)
            }

            if (isShareHubScreenVisible) {
                prefs.markShareHubOpened(latestName)
            } else {
                val lastOpened = prefs.getLastOpenedShareHubAtMs()
                val newPcItems = res.items.filter {
                    it.status == "ready" && it.source == "pc" && it.createdAt > lastOpened
                }
                prefs.setUnreadNewFileCount(newPcItems.size)
                if (fromBackgroundLoop &&
                    prefs.isNotifyNewFilesEnabled() &&
                    !PerformanceStorageAndCacheManager.isPerformanceModeEnabled(appCtx)
                ) {
                    val notifiedIds = prefs.getLastNotifiedItemIds()
                    for (item in newPcItems) {
                        if (item.id !in notifiedIds) {
                            prefs.rememberNotifiedItemId(item.id)
                            postNewFileNotification(appCtx, item)
                        }
                    }
                }
            }

            // Refresh clipboard snapshot as well
            runCatching {
                val clipRes = api.listClipboard(endpoint, token)
                _clipboardItems.value = clipRes.items
                if (fromBackgroundLoop && onNewPcClipboard != null) {
                    val newestPc = clipRes.items.firstOrNull { it.origin == "pc" }
                    if (newestPc != null && newestPc.sha256 != prefs.getLastAppliedClipboardSha()) {
                        onNewPcClipboard(newestPc)
                    }
                }
            }

            if (!prevConnected || latestName != prevLatestName || fromBackgroundLoop) {
                ShareHubWidgetProvider.updateAllWidgets(appCtx)
            }
            true
        } catch (e: Exception) {
            val wasConnected = prefs.getLastConnected()
            prefs.setLastConnected(false)
            _connectionState.value = HubConnectionState.UNREACHABLE
            _errorBanner.value = e.message
            if (wasConnected) {
                ShareHubWidgetProvider.updateAllWidgets(appCtx)
            }
            false
        }
    }

    suspend fun pollOnce(context: Context, timeoutSec: Int = 25): Result<HubPollResponse> =
        withContext(Dispatchers.IO) {
            val prefs = HubPreferences(context)
            val endpoint = prefs.getEndpoint() ?: return@withContext Result.failure(IllegalStateException("Not paired"))
            val token = prefs.getToken() ?: return@withContext Result.failure(IllegalStateException("Missing token"))
            val since = maxOf(_currentRev.value, prefs.getLastSeenRev())
            runCatching {
                api.poll(endpoint, token, sinceRev = since, timeoutSec = timeoutSec)
            }
        }

    suspend fun downloadAndBuildViewIntent(context: Context, item: HubItem): Result<Intent> =
        withContext(Dispatchers.IO) {
            val prefs = HubPreferences(context)
            val endpoint = prefs.getEndpoint() ?: return@withContext Result.failure(IllegalStateException("Not paired"))
            val token = prefs.getToken() ?: return@withContext Result.failure(IllegalStateException("Missing token"))
            runCatching {
                val file: File = api.downloadToCache(context, endpoint, token, item)
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val resolvedMime = item.mime.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                    ?: MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(file.extension.lowercase())
                    ?: "*/*"
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, resolvedMime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

    suspend fun downloadAndBuildShareIntent(context: Context, item: HubItem): Result<Intent> =
        withContext(Dispatchers.IO) {
            val prefs = HubPreferences(context)
            val endpoint = prefs.getEndpoint() ?: return@withContext Result.failure(IllegalStateException("Not paired"))
            val token = prefs.getToken() ?: return@withContext Result.failure(IllegalStateException("Missing token"))
            runCatching {
                val file: File = api.downloadToCache(context, endpoint, token, item)
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val mime = item.mime.ifBlank { "*/*" }
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

    suspend fun saveItemToDownloads(context: Context, item: HubItem): Result<Uri> =
        withContext(Dispatchers.IO) {
            val prefs = HubPreferences(context)
            val endpoint = prefs.getEndpoint() ?: return@withContext Result.failure(IllegalStateException("Not paired"))
            val token = prefs.getToken() ?: return@withContext Result.failure(IllegalStateException("Missing token"))
            runCatching {
                api.saveToDownloads(context, endpoint, token, item)
            }
        }

    suspend fun deleteItem(context: Context, itemId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val prefs = HubPreferences(context)
            val endpoint = prefs.getEndpoint() ?: return@withContext Result.failure(IllegalStateException("Not paired"))
            val token = prefs.getToken() ?: return@withContext Result.failure(IllegalStateException("Missing token"))
            runCatching {
                api.deleteItem(endpoint, token, itemId)
                refreshNow(context)
                Unit
            }
        }

    fun openTailscaleApp(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE)
            ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }

    private fun postNewFileNotification(context: Context, item: HubItem) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NEW_FILE_CHANNEL_ID,
                "Share Hub New Files",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Alerts when a new file arrives from your laptop Share Hub"
            }
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_SHARE_HUB)
        }
        val pi = PendingIntent.getActivity(
            context,
            item.id.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, NEW_FILE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("New file: ${item.name}")
            .setContentText("Tap to open in Share Hub")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        context.getSystemService(NotificationManager::class.java)
            ?.notify(7400 + (item.id.hashCode() and 0x3FF), notif)
    }
}
