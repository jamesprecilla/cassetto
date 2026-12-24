package it.cassetto.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * I file e le cartelle scelti per restare sul telefono, e gli elenchi delle cartelle già viste.
 * Le copie stanno in [files] con gli stessi percorsi del server; [previews] ha le versioni già convertite.
 */
class Offline private constructor(private val context: Context) {
    private val root = File(context.filesDir, "offline")
    private val files = File(root, "file")
    private val previews = File(root, "anteprime")
    private val lists = File(root, "elenchi")
    private val saved = AtomicFile(File(root, "scelti.json"))
    private val busy = Mutex()

    private val chosen: MutableStateFlow<Set<String>>
    val pins: StateFlow<Set<String>>

    /** Cambia quando cambiano le copie sul telefono. */
    val version = MutableStateFlow(0)

    init {
        root.mkdirs()
        chosen = MutableStateFlow(runCatching { JSONArray(String(saved.readFully())).let { a -> List(a.length()) { a.getString(it) }.toSet() } }.getOrDefault(emptySet()))
        pins = chosen
    }

    companion object {
        @Volatile private var instance: Offline? = null
        fun of(context: Context) = instance ?: synchronized(this) { instance ?: Offline(context.applicationContext).also { instance = it } }
    }

    // ---- Scelte ----

    @Synchronized
    private fun choose(change: (Set<String>) -> Set<String>) {
        chosen.update(change)
        val out = saved.startWrite()
        try { out.write(JSONArray(chosen.value.toList()).toString().toByteArray()); saved.finishWrite(out) } catch (e: IOException) { saved.failWrite(out) }
        OfflineJob.schedule(context, chosen.value.isNotEmpty())
    }

    /** Una cartella scelta comprende tutto quello che contiene. */
    fun covers(path: String) = pinOf(path) != null
    fun pinOf(path: String) = pins.value.firstOrNull { path == it || path.startsWith("$it/") }

    fun pin(paths: List<String>) = choose { old -> (old + paths).let { all -> all.filterNot { p -> all.any { p.startsWith("$it/") } }.toSet() } }

    fun unpin(paths: List<String>) {
        choose { it - paths.toSet() }
        for (p in paths) { File(files, p).deleteRecursively(); previewsOf(p).forEach { it.deleteRecursively() } }
        version.update { it + 1 }
    }

    /** Dopo aver rinominato o spostato dall'app: la scelta e la copia seguono il file. */
    fun moved(from: String, to: String) {
        if (covers(from) || pins.value.any { it.startsWith("$from/") }) {
            choose { old -> old.map { if (it == from) to else if (it.startsWith("$from/")) to + it.removePrefix(from) else it }.toSet() }
            val target = File(files, to)
            target.parentFile?.mkdirs()
            File(files, from).renameTo(target) // se non riesce, la prossima sincronizzazione riscarica
            version.update { it + 1 }
        }
    }

    fun clear() {
        choose { emptySet() }
        listOf(files, previews, lists).forEach { it.deleteRecursively() }
        version.update { it + 1 }
    }

    // ---- Copie ----

    private fun File.matches(item: Item) = isFile && length() == item.size && lastModified() / 1000 == item.modified / 1000
    private fun previewFile(path: String, type: String) = File(previews, "$path.$type")
    private fun previewsOf(path: String) = listOf(File(previews, path)) + listOf("pdf", "json", "jpg", "wav").map { previewFile(path, it) }

    fun copy(path: String, item: Item): File? = File(files, path).takeIf { it.matches(item) }
    fun preview(path: String, item: Item, type: String): File? = previewFile(path, type).takeIf { it.isFile && it.lastModified() / 1000 == item.modified / 1000 }

    // ---- Elenchi ----

