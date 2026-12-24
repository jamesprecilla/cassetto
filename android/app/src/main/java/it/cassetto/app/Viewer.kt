@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package it.cassetto.app

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn as MediaOptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer

private const val TEXT_LIMIT = 4L shl 20
private const val TABLE_LIMIT = 16L shl 20
private const val JSON_LIMIT = 8L shl 20

/** Il file è arrivato, ma non si riesce a leggerlo. */
private fun unreadable(message: String = "Non riesco a leggere questo file"): Nothing = throw ApiError(message, 0)

@Composable
fun Viewer(files: Files, viewing: Viewing, snackbar: SnackbarHostState) {
    val kind = remember(viewing) { kindOf(viewing.item.name) }
    val pager = if (kind == Kind.Image) rememberPagerState(viewing.images.indexOf(viewing.item).coerceAtLeast(0)) { viewing.images.size } else null
    val item = if (pager != null) viewing.images[pager.currentPage] else viewing.item
    val dark = kind == Kind.Image || kind == Kind.Video || kind == Kind.Audio
    val fullscreen = kind == Kind.Video && LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    BackHandler { files.viewing = null }
    SystemBars(dark, fullscreen)

    Scaffold(
        containerColor = if (dark) Color.Black else MaterialTheme.colorScheme.background,
        contentWindowInsets = if (fullscreen) WindowInsets(0) else ScaffoldDefaults.contentWindowInsets,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (!fullscreen) TopAppBar(
                title = { Text(item.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { IconButton({ files.viewing = null }) { Glyph(R.drawable.ic_arrow_back, "Indietro") } },
                actions = {
                    IconButton({ files.share(viewing.folder, listOf(item)) }) { Glyph(R.drawable.ic_share, "Condividi") }
                    IconButton({ files.saveToPhone(viewing.folder, listOf(item)) }) { Glyph(R.drawable.ic_download, "Salva sul telefono") }
                    IconButton({ files.openWith(viewing.folder, item) }) { Glyph(R.drawable.ic_open_in_new, "Apri con un'altra app") }
                },
                colors = if (dark) TopAppBarDefaults.topAppBarColors(Color.Black, navigationIconContentColor = Color.White, titleContentColor = Color.White, actionIconContentColor = Color.White)
                else TopAppBarDefaults.topAppBarColors(),
            )
        },
        bottomBar = { DownloadBar(files) },
    ) { padding ->
        CompositionLocalProvider(LocalContentColor provides if (dark) Color.White else MaterialTheme.colorScheme.onBackground) {
            Box(Modifier.padding(padding).fillMaxSize()) {
                val source = Source(files, viewing.folder, item)
                when (kind) {
                    Kind.Pdf -> source.Show({ Pdf.open(file(it)) }) { PdfPages(it) }
                    Kind.Document -> source.Show({ Pdf.open(file(it, "pdf")) }) { PdfPages(it) }
                    Kind.Sheets -> source.Show({ sheets(file(it, "json")) }) { Sheets(it) }
                    Kind.Table -> source.Show({ text(TABLE_LIMIT, it).let { t -> if (extension(item.name) == "csv") parseCsv(t) else parseCsv(t, '\t') } }) { Table(it) }
                    Kind.Json -> source.Show({ json(it) }) { (nodes, text) -> if (nodes != null) JsonTree(nodes) else TextLines(text) }
                    Kind.Markdown -> {
                        val night = isSystemInDarkTheme()
                        source.Show({ markdown(text(TEXT_LIMIT, it), night) }) { Web(it) }
                    }
                    Kind.Web -> source.Show({ p -> text(TEXT_LIMIT, p).let { if (extension(item.name) == "svg") svgPage(it) else it } }) { Web(it) }
                    Kind.Image -> Gallery(files, viewing, pager!!)
                    Kind.Video, Kind.Audio -> Media(source, kind == Kind.Audio)
                    Kind.Text, Kind.Unknown -> source.Show({ lines(text(TEXT_LIMIT, it)) }) { TextLines(it) }
                }
            }
        }
    }
}

@Composable
private fun SystemBars(dark: Boolean, fullscreen: Boolean) {
    val view = LocalView.current
    val night = isSystemInDarkTheme()
    DisposableEffect(dark, fullscreen, night) {
        val bars = WindowCompat.getInsetsController((view.context as Activity).window, view)
        bars.isAppearanceLightStatusBars = !dark && !night
        bars.isAppearanceLightNavigationBars = !dark && !night
        if (fullscreen) bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars.isAppearanceLightStatusBars = !night
            bars.isAppearanceLightNavigationBars = !night
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

/** I primi [limit] byte: la copia sul telefono può essere il file intero, anche enorme. */
private fun File.head(limit: Long): ByteArray {
    val bytes = ByteArray(minOf(length(), limit).toInt())
    java.io.DataInputStream(inputStream()).use { it.readFully(bytes) }
    return bytes
}

/** Il file da mostrare e i modi di leggerlo. */
private data class Source(val files: Files, val folder: String, val item: Item) {
    suspend fun file(progress: (Float?) -> Unit, preview: String? = null) = files.local(folder, item, preview, progress = progress)

    suspend fun text(limit: Long, progress: (Float?) -> Unit): String {
        if (item.size == 0L) return ""
        if (kindOf(item.name) == Kind.Unknown) {
            val head = files.local(folder, item, limit = 8192).head(8192)
            if (!looksLikeText(head)) unreadable("Non so mostrare questo tipo di file")
        }
        return decode(files.local(folder, item, limit = limit, progress = progress).head(limit), item.size > limit)
    }

    /** L'albero, oppure il testo se il file è troppo grande o non è JSON valido. */
    suspend fun json(progress: (Float?) -> Unit): Pair<List<JsonNode>?, List<String>> {
        val text = text(JSON_LIMIT, progress)
        val nodes = if (item.size > JSON_LIMIT) null else try { parseJson(text.reader()) } catch (_: Exception) { null }
        return if (nodes.isNullOrEmpty()) null to lines(text) else nodes to emptyList()
    }

    fun sheets(file: File): List<Pair<String, List<List<String>>>> {
        val list = JSONObject(file.readText()).getJSONArray("sheets")
        return List(list.length()) { val s = list.getJSONObject(it); s.getString("name") to parseCsv(s.getString("csv"), ',') }
    }

    @Composable
    fun <T : Any> Show(load: suspend Source.((Float?) -> Unit) -> T, content: @Composable (T) -> Unit) {
        var attempt by remember(this) { mutableIntStateOf(0) }
        var value by remember(this) { mutableStateOf<T?>(null) }
        var error by remember(this) { mutableStateOf<String?>(null) }
        var progress by remember(this) { mutableStateOf<Float?>(null) }
        LaunchedEffect(this, attempt) {
            error = null
            try {
                value = withContext(Dispatchers.Default) { load { progress = it } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                error = "File troppo grande da mostrare qui"
            } catch (e: Exception) {
                error = if (e is java.io.IOException) e.readable() else "Non riesco a leggere questo file"
            }
        }
        DisposableEffect(this) { onDispose { (value as? AutoCloseable)?.close() } }
        val shown = value
        val message = error
        when {
            shown != null -> content(shown)
            message != null -> Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                Text(message, textAlign = TextAlign.Center)
                Button({ files.openWith(folder, item) }) { Text("Apri con un'altra app") }
                TextButton({ attempt++ }) { Text("Riprova") }
            }
            else -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                val p = progress
                if (p == null || p >= 1f) CircularProgressIndicator() else CircularProgressIndicator({ p })
            }
        }
    }
}

// ---- Testo, JSON, pagine web ----

@Composable
private fun TextLines(lines: List<String>) {
    if (lines.all { it.isEmpty() }) return Empty()
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
            items(lines) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp) }
        }
    }
}

