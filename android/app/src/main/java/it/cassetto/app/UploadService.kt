package it.cassetto.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

data class Upload(val index: Int, val total: Int, val name: String, val fraction: Float?, val offline: Boolean = false)

/** [folder] è null per le copie offline. */
data class UploadResult(val folder: String?, val done: Int, val failed: List<String>)

/** Carica i file e prepara le copie offline in primo piano: il lavoro continua anche se si esce dall'app o si spegne lo schermo. */
class UploadService : Service() {
    companion object {
        val current = MutableStateFlow<Upload?>(null)
        val results = MutableSharedFlow<UploadResult>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private const val CANCEL = "cancel"
        private const val OFFLINE = "offline"

        /** Scarica i file scelti per restare sul telefono. */
        fun startOffline(context: Context) {
            context.startForegroundService(Intent(context, UploadService::class.java).setAction(OFFLINE))
        }

        /** Falso se l'app che ha condiviso i file non ha dato il permesso di leggerli. */
        fun start(context: Context, folder: String, uris: List<Uri>): Boolean {
            val intent = Intent(context, UploadService::class.java).putExtra("folder", folder)
            // Il permesso di leggere i file passa al servizio attraverso clipData.
            intent.clipData = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return try {
                context.startForegroundService(intent)
                true
            } catch (_: SecurityException) {
                false
            }
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, UploadService::class.java).setAction(CANCEL))
        }
    }

    /** [folder] null: le copie offline. */
    private class Job(val folder: String?, val uris: List<Uri>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ArrayDeque<Job>() // solo dal thread principale
    private var running: kotlinx.coroutines.Job? = null
    private var lastStart = 0
    @Volatile private var last: Notification? = null
    private lateinit var wakeLock: PowerManager.WakeLock
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        manager.createNotificationChannel(NotificationChannel("upload", "Caricamenti", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cassetto:upload")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == CANCEL) {
            queue.clear()
            finish()
            return START_NOT_STICKY
        }
        val offline = intent?.action == OFFLINE
        if (running == null) startForeground(1, notification("Un momento…", null, offline), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, last ?: notification("Un momento…", null, offline), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (offline && queue.none { it.folder == null }) queue.add(Job(null, emptyList()))
        val clip = intent?.clipData
        if (clip != null) queue.add(Job(intent.getStringExtra("folder").orEmpty(), List(clip.itemCount) { clip.getItemAt(it).uri }))
        if (running == null) next()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        queue.clear()
        finish()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        current.value = null
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStart) // se nel frattempo è arrivato un altro caricamento, il servizio resta vivo
    }

    private fun next() {
        val job = queue.removeFirstOrNull() ?: return finish()
        if (!wakeLock.isHeld) wakeLock.acquire(6 * 60 * 60 * 1000L)
        running = scope.launch {
            val failed = mutableListOf<String>()
            if (job.folder == null) failed += keepOffline()
            else job.uris.forEachIndexed { i, uri ->
                val file = describe(uri)
                try {
                    send(job.folder, uri, file, i + 1, job.uris.size)
                } catch (e: Exception) {
                    coroutineContext.ensureActive() // annullato: non è un errore
                    failed += "${file.name} (${if (e is SecurityException || e is java.io.FileNotFoundException) "non leggibile" else e.readable()})"
                }
            }
            // Con l'app chiusa nessuno vedrebbe il messaggio: resta una notifica.
            if (failed.isNotEmpty() && results.subscriptionCount.value == 0) manager.notify(2, failure(job.folder == null, failed))
            results.emit(UploadResult(job.folder, job.uris.size - failed.size, failed))
            current.value = null
            launch(Dispatchers.Main) { running = null; next() }
        }
    }

    private suspend fun keepOffline(): List<String> = try {
        val api = Settings(this).api() ?: throw ApiError("Accesso non configurato", 401)
        val context = coroutineContext
        Offline.of(this).sync(api) { index, total, name, fraction ->
            context.ensureActive()
            show(Upload(index, total, name, fraction, offline = true))
        }
    } catch (e: Exception) {
        coroutineContext.ensureActive()
        listOf(e.readable())
    }

    private var shown = 0L
    private fun show(state: Upload) {
        current.value = state
        val now = System.currentTimeMillis()
        if (now - shown < 700) return // Android scarta le notifiche aggiornate troppo spesso
        shown = now
        last = notification(if (state.total > 1) "${state.index} di ${state.total} · ${state.name}" else state.name, state.fraction, state.offline)
        manager.notify(1, last)
    }

    private suspend fun send(folder: String, uri: Uri, file: Description, index: Int, total: Int) {
        val api = Settings(this).api() ?: throw ApiError("Accesso non configurato", 401)
        fun show(fraction: Float?) = show(Upload(index, total, file.name, fraction))
        val context = coroutineContext
        var attempt = 1
        while (true) {
            show(if (file.size > 0) 0f else null)
            try {
                val input = contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
                input.use {
                    api.upload(folder, file.name, file.size, file.modified, it) { sent ->
                        context.ensureActive()
                        show(if (file.size > 0) (sent.toFloat() / file.size).coerceAtMost(1f) else null)
                    }
                }
                return
            } catch (e: IOException) {
                // Per esempio il passaggio da Wi-Fi a rete mobile.
                if (e is ApiError || e is java.io.FileNotFoundException || attempt++ == 3) throw e
                delay(3_000)
            }
        }
    }

    private class Description(val name: String, val size: Long, val modified: Long)

    private fun describe(uri: Uri): Description {
        var name: String? = null
        var modified = 0L
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use
                fun column(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
                name = column(OpenableColumns.DISPLAY_NAME)?.let(c::getString)
                modified = column(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let(c::getLong)
                    ?: column("datetaken")?.let(c::getLong) ?: 0
            }
        }
        // La dimensione dichiarata dalle altre app a volte è sbagliata: si chiede al file stesso.
        val size = runCatching { contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1
        var clean = (name ?: uri.lastPathSegment.orEmpty()).substringAfterLast('/').trimStart('.').ifBlank { "file" }
        // Il selettore delle foto nasconde il nome vero e dà un numero: meglio la data dello scatto.
        if (modified > 0 && clean.substringBeforeLast('.').all(Char::isDigit)) {
            clean = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(modified)) + "." + clean.substringAfterLast('.', "jpg")
        }
        return Description(clean, size, modified)
    }

    private fun failure(offline: Boolean, failed: List<String>): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = failed.joinToString()
        return Notification.Builder(this, "upload")
            .setSmallIcon(if (offline) R.drawable.ic_offline_pin else R.drawable.ic_upload_file)
            .setContentTitle(if (offline) "Non disponibili offline" else "Non caricati")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
    }

    private fun notification(text: String, fraction: Float?, offline: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, UploadService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "upload")
            .setSmallIcon(if (offline) R.drawable.ic_offline_pin else R.drawable.ic_upload_file)
            .setContentTitle(if (offline) "Copie offline" else "Carico nel Cassetto")
            .setContentText(text)
            .setProgress(100, ((fraction ?: 0f) * 100).toInt(), fraction == null)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Annulla", stop).build())
            .build()
    }
}
