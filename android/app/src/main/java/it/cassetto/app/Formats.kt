package it.cassetto.app

import android.util.JsonReader
import android.util.JsonToken
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/** Testo di qualunque codifica comune. [cut]: è solo l'inizio del file, quindi l'ultima riga è a metà. */
fun decode(bytes: ByteArray, cut: Boolean): String {
    val size = if (cut) bytes.indexOfLast { it == '\n'.code.toByte() }.let { if (it > 0) it else wholeChars(bytes) } else bytes.size
    fun starts(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
    if (starts(0xFF, 0xFE)) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    if (starts(0xFE, 0xFF)) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    val from = if (starts(0xEF, 0xBB, 0xBF)) 3 else 0
    return try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, from, maxOf(0, size - from))).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, from, maxOf(0, size - from), Charset.forName("windows-1252"))
    }
}

/** Dove finisce l'ultimo carattere UTF-8 intero: il taglio può cadere in mezzo a una lettera accentata. */
private fun wholeChars(bytes: ByteArray): Int {
    var start = bytes.size - 1
    while (start > 0 && start > bytes.size - 4 && bytes[start].toInt() and 0xC0 == 0x80) start--
    if (start < 0) return 0
    val first = bytes[start].toInt() and 0xFF
    val length = if (first >= 0xF0) 4 else if (first >= 0xE0) 3 else if (first >= 0xC0) 2 else 1
    return if (start + length > bytes.size) start else bytes.size
}

fun looksLikeText(head: ByteArray): Boolean {
    if (head.size >= 2 && (head[0].toInt() and 0xFF) + (head[1].toInt() and 0xFF) == 0xFF + 0xFE) return true // UTF-16
    return head.none { it in 0..8 || it in 14..26 }
}

/** Righe da mostrare: quelle lunghissime (per esempio JSON o JavaScript compresso) vengono spezzate. */
fun lines(text: String): List<String> = text.lineSequence().flatMap { if (it.length <= 2000) sequenceOf(it) else it.chunkedSequence(2000) }.toList()

fun parseCsv(text: String, separator: Char = separatorOf(text)): List<List<String>> {
    val rows = ArrayList<List<String>>()
    var row = ArrayList<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    fun endRow() {
        row.add(cell.toString()); cell.clear()
        if (row.size > 1 || row[0].isNotEmpty()) rows.add(row)
        row = ArrayList()
    }
    while (i < text.length) {
        val c = text[i]
        when {
            quoted -> if (c != '"') cell.append(c) else if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else quoted = false
            c == '"' && cell.isEmpty() -> quoted = true
            c == separator -> { row.add(cell.toString()); cell.clear() }
            c == '\n' -> endRow()
            c == '\r' -> if (i + 1 >= text.length || text[i + 1] != '\n') endRow()
            else -> cell.append(c)
        }
        i++
    }
    if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
    return rows
}

private fun separatorOf(text: String): Char {
    var quoted = false
    val counts = mutableMapOf(',' to 0, ';' to 0, '\t' to 0, '|' to 0)
    for (c in text) {
        if (c == '"') quoted = !quoted else if (!quoted) { if (c == '\n') break; counts[c]?.let { counts[c] = it + 1 } }
    }
    return counts.maxBy { it.value }.key // a parità vince la virgola
}

/** Un valore JSON: [children] solo per oggetti e liste. */
class JsonNode(val key: String?, val value: String, val type: JsonToken, val children: List<JsonNode>?)

/** Accetta anche più valori di seguito (jsonl). I numeri restano scritti come nel file. */
fun parseJson(reader: Reader): List<JsonNode> {
    val json = JsonReader(reader)
    @Suppress("DEPRECATION")
    json.isLenient = true
    fun read(key: String?, depth: Int): JsonNode {
        if (depth > 200) throw IllegalStateException("troppi livelli")
        val type = json.peek()
        return when (type) {
            JsonToken.BEGIN_OBJECT -> {
                val list = ArrayList<JsonNode>()
                json.beginObject()
                while (json.hasNext()) list.add(read(json.nextName(), depth + 1))
                json.endObject()
                JsonNode(key, "{${list.size}}", type, list)
            }
            JsonToken.BEGIN_ARRAY -> {
                val list = ArrayList<JsonNode>()
                json.beginArray()
                while (json.hasNext()) list.add(read(list.size.toString(), depth + 1))
                json.endArray()
                JsonNode(key, "[${list.size}]", type, list)
            }
            JsonToken.BOOLEAN -> JsonNode(key, json.nextBoolean().toString(), type, null)
            JsonToken.NULL -> { json.nextNull(); JsonNode(key, "null", type, null) }
            else -> JsonNode(key, json.nextString(), type, null)
        }
    }
    val top = ArrayList<JsonNode>()
    while (json.peek() != JsonToken.END_DOCUMENT) top.add(read(top.size.toString(), 0))
    return top.singleOrNull()?.let { listOf(JsonNode(null, it.value, it.type, it.children)) } ?: top
}

/** L'immagine più grande dentro un'icona del Mac (.icns): è un PNG. */
fun pngInIcns(data: ByteArray): ByteArray? {
    val b = ByteBuffer.wrap(data)
    if (data.size < 8 || b.getInt(0) != 0x69636E73) return null
    var at = 8
    var best: IntRange? = null
    while (at + 16 <= data.size) {
        val size = b.getInt(at + 4)
        if (size < 8 || size > data.size - at) break
        if (b.getInt(at + 8) == 0x89504E47.toInt() && size - 8 > (best?.count() ?: 0)) best = at + 8 until at + size
        at += size
    }
    return best?.let(data::sliceArray)
}
