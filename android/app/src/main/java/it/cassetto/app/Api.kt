package it.cassetto.app

import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Item(val name: String, val dir: Boolean, val size: Long, val modified: Long)

/** Il server ha risposto con un errore: riprovare non serve. */
class ApiError(message: String, val code: Int) : IOException(message)

/** Le chiamate al server. Tutte bloccanti: vanno usate fuori dal thread principale. */
class Api(address: String, password: String) {
    private val base = address.trim().trimEnd('/')
    val auth = "Basic " + Base64.encodeToString("cassetto:$password".toByteArray(), Base64.NO_WRAP)

    fun list(path: String): List<Item> {
        val items = json("GET", "list", "path" to path).getJSONArray("items")
        return List(items.length()) {
            val o = items.getJSONObject(it)
            Item(o.getString("name"), o.getBoolean("dir"), o.getLong("size"), o.getLong("modified"))
        }
    }

    fun makeFolder(path: String) { json("POST", "folder", "path" to path) }
    fun move(from: String, to: String) { json("POST", "move", "from" to from, "to" to to) }
    fun delete(path: String) { json("DELETE", "file", "path" to path) }

    fun url(path: String) = "$base/api/file?path=" + URLEncoder.encode(path, "UTF-8")

    /**
     * Scarica il file, o con [preview] la versione che il telefono sa mostrare.
     * Con [limit] arrivano solo i primi byte. [progress] riceve i byte arrivati e il totale (-1 se non si sa).
     */
    fun download(path: String, out: OutputStream, preview: Boolean = false, limit: Long = 0, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val c = connect("GET", if (preview) "preview" else "file", "path" to path)
        try {
            if (preview) c.readTimeout = 120_000 // la conversione richiede qualche secondo
            if (limit > 0) c.setRequestProperty("Range", "bytes=0-${limit - 1}")
            check(c)
            val total = c.contentLengthLong
            c.inputStream.use { input -> copy(input, out) { progress(it, total) } }
        } finally {
            c.disconnect()
        }
    }

    /** [size] è negativo se non si sa. */
    fun upload(folder: String, name: String, size: Long, modified: Long, input: InputStream, progress: (Long) -> Unit) {
        val c = connect("POST", "upload", "path" to folder, "name" to name, "modified" to modified.toString())
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            if (size >= 0) c.setFixedLengthStreamingMode(size) else c.setChunkedStreamingMode(0)
            c.outputStream.use { copy(input, it, progress) }
            check(c)
        } finally {
            c.disconnect()
        }
    }

    private fun copy(input: InputStream, out: OutputStream, progress: (Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            total += n
            progress(total)
        }
    }

    private fun json(method: String, route: String, vararg query: Pair<String, String>): JSONObject {
        val c = connect(method, route, *query)
        try {
            check(c)
            return JSONObject(c.inputStream.bufferedReader().readText())
        } finally {
            c.disconnect()
        }
    }

    private fun connect(method: String, route: String, vararg query: Pair<String, String>): HttpURLConnection {
        val q = query.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        val url = URL("$base/api/$route?$q")
        if (url.protocol != "https" && !isPrivate(url.host)) throw ApiError("Per questo indirizzo serve https", 0)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 60_000
            setRequestProperty("Authorization", auth)
            setRequestProperty("X-Cassetto", "1")
        }
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code in 200..299) return
        val body = c.errorStream?.bufferedReader()?.readText().orEmpty()
        throw ApiError(runCatching { JSONObject(body).getString("error") }.getOrDefault("Errore $code"), code)
    }
}

/** Un computer di casa o di Tailscale (che cifra da sé): solo qui la password può viaggiare su HTTP semplice. */
fun isPrivate(host: String): Boolean {
    val h = host.trim('[', ']').lowercase()
    if (':' in h) return h == "::1" || h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")
    if (listOf(".local", ".lan", ".home.arpa", ".ts.net").any(h::endsWith)) return true
    if ('.' !in h) return h.firstOrNull()?.isLetter() == true // un nome della rete locale
    val n = h.split('.').map { it.toIntOrNull()?.takeIf { b -> b in 0..255 } ?: return false }
    if (n.size != 4) return false
    return n[0] == 10 || n[0] == 127 || (n[0] == 192 && n[1] == 168) || (n[0] == 172 && n[1] in 16..31) || (n[0] == 100 && n[1] in 64..127)
}

fun join(folder: String, name: String) = if (folder.isEmpty()) name else "$folder/$name"

/** Un messaggio da mostrare per qualunque errore. */
fun Throwable.readable() = when (this) {
    is ApiError -> message!!
    is java.net.MalformedURLException, is IllegalArgumentException -> "Indirizzo non valido"
    is IOException -> "Il server non risponde. Tailscale è attivo?"
    else -> "Qualcosa è andato storto"
}

/** Cartella dei file scaricati per aprirli o condividerli; Android può svuotarla quando serve spazio. */
fun cacheFolder(root: File, path: String, item: Item, create: Boolean = true): File {
    val id = "$path|${item.size}|${item.modified}".toByteArray()
    val key = java.security.MessageDigest.getInstance("SHA-256").digest(id).take(8).joinToString("") { "%02x".format(it) }
    return File(root, "open/$key").also { if (create) it.mkdirs() }
}
