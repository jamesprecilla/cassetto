package it.cassetto.app

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** PdfRenderer apre una pagina alla volta e non sopporta più thread: tutto passa da [lock]. */
class Pdf private constructor(private val renderer: PdfRenderer) : AutoCloseable {
    private val lock = Mutex()
    private var closed = false

    /** Altezza / larghezza di ogni pagina. */
    val ratios = List(renderer.pageCount) { i -> renderer.openPage(i).use { it.height.toFloat() / it.width } }

    suspend fun render(page: Int, width: Int): Bitmap? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (closed) return@withLock null
            renderer.openPage(page).use {
                Bitmap.createBitmap(width, (width * ratios[page]).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).apply {
                    eraseColor(android.graphics.Color.WHITE)
                    it.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    override fun close() {
        CoroutineScope(Dispatchers.IO).launch { lock.withLock { closed = true; renderer.close() } }
    }

    companion object {
        fun open(file: File): Pdf = try {
            Pdf(PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)))
        } catch (_: SecurityException) {
            throw ApiError("Questo PDF è protetto da una password", 0)
        } catch (_: java.io.IOException) {
            throw ApiError("Non riesco a leggere questo PDF", 0)
        }
    }
}

private const val MAX_PIXELS = 12_000_000f

@Composable
fun PdfPages(pdf: Pdf) {
    val list = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        val view = constraints.maxWidth
        val density = LocalDensity.current
        var zoom by remember { mutableFloatStateOf(1f) }
        var x by remember { mutableFloatStateOf(0f) }
        var sharp by remember { mutableFloatStateOf(1f) } // lo zoom a cui sono disegnate le pagine: cambia a gesto finito

        /** Ingrandisce tenendo fermo il punto [at] e spostando di [pan]. */
        fun zoomTo(wanted: Float, at: Offset, pan: Offset = Offset.Zero) {
            val next = wanted.coerceIn(1f, 6f)
            val r = next / zoom
            x = ((x + at.x) * r - at.x - pan.x).coerceIn(0f, view * (next - 1))
            list.requestScrollToItem(list.firstVisibleItemIndex, ((list.firstVisibleItemScrollOffset + at.y) * r - at.y - pan.y).roundToInt())
            zoom = next
        }
        LazyColumn(
            Modifier.fillMaxSize()
                .pointerInput(view) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        do {
                            val e = awaitPointerEvent(PointerEventPass.Initial)
                            if (e.changes.count { it.pressed } > 1) {
                                zoomTo(zoom * e.calculateZoom(), e.calculateCentroid(), e.calculatePan())
                                e.changes.forEach { it.consume() }
                            }
                        } while (e.changes.any { it.pressed })
                        sharp = zoom
                    }
                }
                .pointerInput(view) { detectTapGestures(onDoubleTap = { zoomTo(if (zoom > 1f) 1f else 2.5f, it); sharp = zoom }) }
                .scrollable(rememberScrollableState { d -> val old = x; x = (x - d).coerceIn(0f, view * (zoom - 1)); old - x }, Orientation.Horizontal, enabled = zoom > 1f),
            list, verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(pdf.ratios.size) { page ->
                val ratio = pdf.ratios[page]
                val width = minOf(view * sharp, sqrt(MAX_PIXELS / ratio)).roundToInt().coerceAtLeast(1)
                val bitmap by produceState<Bitmap?>(null, pdf, page, width) {
                    if (value != null) delay(100)
                    value = pdf.render(page, width)
                }
                Box(
                    Modifier.wrapContentWidth(Alignment.Start, unbounded = true).offset { IntOffset(-x.roundToInt(), 0) }
                        .width(with(density) { (view * zoom).toDp() }).height(with(density) { (view * zoom * ratio).toDp() }).background(Color.White),
                ) {
                    bitmap?.let { Image(it.asImageBitmap(), "Pagina ${page + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
                }
            }
        }
        if (pdf.ratios.size > 1) {
            val page by remember { derivedStateOf { list.layoutInfo.visibleItemsInfo.maxByOrNull { minOf(it.offset + it.size, list.layoutInfo.viewportEndOffset) - maxOf(it.offset, 0) }?.index ?: 0 } }
            Text(
                "${page + 1} / ${pdf.ratios.size}",
                Modifier.align(Alignment.BottomCenter).padding(16.dp).background(Color(0xCC16201D), CircleShape).padding(horizontal = 14.dp, vertical = 6.dp),
                Color.White, style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}
