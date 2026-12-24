package it.cassetto.app

import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("access", Context.MODE_PRIVATE)
    val address get() = prefs.getString("address", null) ?: BuildConfig.ADDRESS
    fun api() = prefs.getString("password", null)?.let { Api(address, it) }
    fun save(address: String, password: String) = prefs.edit().putString("address", address).putString("password", password).apply()
    fun forget() = prefs.edit().remove("password").apply()
}

/** Qualcosa che aspetta di sapere in quale cartella andare. */
sealed interface Pending {
    data class Save(val uris: List<Uri>) : Pending
    data class Move(val paths: List<String>) : Pending
}

data class Download(val name: String, val index: Int, val total: Int, val fraction: Float?)

/** Il file aperto; [images] sono le immagini della stessa cartella, da sfogliare. */
data class Viewing(val folder: String, val item: Item, val images: List<Item>)

class Files(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val settings = Settings(app)
    private var api by mutableStateOf(settings.api())
    private val cache = mutableStateMapOf<String, List<Item>>()
    private var loadJob: Job? = null
    private var downloadJob: Job? = null

    val offline = Offline.of(app)

    /** Il server non risponde: si vedono gli elenchi salvati e si aprono solo i file presenti sul telefono. */
    var disconnected by mutableStateOf(false); private set
    private var checkedOffline = 0L

    val signedIn get() = api != null
    val address get() = settings.address
    var path by mutableStateOf(saved["path"] ?: ""); private set
    val items get() = cache[path]
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var download by mutableStateOf<Download?>(null); private set
    var pending by mutableStateOf<Pending?>(null)
    var viewing by mutableStateOf<Viewing?>(null)
    var selection by mutableStateOf<Set<String>>(emptySet())
    val selected get() = items.orEmpty().filter { it.name in selection }
    val messages = Channel<String>(Channel.BUFFERED)
    val intents = Channel<Intent>(Channel.BUFFERED)

    init {
        if (offline.pins.value.isNotEmpty()) OfflineJob.schedule(app, true) // Android lo dimentica se l'app viene arrestata
        viewModelScope.launch(Dispatchers.IO) {
            val week = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
            for (d in listOf("open", "camera")) File(app.cacheDir, d).listFiles()?.filter { it.lastModified() < week }?.forEach { it.deleteRecursively() }
        }
        viewModelScope.launch {
            UploadService.results.collect { r ->
                if (r.folder == null) {
                    // Senza connessione lo dice già la scritta in alto.
                    if (r.failed.isNotEmpty() && !disconnected) messages.send("Non disponibili offline: " + r.failed.joinToString())
                    return@collect
                }
                messages.send(
                    when {
                        r.failed.isNotEmpty() -> "Non caricati: " + r.failed.joinToString()
                        r.done == 1 -> "Caricato"
                        else -> "${r.done} file caricati"
                    }
                )
                if (r.folder == path) refresh() else cache.remove(r.folder)
            }
        }
    }

    suspend fun signIn(address: String, password: String): String? = try {
        val full = address.trim().let { if ("://" in it) it else "http://$it" }
        val next = Api(full, password.trim())
        val root = withContext(Dispatchers.IO) { next.list("") }
        settings.save(full, password.trim())
        cache.clear()
        cache[""] = root
        api = next
        go("")
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.readable()
    }

    /** Con [forget] si cancellano anche le copie offline. */
    fun signOut(forget: Boolean) {
        if (forget) viewModelScope.launch(Dispatchers.IO) { offline.clear(); File(getApplication<Application>().cacheDir, "open").deleteRecursively() }
        settings.forget()
        api = null
        loadJob?.cancel()
        downloadJob?.cancel()
        cache.clear()
        pending = null
        viewing = null
        selection = emptySet()
    }

    fun go(to: String) {
        path = to
        saved["path"] = to
        error = null
        selection = emptySet()
        refresh()
    }

    fun up() = go(path.substringBeforeLast('/', ""))

    fun refresh() {
        val api = api ?: return
        val wanted = path
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            loading = true
            try {
                if (cache[wanted] == null) withContext(Dispatchers.IO) { offline.savedList(wanted) }?.let { cache[wanted] = it }
                cache[wanted] = withContext(Dispatchers.IO) { api.list(wanted).also { offline.saveList(wanted, it) } }
                error = null
                disconnected = false
                checkOffline()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiError) {
                when (e.code) {
                    401 -> signOut(forget = false)
                    404 -> {
                        cache.remove(wanted)
                        withContext(Dispatchers.IO) { offline.forgetList(wanted) }
                        if (wanted.isNotEmpty()) return@launch up()
                    }
                }
                error = e.readable()
                if (cache[wanted] != null) messages.send(e.readable())
            } catch (e: Exception) {
                error = e.readable()
                disconnected = true
            } finally {
                if (loadJob === coroutineContext[Job]) loading = false
            }
        }
    }

    /** Con il server raggiungibile, al massimo ogni cinque minuti, si aggiornano in silenzio i file offline. */
    private fun checkOffline() {
        val api = api ?: return
        val time = System.currentTimeMillis()
        if (offline.pins.value.isEmpty() || time - checkedOffline < 5 * 60 * 1000) return
        checkedOffline = time
        viewModelScope.launch(Dispatchers.IO) {
            try { offline.sync(api) } catch (e: CancellationException) { throw e } catch (_: Exception) { checkedOffline = 0 } // si riprova al prossimo aggiornamento
        }
    }

    fun keepOffline(items: List<Item>) {
        val paths = items.map { join(path, it.name) }
        selection = emptySet()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { offline.pin(paths) }
            UploadService.startOffline(getApplication())
        }
    }

    fun dropOffline(items: List<Item>) {
        val paths = items.map { join(path, it.name) }
        selection = emptySet()
        viewModelScope.launch(Dispatchers.IO) { offline.unpin(paths) }
    }

    /** Si può aprire senza connessione? */
    fun onPhone(folder: String, item: Item): Boolean {
        val full = join(folder, item.name)
        val type = previewType(item.name)
        val dir = cacheFolder(getApplication<Application>().cacheDir, full, item, create = false)
        return if (type != null) offline.preview(full, item, type) != null || File(dir, "anteprima.$type").exists()
        else offline.copy(full, item) != null || File(dir, item.name).exists()
    }

    /** La copia già sul telefono, se c'è. */
    fun copyOf(folder: String, item: Item) = offline.copy(join(folder, item.name), item)

    fun toggle(item: Item) { selection = if (item.name in selection) selection - item.name else selection + item.name }

    /** Ripete [block] su ogni elemento; quelli non riusciti finiscono in un solo messaggio. */
    private fun <T> change(targets: List<T>, name: (T) -> String, block: (Api, T) -> Unit) {
        val api = api ?: return
        selection = emptySet()
        viewModelScope.launch {
            val failed = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                for (t in targets) {
                    ensureActive()
                    try { block(api, t) } catch (e: Exception) { failed += if (targets.size == 1) e.readable() else "${name(t)} (${e.readable()})" }
                }
            }
            if (failed.isNotEmpty()) messages.send(if (targets.size == 1) failed[0] else "Non riusciti: " + failed.joinToString())
            refresh()
        }
    }

    fun makeFolder(name: String) = change(listOf(join(path, name)), { name }) { api, p -> api.makeFolder(p) }

    fun rename(item: Item, name: String) {
        val to = join(path, name)
        change(listOf(join(path, item.name)), { name }) { api, from -> api.move(from, to); offline.moved(from, to) }
    }

    fun delete(items: List<Item>) {
        val folder = path
        change(items, { it.name }) { api, it ->
            val full = join(folder, it.name)
            api.delete(full)
            if (full in offline.pins.value) offline.unpin(listOf(full))
        }
    }

    fun startMove(items: List<Item>) {
        pending = Pending.Move(items.map { join(path, it.name) })
        selection = emptySet()
    }

    fun upload(uris: List<Uri>) {
        if (uris.isNotEmpty() && !UploadService.start(getApplication(), path, uris)) messages.trySend("Non ho il permesso di leggere questi file")
    }

    fun placePending() {
        val folder = path
        when (val p = pending) {
            is Pending.Save -> upload(p.uris)
            is Pending.Move -> {
                p.paths.forEach { cache.remove(it.substringBeforeLast('/', "")) }
                change(p.paths, { it.substringAfterLast('/') }) { api, from ->
                    val to = join(folder, from.substringAfterLast('/'))
                    api.move(from, to)
                    offline.moved(from, to)
                }
            }
            null -> {}
        }
        pending = null
    }

    fun view(item: Item) {
        if (disconnected && !onPhone(path, item)) {
            messages.trySend("Senza connessione puoi aprire solo i file offline")
            return refresh() // intanto si riprova
        }
        viewing = Viewing(path, item, if (kindOf(item.name) == Kind.Image) items.orEmpty().filter { !it.dir && kindOf(it.name) == Kind.Image } else emptyList())
    }

    /** Indirizzo e password per la riproduzione in streaming. */
    fun stream(folder: String, item: Item) = api?.let { it.url(join(folder, item.name)) to it.auth }

    /**
     * Il file sul telefono, scaricato se non c'è già. Con [preview], l'estensione di quello che manda /api/preview.
     * Con [limit], se il file è più grande arriva solo l'inizio.
     */
    suspend fun local(folder: String, item: Item, preview: String? = null, limit: Long = 0, progress: (Float?) -> Unit = {}): File {
        val api = api ?: throw ApiError("Accesso scaduto", 401)
        return withContext(Dispatchers.IO) {
            val full = join(folder, item.name)
            (if (preview != null) offline.preview(full, item, preview) else offline.copy(full, item))?.let { return@withContext it }
            val dir = cacheFolder(getApplication<Application>().cacheDir, full, item)
            val cut = limit > 0 && item.size > limit
            val file = File(dir, when { preview != null -> "anteprima.$preview"; cut -> "inizio-$limit"; else -> item.name })
            if (!file.exists()) {
                val part = File.createTempFile("parte", null, dir)
                try {
                    val context = coroutineContext
                    part.outputStream().use { out ->
                        api.download(join(folder, item.name), out, preview != null, if (cut) limit else 0) { got, total ->
                            context.ensureActive()
                            progress(if (total > 0) (got.toFloat() / total).coerceAtMost(1f) else null)
                        }
                    }
                    if (!part.renameTo(file)) throw IllegalStateException()
                } finally {
                    part.delete()
                }
            }
            dir.setLastModified(System.currentTimeMillis())
            file
        }
    }

    fun openWith(folder: String, item: Item) = transfer(folder, listOf(item)) { uris ->
        Intent(Intent.ACTION_VIEW).setDataAndType(uris[0], mime(item.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun share(folder: String, items: List<Item>) = transfer(folder, items) { uris ->
        val kinds = items.map { mime(it.name) }.distinct()
        val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
        send.type = kinds.singleOrNull() ?: kinds.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        if (uris.size == 1) send.putExtra(Intent.EXTRA_STREAM, uris[0]) else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Cassetto stesso non serve tra le destinazioni
        Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(getApplication<Application>(), MainActivity::class.java)))
    }

    /** Scarica i file e poi li passa a un'altra app. */
    private fun transfer(folder: String, items: List<Item>, intent: (List<Uri>) -> Intent) = transferring {
        val app = getApplication<Application>()
        val uris = items.mapIndexed { i, item ->
            download = Download(item.name, i + 1, items.size, 0f)
            val file = local(folder, item) { download = Download(item.name, i + 1, items.size, it) }
            FileProvider.getUriForFile(app, "it.cassetto.app.files", file)
        }
        intents.send(intent(uris))
    }

    fun saveToPhone(folder: String, items: List<Item>) = transferring {
        items.forEachIndexed { i, item -> save(folder, item, i + 1, items.size) }
        messages.send(if (items.size == 1) "Salvato in Download" else "${items.size} file salvati in Download")
    }

    private suspend fun save(folder: String, item: Item, index: Int, total: Int) = withContext(Dispatchers.IO) {
        val api = api ?: return@withContext
        val resolver = getApplication<Application>().contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, item.name)
            put(MediaStore.Downloads.MIME_TYPE, mime(item.name))
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        download = Download(item.name, index, total, 0f)
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException()
        try {
            val context = coroutineContext
            val copy = copyOf(folder, item)
            resolver.openOutputStream(uri)!!.use { out ->
                if (copy != null) copy.inputStream().use { it.copyTo(out) }
                else api.download(join(folder, item.name), out) { got, size ->
                    context.ensureActive()
                    download = Download(item.name, index, total, if (size > 0) (got.toFloat() / size).coerceAtMost(1f) else null)
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun transferring(block: suspend () -> Unit) {
        selection = emptySet()
        val previous = downloadJob
        previous?.cancel()
        downloadJob = viewModelScope.launch {
            previous?.join()
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.send(e.readable())
            } finally {
                download = null
            }
        }
    }

    fun cancelDownload() { downloadJob?.cancel() }

    /** Dove la fotocamera scriverà lo scatto. */
    fun cameraTarget(): Uri {
        val app = getApplication<Application>()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        val file = File(File(app.cacheDir, "camera").apply { mkdirs() }, "$stamp.jpg")
        return FileProvider.getUriForFile(app, "it.cassetto.app.files", file)
    }
}