    private fun listFile(path: String) = File(lists, MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).joinToString("") { "%02x".format(it) })

    fun saveList(path: String, items: List<Item>) {
        val json = JSONArray()
        for (i in items) json.put(JSONObject().put("n", i.name).put("d", i.dir).put("s", i.size).put("m", i.modified))
        runCatching {
            lists.mkdirs()
            val part = File.createTempFile("parte", null, lists)
            part.writeText(json.toString())
            part.renameTo(listFile(path))
        }
    }

    fun savedList(path: String): List<Item>? = runCatching {
        val a = JSONArray(listFile(path).readText())
        List(a.length()) { a.getJSONObject(it).run { Item(getString("n"), getBoolean("d"), getLong("s"), getLong("m")) } }
    }.getOrNull()

    fun forgetList(path: String) { listFile(path).delete() }

    // ---- Sincronizzazione ----

    /** Porta sul telefono le novità del server e toglie quello che non serve più. Restituisce i file non riusciti. */
    suspend fun sync(api: Api, progress: (index: Int, total: Int, name: String, fraction: Float?) -> Unit = { _, _, _, _ -> }): List<String> = busy.withLock {
        if (pins.value.isEmpty()) return emptyList()
        val seen = HashMap<String, List<Item>>()
        suspend fun list(path: String): List<Item> = seen.getOrPut(path) {
            coroutineContext.ensureActive()
            api.list(path).also { saveList(path, it) }
        }
        // Un elenco principale vuoto fa pensare a un guasto del server: meglio non toccare le copie.
        if (list("").isEmpty()) return emptyList()

        val wanted = LinkedHashMap<String, Item>()
        suspend fun collect(folder: String) {
            for (i in list(folder)) if (i.dir) collect(join(folder, i.name)) else wanted[join(folder, i.name)] = i
        }
        val gone = ArrayList<String>()
        for (pin in pins.value) {
            val parent = pin.substringBeforeLast('/', "")
            val item = try { list(parent) } catch (e: ApiError) { if (e.code == 404) emptyList() else throw e }.firstOrNull { it.name == pin.substringAfterLast('/') }
            when {
                item == null -> gone += pin
                item.dir -> collect(pin)
                else -> wanted[pin] = item
            }
        }
        if (gone.isNotEmpty()) unpin(gone)

        val missing = wanted.filter { (p, i) -> copy(p, i) == null || previewType(i.name)?.let { preview(p, i, it) == null } == true }
        val failed = ArrayList<String>()
        var n = 0
        for ((path, item) in missing) {
            n++
            if (!covers(path)) continue // tolto mentre si scaricava
            progress(n, missing.size, item.name, null)
            try {
                if (copy(path, item) == null) fetch(api, path, item, File(files, path), false) { progress(n, missing.size, item.name, it) }
                val type = previewType(item.name)
                if (type != null && preview(path, item, type) == null) {
                    try { fetch(api, path, item, previewFile(path, type), true) {} } catch (e: ApiError) { if (e.code != 422 && e.code != 413) throw e } // non convertibile: resta l'originale
                }
                version.update { it + 1 }
            } catch (e: ApiError) {
                if (e.code == 401 || e.code == 0) throw e
                failed += "${item.name} (${e.readable()})"
            }
        }
        // Via le copie di file eliminati, spostati o non più scelti.
        val keep = HashSet<File>()
        for ((p, i) in wanted) if (covers(p)) { keep += File(files, p); previewType(i.name)?.let { keep += previewFile(p, it) } }
        var removed = false
        for (dir in listOf(files, previews)) dir.walkBottomUp().forEach {
            if (it != dir && (if (it.isDirectory) it.list().isNullOrEmpty() else it !in keep)) removed = it.delete() || removed
        }
        if (removed) version.update { it + 1 }
        failed
    }

    private suspend fun fetch(api: Api, path: String, item: Item, to: File, preview: Boolean, progress: (Float?) -> Unit) {
        if (root.usableSpace < item.size + (100L shl 20)) throw ApiError("Spazio sul telefono insufficiente", 0)
        val dir = to.parentFile!!
        if (dir.isFile) dir.delete()
        dir.mkdirs()
        if (to.isDirectory) to.deleteRecursively()
        val context = coroutineContext
        val part = File.createTempFile("parte", null, root)
        try {
            part.outputStream().use { out ->
                api.download(path, out, preview) { got, total ->
                    context.ensureActive()
                    progress(if (total > 0) (got.toFloat() / total).coerceAtMost(1f) else null)
                }
            }
            part.setLastModified(item.modified)
            if (!part.renameTo(to)) throw ApiError("Non riesco a salvare il file", 0)
        } finally {
            part.delete()
        }
    }
}

/** Ogni tanto, su Wi-Fi, aggiorna le copie anche se l'app è chiusa. */
class OfflineJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        private const val ID = 1

        fun schedule(context: Context, on: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!on) return scheduler.cancel(ID)
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, OfflineJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(3 * 60 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val api = Settings(this).api() ?: return false
        scope.launch {
            runCatching { Offline.of(this@OfflineJob).sync(api) } // se il server non risponde si riprova al prossimo giro
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.cancel()
        return false
    }
}
