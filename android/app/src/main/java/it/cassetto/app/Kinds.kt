package it.cassetto.app

import android.webkit.MimeTypeMap
import androidx.annotation.DrawableRes

/** Come si mostra un file. */
enum class Kind { Pdf, Document, Sheets, Table, Json, Markdown, Web, Image, Video, Audio, Text, Unknown }

private fun set(names: String) = names.split(' ').toSet()

private val DOCUMENTS = set("doc docx docm dot dotx odt ott rtf")
private val SLIDES = set("ppt pptx pptm pps ppsx potx odp")
private val SHEETS = set("xls xlsx xlsm xlsb xltx ods")
private val TABLES = set("csv tsv tab")
private val JSON = set("json jsonl ndjson geojson ipynb")
private val PICTURES = set("png jpg jpeg webp gif bmp heic heif avif ico icns")
private val VIDEOS = set("mp4 mov m4v mkv webm 3gp")
private val SOUNDS = set("mp3 wav m4a m4b flac aac ogg oga opus")
private val TEXTS = set("txt log yml yaml toml ini conf env sql sh py js ts css xml java kt go rs c h cpp swift rb php srt vtt")

/** Immagini e audio che Android non sa leggere: il server li converte. */
val CONVERTED_IMAGES = set("tif tiff psd dng cr2 cr3 crw nef nrw arw sr2 orf rw2 raf pef srw")
val CONVERTED_SOUNDS = set("aif aiff aifc caf")

fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

fun kindOf(name: String): Kind = when (extension(name)) {
    "pdf" -> Kind.Pdf
    in DOCUMENTS, in SLIDES -> Kind.Document
    in SHEETS -> Kind.Sheets
    in TABLES -> Kind.Table
    in JSON -> Kind.Json
    "md", "markdown" -> Kind.Markdown
    "html", "htm", "svg" -> Kind.Web
    in PICTURES, in CONVERTED_IMAGES -> Kind.Image
    in VIDEOS -> Kind.Video
    in SOUNDS, in CONVERTED_SOUNDS -> Kind.Audio
    in TEXTS -> Kind.Text
    else -> Kind.Unknown // si guarda il contenuto: può essere testo
}

/** Se per mostrare il file serve la versione convertita dal server, la sua estensione. */
fun previewType(name: String): String? = when {
    kindOf(name) == Kind.Document -> "pdf"
    kindOf(name) == Kind.Sheets -> "json"
    extension(name) in CONVERTED_IMAGES -> "jpg"
    extension(name) in CONVERTED_SOUNDS -> "wav"
    else -> null
}

@DrawableRes
fun iconOf(name: String) = when (kindOf(name)) {
    Kind.Pdf -> R.drawable.ic_picture_as_pdf
    Kind.Document -> if (extension(name) in SLIDES) R.drawable.ic_slideshow else R.drawable.ic_description
    Kind.Sheets, Kind.Table -> R.drawable.ic_table
    Kind.Json -> R.drawable.ic_data_object
    Kind.Image -> R.drawable.ic_image
    Kind.Video -> R.drawable.ic_movie
    Kind.Audio -> R.drawable.ic_music_note
    else -> if (extension(name) == "svg") R.drawable.ic_image else if (extension(name) in setOf("zip", "7z", "rar", "gz", "tar")) R.drawable.ic_folder_zip else R.drawable.ic_description
}

/** Il tipo da dichiarare alle altre app. */
fun mime(name: String): String = when (kindOf(name)) {
    Kind.Text, Kind.Markdown, Kind.Json -> "text/plain"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(name)) ?: "application/octet-stream"
}
