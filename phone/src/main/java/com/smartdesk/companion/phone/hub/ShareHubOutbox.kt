package com.smartdesk.companion.phone.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class OutboxStatus {
    QUEUED,
    UPLOADING,
    WAITING_FOR_HUB,
    FAILED
}

data class OutboxEntry(
    val id: String,
    val displayName: String,
    val sizeBytes: Long,
    val stagedFilePath: String?,
    val uriString: String?,
    val status: OutboxStatus,
    val progressPct: Int = 0,
    val errorMessage: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Persistent Share Hub outbox queue backed by SharedPreferences + WorkManager.
 * Staged files live in app-private `filesDir/sharehub_outbox/` so retries succeed
 * even after the sharing app's temporary URI grant expires.
 */
object ShareHubOutbox {

    private const val PREFS_NAME = "smart_desk_hub_outbox"
    private const val KEY_ENTRIES = "entries_json"
    private const val WORK_TAG_PREFIX = "smartdesk_upload_"
    const val UPLOAD_CHANNEL_ID = "smart_desk_hub_uploads"

    private val _entries = MutableStateFlow<List<OutboxEntry>>(emptyList())
    val entries: StateFlow<List<OutboxEntry>> = _entries.asStateFlow()

    @Synchronized
    fun loadFromDisk(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        OutboxEntry(
                            id = o.optString("id"),
                            displayName = o.optString("displayName", "file"),
                            sizeBytes = o.optLong("sizeBytes", -1L),
                            stagedFilePath = o.optString("stagedFilePath").takeIf { it.isNotBlank() },
                            uriString = o.optString("uriString").takeIf { it.isNotBlank() },
                            status = runCatching {
                                OutboxStatus.valueOf(o.optString("status", OutboxStatus.QUEUED.name))
                            }.getOrDefault(OutboxStatus.QUEUED),
                            progressPct = o.optInt("progressPct", 0),
                            errorMessage = o.optString("errorMessage", ""),
                            createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
        _entries.value = parsed
    }

    @Synchronized
    private fun persist(context: Context, list: List<OutboxEntry>) {
        _entries.value = list
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("displayName", e.displayName)
                    put("sizeBytes", e.sizeBytes)
                    put("stagedFilePath", e.stagedFilePath ?: "")
                    put("uriString", e.uriString ?: "")
                    put("status", e.status.name)
                    put("progressPct", e.progressPct)
                    put("errorMessage", e.errorMessage)
                    put("createdAtMs", e.createdAtMs)
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES, arr.toString())
            .apply()
    }

    fun queryUriMetadata(context: Context, uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        val finalName = HubApiClient.sanitizeUploadName(
            name ?: uri.lastPathSegment ?: "shared_file.bin"
        )
        return finalName to size
    }

    /**
     * Stages a shared content URI to app-private outbox storage (streamed in 64 KiB chunks)
     * if [stageCopy] is true (used for ACTION_SEND where URI grants expire when the activity finishes),
     * or references the persistable URI directly, then enqueues a WorkManager upload.
     */
    suspend fun enqueueUri(
        context: Context,
        uri: Uri,
        stageCopy: Boolean
    ): OutboxEntry = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        loadFromDisk(appCtx)
        val (displayName, knownSize) = queryUriMetadata(appCtx, uri)
        val id = UUID.randomUUID().toString()
        var stagedPath: String? = null
        var finalSize = knownSize

        if (stageCopy) {
            val outDir = File(appCtx.filesDir, "sharehub_outbox").apply { mkdirs() }
            val stagedFile = File(outDir, id)
            val input = appCtx.contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to read shared URI")
            var copied = 0L
            input.use { stream ->
                FileOutputStream(stagedFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read == -1) break
                        fos.write(buf, 0, read)
                        copied += read
                    }
                }
            }
            stagedPath = stagedFile.absolutePath
            finalSize = copied
        }

        val entry = OutboxEntry(
            id = id,
            displayName = displayName,
            sizeBytes = finalSize,
            stagedFilePath = stagedPath,
            uriString = if (stagedPath == null) uri.toString() else null,
            status = OutboxStatus.QUEUED
        )
        persist(appCtx, listOf(entry) + _entries.value)
        scheduleWork(appCtx, id)
        entry
    }

    suspend fun enqueueSharedText(context: Context, text: String, subject: String? = null): OutboxEntry =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            loadFromDisk(appCtx)
            val id = UUID.randomUUID().toString()
            val outDir = File(appCtx.filesDir, "sharehub_outbox").apply { mkdirs() }
            val stagedFile = File(outDir, id)
            val bytes = text.toByteArray(Charsets.UTF_8)
            stagedFile.writeBytes(bytes)
            val base = subject?.takeIf { it.isNotBlank() } ?: "shared_note"
            val displayName = HubApiClient.sanitizeUploadName(
                if (base.endsWith(".txt", ignoreCase = true)) base else "$base.txt"
            )
            val entry = OutboxEntry(
                id = id,
                displayName = displayName,
                sizeBytes = bytes.size.toLong(),
                stagedFilePath = stagedFile.absolutePath,
                uriString = null,
                status = OutboxStatus.QUEUED
            )
            persist(appCtx, listOf(entry) + _entries.value)
            scheduleWork(appCtx, id)
            entry
        }

    fun scheduleWork(context: Context, entryId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val data = Data.Builder()
            .putString(ShareHubUploadWorker.KEY_ENTRY_ID, entryId)
            .build()
        val request = OneTimeWorkRequestBuilder<ShareHubUploadWorker>()
            .setConstraints(constraints)
            .setInputData(data)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(WORK_TAG_PREFIX + entryId)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueue(request)
    }

    fun retryEntry(context: Context, entryId: String) {
        updateStatus(context, entryId, OutboxStatus.QUEUED, 0, "")
        scheduleWork(context, entryId)
    }

    fun cancelEntry(context: Context, entryId: String) {
        val appCtx = context.applicationContext
        WorkManager.getInstance(appCtx).cancelAllWorkByTag(WORK_TAG_PREFIX + entryId)
        removeEntry(appCtx, entryId)
    }

    @Synchronized
    fun getEntry(context: Context, entryId: String): OutboxEntry? {
        if (_entries.value.isEmpty()) loadFromDisk(context)
        return _entries.value.firstOrNull { it.id == entryId }
    }

    @Synchronized
    fun updateStatus(
        context: Context,
        entryId: String,
        status: OutboxStatus,
        progressPct: Int = 0,
        errorMessage: String = ""
    ) {
        if (_entries.value.isEmpty()) loadFromDisk(context)
        val updated = _entries.value.map {
            if (it.id == entryId) {
                it.copy(status = status, progressPct = progressPct, errorMessage = errorMessage)
            } else {
                it
            }
        }
        persist(context, updated)
    }

    @Synchronized
    fun removeEntry(context: Context, entryId: String) {
        if (_entries.value.isEmpty()) loadFromDisk(context)
        val target = _entries.value.firstOrNull { it.id == entryId }
        target?.stagedFilePath?.let { path ->
            runCatching { File(path).delete() }
        }
        persist(context, _entries.value.filterNot { it.id == entryId })
    }

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                UPLOAD_CHANNEL_ID,
                "Share Hub Uploads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing progress for files being sent to your laptop Share Hub"
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }
    }
}