@Composable
private fun Empty() = Box(Modifier.fillMaxSize(), Alignment.Center) { Text("File vuoto", color = MaterialTheme.colorScheme.onSurfaceVariant) }

private class JsonRow(val node: JsonNode, val depth: Int)

@Composable
private fun JsonTree(nodes: List<JsonNode>) {
    // Aperti all'inizio: i primi due livelli, se non sono troppo lunghi.
    val open = remember(nodes) {
        mutableStateMapOf<JsonNode, Unit>().apply {
            for (n in nodes) if (nodes.size == 1 || nodes.size * (n.children?.size ?: 0) < 200) {
                put(n, Unit)
                n.children.orEmpty().filter { c -> (c.children?.size ?: 0) in 1..20 && n.children!!.size <= 20 }.forEach { put(it, Unit) }
            }
        }
    }
    val rows by remember(nodes) {
        derivedStateOf {
            buildList {
                fun add(n: JsonNode, depth: Int) {
                    add(JsonRow(n, depth))
                    if (n in open) n.children?.forEach { add(it, depth + 1) }
                }
                nodes.forEach { add(it, 0) }
            }
        }
    }
    var whole by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        items(rows) { row ->
            val n = row.node
            Row(
                Modifier.fillMaxWidth()
                    .clickable { if (n.children == null) whole = n.value else if (n in open) open.remove(n) else open[n] = Unit }
                    .padding(start = 8.dp + 14.dp * minOf(row.depth, 12), end = 16.dp, top = 5.dp, bottom = 5.dp),
            ) {
                Box(Modifier.size(20.dp)) { if (!n.children.isNullOrEmpty()) Glyph(if (n in open) R.drawable.ic_expand_more else R.drawable.ic_chevron_right, tint = colors.onSurfaceVariant) }
                Text(
                    buildAnnotatedString {
                        n.key?.let { withStyle(SpanStyle(colors.onSurfaceVariant)) { append(it); append("  ") } }
                        withStyle(SpanStyle(if (n.children != null) colors.onSurfaceVariant else if (n.type == android.util.JsonToken.STRING) colors.onSurface else colors.primary)) { append(n.value.take(500)) }
                    },
                    Modifier.padding(start = 4.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, maxLines = 4, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    whole?.let { WholeText(it) { whole = null } }
}

/** Tutto il testo di un valore o di una cella, da leggere e copiare. */
@Composable
private fun WholeText(text: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { SelectionContainer { Text(text.take(20_000), Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) } },
        confirmButton = {
            TextButton({
                context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText(null, text))
                onDismiss()
            }) { Text("Copia") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Chiudi") } },
    )
}

private fun markdown(text: String, night: Boolean): String {
    val extensions = listOf(TablesExtension.create(), TaskListItemsExtension.create())
    val body = HtmlRenderer.builder().extensions(extensions).build().render(Parser.builder().extensions(extensions).build().parse(text))
    val (fg, bg, dim, line) = if (night) listOf("#E6ECE9", "#101413", "#1C2321", "#3A4541") else listOf("#16201D", "#F5F7F5", "#E8EDEA", "#CBD4CF")
    val link = if (night) "#6FD3BE" else "#0F6B5C"
    return """<meta name="viewport" content="width=device-width"><style>
        body{margin:16px;font:16px/1.55 sans-serif;color:$fg;background:$bg;overflow-wrap:break-word}
        a{color:$link} h1,h2,h3{line-height:1.25} img{max-width:100%}
        code,pre{font:14px/1.45 monospace;background:$dim;border-radius:4px} code{padding:1px 4px} pre{padding:12px;overflow-x:auto} pre code{padding:0}
        table{display:block;overflow-x:auto;border-collapse:collapse} td,th{border:1px solid $line;padding:6px 10px}
        blockquote{margin-left:0;padding-left:14px;border-left:3px solid $line} hr{border:0;border-top:1px solid $line}
        li:has(>input){list-style:none;margin-left:-20px}</style>$body"""
}

private fun svgPage(svg: String) =
    """<meta name="viewport" content="width=device-width"><body style="margin:0;background:#fff"><img style="width:100%" src="data:image/svg+xml;base64,${android.util.Base64.encodeToString(svg.toByteArray(), android.util.Base64.NO_WRAP)}">"""

/** Senza JavaScript, senza rete e senza accesso agli altri file: una pagina salvata qui si può solo guardare. */
@Composable
private fun Web(html: String) {
    AndroidView(
        factory = { context ->
            WebView(context).apply {
                settings.apply {
                    javaScriptEnabled = false
                    blockNetworkLoads = true
                    allowFileAccess = false
                    allowContentAccess = false
                    builtInZoomControls = true
                    displayZoomControls = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (request.url.scheme in listOf("http", "https", "mailto") && request.hasGesture()) {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                        }
                        return true
                    }
                }
                loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        },
        modifier = Modifier.fillMaxSize().clipToBounds(),
        onRelease = { it.destroy() },
    )
}

// ---- Tabelle ----

@Composable
private fun Sheets(sheets: List<Pair<String, List<List<String>>>>) {
    var shown by remember { mutableIntStateOf(0) }
    Column {
        if (sheets.size > 1) PrimaryScrollableTabRow(shown, edgePadding = 8.dp) {
            sheets.forEachIndexed { i, s -> Tab(i == shown, { shown = i }, text = { Text(s.first) }) }
        }
        key(shown) { Table(sheets[shown].second) }
    }
}

private val NUMBER = Regex("""[^\p{L}\d]{0,3}\d[\d.,' ]*\s?\p{Sc}?%?""")

@Composable
private fun Table(rows: List<List<String>>) {
    if (rows.isEmpty()) return Empty()
    val scroll = rememberScrollState()
    var whole by remember { mutableStateOf<String?>(null) }
    val sample = remember(rows) { rows.take(200) }
    val columns = remember(rows) { rows.maxOf { it.size } }
    // Larghezza in caratteri di ogni colonna, e se contiene soprattutto numeri.
    val widths = remember(rows) { List(columns) { c -> (sample.maxOf { it.getOrElse(c) { "" }.length }).coerceIn(4, 30) * 8 + 24 } }
    val numeric = remember(rows) {
        List(columns) { c -> sample.drop(1).map { it.getOrElse(c) { "" } }.filter { it.isNotBlank() }.let { v -> v.isNotEmpty() && v.count(NUMBER::matches) * 2 > v.size } }
    }
    val starts = remember(rows) { widths.runningFold(0) { a, w -> a + w } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val view = maxWidth.value
        // Si disegnano solo le colonne visibili: una tabella può averne centinaia.
        val visible by remember(rows, view) {
            derivedStateOf {
                val x = with(density) { scroll.value.toDp().value }
                val first = starts.indexOfLast { it <= x }.coerceIn(0, columns - 1)
                val last = starts.indexOfFirst { it >= x + view }.let { if (it < 0) columns else it }.coerceIn(first + 1, columns)
                first until last
            }
        }

        @Composable
        fun Cells(row: List<String>, head: Boolean) = Row(
            Modifier.width(starts.last().dp).background(if (head) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent).height(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(starts[visible.first].dp))
            for (c in visible) {
                val cell = row.getOrElse(c) { "" }
                Text(
                    cell.replace('\n', ' '),
                    Modifier.width(widths[c].dp).fillMaxHeight().clickable(enabled = cell.isNotEmpty()) { whole = cell }.padding(horizontal = 12.dp).wrapContentHeight(),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp,
                    fontWeight = if (head) FontWeight.SemiBold else null, textAlign = if (numeric[c]) TextAlign.End else null,
                )
            }
        }
        Box(Modifier.fillMaxSize().horizontalScroll(scroll)) {
            LazyColumn(Modifier.width(maxOf(starts.last().toFloat(), view).dp).fillMaxHeight(), contentPadding = PaddingValues(bottom = 24.dp)) {
                stickyHeader { Cells(rows[0], true) }
                itemsIndexed(rows) { i, row ->
                    if (i > 0) {
                        Cells(row, false)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
    whole?.let { WholeText(it) { whole = null } }
}

// ---- Immagini ----

@Composable
private fun Gallery(files: Files, viewing: Viewing, pager: androidx.compose.foundation.pager.PagerState) {
    var zoomed by remember { mutableStateOf(false) }
    HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed, key = { viewing.images[it].name }) { page ->
        val item = viewing.images[page]
        Source(files, viewing.folder, item).Show({ picture(this, it) }) { drawable ->
            Zoomable(drawable, page == pager.currentPage) { zoomed = it }
        }
    }
}

private suspend fun picture(source: Source, progress: (Float?) -> Unit): Drawable {
    val ext = extension(source.item.name)
    if (ext == "icns") return draw(ByteBuffer.wrap(pngInIcns(source.file(progress).readBytes()) ?: unreadable()))
    if (ext in CONVERTED_IMAGES) return draw(source.file(progress, "jpg"))
    val file = source.file(progress)
    return try {
        draw(file)
    } catch (e: java.io.IOException) {
        if (ext !in setOf("heic", "heif", "avif", "ico")) unreadable()
        draw(source.file(progress, "jpg")) // un telefono vecchio può non conoscere il formato
    }
}

private fun draw(from: Any): Drawable {
    val source = if (from is File) ImageDecoder.createSource(from) else ImageDecoder.createSource(from as ByteBuffer)
    return ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
        val side = maxOf(info.size.width, info.size.height)
        if (side > 4096) decoder.setTargetSize((info.size.width * 4096L / side).toInt().coerceAtLeast(1), (info.size.height * 4096L / side).toInt().coerceAtLeast(1))
    }
}

@Composable
private fun Zoomable(drawable: Drawable, current: Boolean, onZoomed: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(current) { if (!current) { scale = 1f; offset = Offset.Zero } }
    LaunchedEffect(scale > 1f, current) { if (current) onZoomed(scale > 1f) }
    Box(
        Modifier.fillMaxSize().clipToBounds()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { tap ->
                    if (scale > 1f) { scale = 1f; offset = Offset.Zero } else {
                        scale = 3f
                        offset = (Offset(size.width / 2f, size.height / 2f) - tap) * 2f
                    }
                })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val e = awaitPointerEvent()
                        if (e.changes.size > 1 || scale > 1f) {
                            val next = (scale * e.calculateZoom()).coerceIn(1f, 8f)
                            val at = e.calculateCentroid() - Offset(size.width / 2f, size.height / 2f)
                            val moved = if (at.isSpecified()) at - (at - offset) * (next / scale) + e.calculatePan() else offset
                            val x = size.width * (next - 1) / 2
                            val y = size.height * (next - 1) / 2
                            scale = next
                            offset = Offset(moved.x.coerceIn(-x, x), moved.y.coerceIn(-y, y))
                            e.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (e.changes.any { it.pressed })
                }
            }
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
    ) {
        AndroidView({ ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } }, Modifier.fillMaxSize()) {
            it.setImageDrawable(drawable)
            (drawable as? Animatable)?.start()
        }
    }
}

private fun Offset.isSpecified() = this != Offset.Unspecified

// ---- Audio e video ----

@Composable
private fun Media(source: Source, audio: Boolean) {
    if (extension(source.item.name) in CONVERTED_SOUNDS) source.Show({ Uri.fromFile(file(it, "wav")) }) { Player(source, it, audio) }
    else Player(source, remember { source.files.copyOf(source.folder, source.item)?.let(Uri::fromFile) }, audio)
}

/** Si riproduce mentre arriva, senza scaricare prima tutto il file. [local]: un file già sul telefono. */
@MediaOptIn(UnstableApi::class)
@Composable
private fun Player(source: Source, local: Uri?, audio: Boolean) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    val player = remember {
        val (url, auth) = source.files.stream(source.folder, source.item) ?: ("" to "")
        val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(mapOf("Authorization" to auth))
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)))
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
            .build().apply {
                setMediaItem(MediaItem.fromUri(local ?: Uri.parse(url)))
                playWhenReady = true
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { failed = true }
                })
                prepare()
            }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }
    if (failed) Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text("Non riesco a riprodurre questo file", textAlign = TextAlign.Center)
        Button({ source.files.openWith(source.folder, source.item) }) { Text("Apri con un'altra app") }
    } else AndroidView(
        factory = {
            PlayerView(it).apply {
                this.player = player
                setBackgroundColor(Color.Black.toArgb())
                setShowNextButton(false)
                setShowPreviousButton(false)
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                if (audio) {
                    controllerShowTimeoutMs = 0
                    controllerHideOnTouch = false
                    defaultArtwork = it.getDrawable(R.drawable.ic_music_note)?.mutate()?.apply { setTint(0xFF2A3330.toInt()) }
                    showController()
                }
                keepScreenOn = !audio
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.player = null },
    )
}