/**
 * WorkManager worker that streams queued files to the Tailscale Share Hub with
 * an ongoing progress notification, cancel action, and exponential retry backoff.
 */
class ShareHubUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val entryId = inputData.getString(KEY_ENTRY_ID) ?: return@withContext Result.failure()
        val entry = ShareHubOutbox.getEntry(applicationContext, entryId)
            ?: return@withContext Result.success()

        val prefs = HubPreferences(applicationContext)
        val endpoint = prefs.getEndpoint()
        val token = prefs.getToken()
        if (endpoint == null || token.isNullOrBlank()) {
            ShareHubOutbox.updateStatus(
                applicationContext,
                entryId,
                OutboxStatus.WAITING_FOR_HUB,
                0,
                "Hub not paired"
            )
            return@withContext Result.retry()
        }

        ShareHubOutbox.ensureNotificationChannel(applicationContext)
        val notifId = entryId.hashCode() and 0x7FFFFFFF
        val nm = applicationContext.getSystemService(NotificationManager::class.java)

        fun postProgressNotification(pct: Int) {
            val cancelIntent = WorkManager.getInstance(applicationContext)
                .createCancelPendingIntent(id)
            val notif = NotificationCompat.Builder(applicationContext, ShareHubOutbox.UPLOAD_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Sending to Share Hub")
                .setContentText(entry.displayName)
                .setProgress(100, pct.coerceIn(0, 100), pct <= 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
                .build()
            nm?.notify(notifId, notif)
        }

        ShareHubOutbox.updateStatus(applicationContext, entryId, OutboxStatus.UPLOADING, 0, "")
        postProgressNotification(0)

        val api = HubApiClient()
        try {
            val stagedPath = entry.stagedFilePath
            if (stagedPath != null) {
                val file = File(stagedPath)
                if (!file.isFile) {
                    ShareHubOutbox.removeEntry(applicationContext, entryId)
                    return@withContext Result.failure()
                }
                api.uploadFileStream(endpoint, token, file, entry.displayName) { sent, total ->
                    val pct = if (total > 0L) ((sent * 100L) / total).toInt() else 0
                    ShareHubOutbox.updateStatus(applicationContext, entryId, OutboxStatus.UPLOADING, pct, "")
                    postProgressNotification(pct)
                }
            } else if (entry.uriString != null) {
                val uri = Uri.parse(entry.uriString)
                api.uploadUriStream(
                    context = applicationContext,
                    endpoint = endpoint,
                    token = token,
                    uri = uri,
                    displayName = entry.displayName,
                    knownSize = entry.sizeBytes
                ) { sent, total ->
                    val pct = if (total > 0L) ((sent * 100L) / total).toInt() else 0
                    ShareHubOutbox.updateStatus(applicationContext, entryId, OutboxStatus.UPLOADING, pct, "")
                    postProgressNotification(pct)
                }
            } else {
                ShareHubOutbox.removeEntry(applicationContext, entryId)
                return@withContext Result.failure()
            }

            nm?.cancel(notifId)
            ShareHubOutbox.removeEntry(applicationContext, entryId)
            ShareHubRepository.refreshNow(applicationContext)
            Result.success()
        } catch (e: Exception) {
            nm?.cancel(notifId)
            if (isStopped) {
                return@withContext Result.failure()
            }
            val msg = e.message ?: "Hub unreachable"
            val authFailure = msg.contains("Unauthorized", ignoreCase = true)
            if (authFailure) {
                ShareHubOutbox.updateStatus(
                    applicationContext,
                    entryId,
                    OutboxStatus.FAILED,
                    0,
                    "Invalid hub token"
                )
                Result.failure()
            } else {
                ShareHubOutbox.updateStatus(
                    applicationContext,
                    entryId,
                    OutboxStatus.WAITING_FOR_HUB,
                    0,
                    "Waiting for hub"
                )
                Result.retry()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ShareHubOutbox.ensureNotificationChannel(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, ShareHubOutbox.UPLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Sending to Share Hub")
            .setOngoing(true)
            .build()
        return ForegroundInfo(7310, notif)
    }

    companion object {
        const val KEY_ENTRY_ID = "entry_id"
    }
}
