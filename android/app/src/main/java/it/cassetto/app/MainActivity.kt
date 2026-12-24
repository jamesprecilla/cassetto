package it.cassetto.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val files by viewModels<Files>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent { CassettoTheme { if (files.signedIn) Home(files) else SignIn(files) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        files.refresh()
    }

    /** "Condividi" da un'altra app: si sceglie la cartella e poi si salva. */
    private fun receive(intent: Intent) {
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }.filter { it.scheme == "content" && it.authority != "it.cassetto.app.files" }
        if (uris.isEmpty()) files.messages.trySend("Qui si possono salvare solo file") else { files.viewing = null; files.pending = Pending.Save(uris) }
    }
}

private val Light = lightColorScheme(
    primary = Color(0xFF0F6B5C), onPrimary = Color.White, primaryContainer = Color(0xFFCDE9E1), onPrimaryContainer = Color(0xFF00382E),
    secondaryContainer = Color(0xFFDCE8E3), onSecondaryContainer = Color(0xFF16201D),
    background = Color(0xFFF5F7F5), onBackground = Color(0xFF16201D), surface = Color(0xFFF5F7F5), onSurface = Color(0xFF16201D),
    onSurfaceVariant = Color(0xFF5C6964), outlineVariant = Color(0xFFDFE5E1),
    surfaceContainerLow = Color.White, surfaceContainer = Color(0xFFEBF0ED), surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFDFE5E1),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF6FD3BE), onPrimary = Color(0xFF00382E), primaryContainer = Color(0xFF0B5044), onPrimaryContainer = Color(0xFFCDE9E1),
    secondaryContainer = Color(0xFF2A3330), onSecondaryContainer = Color(0xFFE6ECE9),
    background = Color(0xFF101413), onBackground = Color(0xFFE6ECE9), surface = Color(0xFF101413), onSurface = Color(0xFFE6ECE9),
    onSurfaceVariant = Color(0xFF98A6A0), outlineVariant = Color(0xFF2A3330),
    surfaceContainerLow = Color(0xFF181E1C), surfaceContainer = Color(0xFF1C2321), surfaceContainerHigh = Color(0xFF202826), surfaceContainerHighest = Color(0xFF2A3330),
)

@Composable
private fun CassettoTheme(content: @Composable () -> Unit) =
    MaterialTheme(if (isSystemInDarkTheme()) Dark else Light) { Surface(color = MaterialTheme.colorScheme.background, content = content) }

@Composable
fun Glyph(@DrawableRes id: Int, label: String? = null, tint: Color = LocalContentColor.current) =
    Icon(painterResource(id), label, tint = tint)

@Composable
private fun SignIn(files: Files) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(files.address) }
    var password by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun enter() {
        if (busy || address.isBlank() || password.isBlank()) return
        busy = true
        scope.launch { error = files.signIn(address, password); busy = false }
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp).widthIn(max = 480.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Text("Cassetto", style = MaterialTheme.typography.headlineLarge)
        OutlinedTextField(
            address, { address = it }, Modifier.fillMaxWidth(), label = { Text("Indirizzo del server") }, placeholder = { Text("http://100.64.0.1:8098") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
            isError = error != null, supportingText = error?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onGo = { enter() }),
        )
        Button({ enter() }, Modifier.fillMaxWidth(), enabled = !busy && address.isNotBlank() && password.isNotBlank()) { Text(if (busy) "Mi collego…" else "Entra") }
    }
}

@Composable
private fun Home(files: Files) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { files.messages.receiveAsFlow().collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(Unit) {
        files.intents.receiveAsFlow().collect {
            try { context.startActivity(it) } catch (_: ActivityNotFoundException) { files.messages.send("Nessuna app sa aprire questo file") }
        }
    }
    val holder = rememberSaveableStateHolder() // l'elenco ritrova la sua posizione quando si chiude un file
    val viewing = files.viewing
    if (viewing != null) key(viewing) { Viewer(files, viewing, snackbar) } else holder.SaveableStateProvider("elenco") { Browser(files, snackbar) }
}

private enum class Ask { Folder, Rename, Delete }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Browser(files: Files, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val upload by UploadService.current.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Item?>(null) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var menu by remember { mutableStateOf(false) }
    var photo by rememberSaveable { mutableStateOf<Uri?>(null) }

    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun allowNotifications() { if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    fun send(uris: List<Uri>) {
        if (uris.isEmpty()) return
        files.upload(uris)
        allowNotifications()
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { send(it) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { send(it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) photo?.let { send(listOf(it)) } }

    val folders = rememberSaveableStateHolder()
    val pins by files.offline.pins.collectAsState()
    val copies by files.offline.version.collectAsState()
    var leaving by remember { mutableStateOf(false) }
    val selecting = files.selection.isNotEmpty()
    BackHandler(files.path.isNotEmpty()) { files.up() }
    BackHandler(selecting) { files.selection = emptySet() }

    Scaffold(
        topBar = {
            if (selecting) TopAppBar(
                title = { Text(if (files.selection.size == 1) "1 selezionato" else "${files.selection.size} selezionati") },
                navigationIcon = { IconButton({ files.selection = emptySet() }) { Glyph(R.drawable.ic_close, "Annulla selezione") } },
                actions = { IconButton({ files.selection = files.items.orEmpty().map { it.name }.toSet() }) { Glyph(R.drawable.ic_select_all, "Seleziona tutto") } },
                colors = TopAppBarDefaults.topAppBarColors(MaterialTheme.colorScheme.secondaryContainer),
            ) else TopAppBar(
                title = { Text(files.path.substringAfterLast('/').ifEmpty { "Cassetto" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (files.path.isNotEmpty()) IconButton({ files.up() }) { Glyph(R.drawable.ic_arrow_back, "Indietro") } },
                actions = {
                    if (files.path.isEmpty()) Box {
                        IconButton({ menu = true }) { Glyph(R.drawable.ic_more_vert, "Altro") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Esci") }, { menu = false; if (pins.isEmpty()) files.signOut(forget = true) else leaving = true }, leadingIcon = { Glyph(R.drawable.ic_logout) })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (files.pending == null && !selecting) FloatingActionButton({ adding = true }, containerColor = MaterialTheme.colorScheme.primary) { Glyph(R.drawable.ic_add, "Aggiungi") }
        },
        bottomBar = {
            Column {
                upload?.let { u ->
                    Progress((if (u.offline) "Offline" else "Carico").let { if (u.total > 1) "$it: ${u.index} di ${u.total} · " else if (u.offline) "$it: " else "$it " } + u.name, u.fraction) { UploadService.cancel(context) }
                }
                DownloadBar(files)
                if (selecting) SelectionBar(files, pins, ::allowNotifications) { ask = Ask.Delete }
                files.pending?.let { p ->
                    PendingBar(p, onFolder = { ask = Ask.Folder }, onCancel = { files.pending = null }) {
                        if (p is Pending.Save) allowNotifications()
                        files.placePending()
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
        if (files.disconnected && files.items != null) Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 20.dp, vertical = 8.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            Glyph(R.drawable.ic_cloud_off, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Server non raggiungibile: si aprono solo i file offline", style = MaterialTheme.typography.bodyMedium)
        }
        PullToRefreshBox(files.loading && files.items != null, { files.refresh() }, Modifier.fillMaxSize()) {
            val items = files.items
            when {
                items == null && files.error != null -> Message(files.error!!) { OutlinedButton({ files.refresh() }) { Text("Riprova") } }
                items == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                items.isEmpty() -> Message("Cartella vuota") {}
                else -> folders.SaveableStateProvider(files.path) {
                    LazyColumn(Modifier.fillMaxSize(), rememberLazyListState(), contentPadding = PaddingValues(bottom = 96.dp)) {
                        items(items, key = { it.name }) { item ->
                            ItemRow(
                                item, if (selecting) item.name in files.selection else null,
                                offline = remember(item, pins, copies) {
                                    val full = join(files.path, item.name)
                                    if (!files.offline.covers(full)) null else item.dir || files.offline.copy(full, item) != null
                                },
                                dim = files.disconnected && remember(item, copies, files.disconnected) { !item.dir && !files.onPhone(files.path, item) },
                                onOpen = {
                                    when {
                                        selecting -> files.toggle(item)
                                        item.dir -> files.go(join(files.path, item.name))
                                        else -> files.view(item)
                                    }
                                },
                                onSelect = { if (files.pending == null) files.toggle(item) },
                                onMore = { selected = item },
                            )
                        }
                    }
                }
            }
        }
        }
    }

    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Uscire?") },
        text = { Text("Le copie offline verranno tolte da questo telefono. Sul server non cambia niente.") },
        confirmButton = { TextButton({ leaving = false; files.signOut(forget = true) }) { Text("Esci") } },
        dismissButton = { TextButton({ leaving = false }) { Text("Annulla") } },
    )

    if (adding) Sheet({ adding = false }) { close ->
        Action(R.drawable.ic_upload_file, "Carica file") { close(); pickFiles.launch(arrayOf("*/*")) }
        Action(R.drawable.ic_photo_library, "Foto e video") { close(); pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
        Action(R.drawable.ic_photo_camera, "Scatta una foto") {
            close()
            val target = files.cameraTarget()
            photo = target
            try { camera.launch(target) } catch (_: ActivityNotFoundException) { files.messages.trySend("Nessuna fotocamera") }
        }
        Action(R.drawable.ic_create_new_folder, "Nuova cartella") { close(); ask = Ask.Folder }
    }

    val item = selected
    if (item != null && ask == null) Sheet({ selected = null }) { close ->
        Text(item.name, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        if (!item.dir) {
            Action(R.drawable.ic_open_in_new, "Apri con un'altra app") { close(); files.openWith(files.path, item) }
            Action(R.drawable.ic_share, "Condividi") { close(); files.share(files.path, listOf(item)) }
            Action(R.drawable.ic_download, "Salva sul telefono") { close(); files.saveToPhone(files.path, listOf(item)) }
        }
        val full = join(files.path, item.name)
        val pin = remember(pins, full) { files.offline.pinOf(full) }
        when (pin) {
            null -> Action(R.drawable.ic_offline_pin, "Rendi disponibile offline") { close(); allowNotifications(); files.keepOffline(listOf(item)) }
            full -> Action(R.drawable.ic_offline_pin, "Togli da offline") { close(); files.dropOffline(listOf(item)) }
            else -> Text(
                "Offline insieme alla cartella ${pin.substringAfterLast('/')}",
                Modifier.padding(horizontal = 24.dp, vertical = 14.dp), MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Action(R.drawable.ic_drive_file_move, "Sposta") { close(); files.startMove(listOf(item)) }
        Action(R.drawable.ic_edit, "Rinomina") { ask = Ask.Rename }
        Action(R.drawable.ic_delete, "Elimina", MaterialTheme.colorScheme.error) { ask = Ask.Delete }
    }

    val done = { ask = null; selected = null }
    when (ask) {
        Ask.Folder -> NameDialog("Nuova cartella", "", "Crea", done) { files.makeFolder(it) }
        Ask.Rename -> item?.let { NameDialog("Rinomina", it.name, "Rinomina", done) { name -> files.rename(it, name) } }
        Ask.Delete -> {
            val targets = item?.let(::listOf) ?: files.selected
            AlertDialog(
                onDismissRequest = done,
                title = { Text(targets.singleOrNull()?.let { "Eliminare ${it.name}?" } ?: "Eliminare ${targets.size} elementi?") },
                text = { Text(if (targets.size == 1) "Resta nel cestino del server per 30 giorni." else "Restano nel cestino del server per 30 giorni.") },
                confirmButton = { TextButton({ done(); files.delete(targets) }) { Text("Elimina", color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(done) { Text("Annulla") } },
            )
        }
        null -> {}
    }
}

/** [checked] è null quando non si sta selezionando; [offline] è null se il file non è scelto, falso se la copia deve ancora arrivare. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemRow(item: Item, checked: Boolean?, offline: Boolean?, dim: Boolean, onOpen: () -> Unit, onSelect: () -> Unit, onMore: () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val tint = if (item.dir) (if (dark) Color(0xFFE8B04B) else Color(0xFFB9770E)) else when (kindOf(item.name)) {
        Kind.Image -> if (dark) Color(0xFF8FC7F2) else Color(0xFF2B6CA3)
        Kind.Video -> if (dark) Color(0xFFC9B1F0) else Color(0xFF6A4BA3)
        Kind.Audio -> if (dark) Color(0xFFF0AFC6) else Color(0xFFA33A65)
        Kind.Pdf -> if (dark) Color(0xFFF2A99F) else Color(0xFFB23A2A)
        Kind.Sheets, Kind.Table -> if (dark) Color(0xFF9AD6A4) else Color(0xFF2E7D43)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val date = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.ITALIAN).format(Date(item.modified))
    ListItem(
        headlineContent = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (offline != null) Icon(
                    painterResource(if (offline) R.drawable.ic_offline_pin else R.drawable.ic_sync), if (offline) "Offline" else "Copia offline in arrivo",
                    Modifier.padding(end = 4.dp).size(16.dp), if (offline) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                )
                Text(if (item.dir) date else Formatter.formatShortFileSize(context, item.size) + " · " + date)
            }
        },
        leadingContent = {
            if (checked == true) Glyph(R.drawable.ic_check_circle, "Selezionato", MaterialTheme.colorScheme.primary)
            else Glyph(if (item.dir) R.drawable.ic_folder else iconOf(item.name), tint = tint)
        },
        trailingContent = { if (checked == null) IconButton(onMore) { Glyph(R.drawable.ic_more_vert, "Azioni per ${item.name}") } },
        colors = ListItemDefaults.colors(containerColor = if (checked == true) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
        modifier = Modifier.combinedClickable(onLongClick = onSelect, onClick = onOpen).alpha(if (dim) 0.45f else 1f),
    )
}

@Composable
private fun SelectionBar(files: Files, pins: Set<String>, allowNotifications: () -> Unit, onDelete: () -> Unit) = Bar {
    val chosen = files.selected
    val onlyFiles = chosen.isNotEmpty() && chosen.none { it.dir } // le cartelle non si possono scaricare
    Row(Modifier.fillMaxWidth().padding(end = 12.dp), Arrangement.SpaceBetween) {
        BarAction(R.drawable.ic_share, "Condividi", onlyFiles) { files.share(files.path, chosen) }
        BarAction(R.drawable.ic_download, "Salva", onlyFiles) { files.saveToPhone(files.path, chosen) }
        val pinned = chosen.isNotEmpty() && chosen.all { join(files.path, it.name) in pins }
        if (pinned) BarAction(R.drawable.ic_offline_pin, "Togli offline") { files.dropOffline(chosen) }
        else BarAction(R.drawable.ic_offline_pin, "Offline") { allowNotifications(); files.keepOffline(chosen) }
        BarAction(R.drawable.ic_drive_file_move, "Sposta") { files.startMove(chosen) }
        BarAction(R.drawable.ic_delete, "Elimina", onClick = onDelete)
    }
}

@Composable
private fun BarAction(@DrawableRes icon: Int, text: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(icon)
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }

@Composable
private fun Message(text: String, action: @Composable () -> Unit) {
    // Scorre anche se è vuota, così si può tirare giù per aggiornare.
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(
                Modifier.fillParentMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
            ) {
                Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                action()
            }
        }
    }
}

@Composable
private fun Bar(content: @Composable ColumnScope.() -> Unit) =
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), content = content)
    }

@Composable
fun DownloadBar(files: Files) {
    files.download?.let { d -> Progress((if (d.total > 1) "Scarico ${d.index} di ${d.total} · " else "Scarico ") + d.name, d.fraction) { files.cancelDownload() } }
}

@Composable
private fun Progress(text: String, fraction: Float?, onCancel: () -> Unit) = Bar {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
            Text(text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium)
            if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
        }
        IconButton(onCancel) { Glyph(R.drawable.ic_close, "Annulla") }
    }
}

@Composable
private fun PendingBar(pending: Pending, onFolder: () -> Unit, onCancel: () -> Unit, onPlace: () -> Unit) = Bar {
    Text(
        when (pending) {
            is Pending.Save -> if (pending.uris.size == 1) "Scegli dove salvare il file" else "Scegli dove salvare ${pending.uris.size} file"
            is Pending.Move -> "Scegli dove spostare " + (pending.paths.singleOrNull()?.substringAfterLast('/') ?: "${pending.paths.size} elementi")
        },
        Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium,
    )
    Row(Modifier.fillMaxWidth().padding(end = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        IconButton(onFolder) { Glyph(R.drawable.ic_create_new_folder, "Nuova cartella") }
        Spacer(Modifier.weight(1f))
        TextButton(onCancel) { Text("Annulla") }
        Button(onPlace) { Text(if (pending is Pending.Save) "Salva qui" else "Sposta qui") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) =
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        content(onDismiss)
        Spacer(Modifier.height(16.dp))
    }

@Composable
private fun Action(@DrawableRes icon: Int, text: String, color: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) =
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        Arrangement.spacedBy(20.dp), Alignment.CenterVertically,
    ) {
        Glyph(icon, tint = if (color == MaterialTheme.colorScheme.onSurface) MaterialTheme.colorScheme.onSurfaceVariant else color)
        Text(text, color = color, style = MaterialTheme.typography.bodyLarge)
    }

@Composable
private fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onName: (String) -> Unit) {
    // Selezionato solo il nome, senza l'estensione.
    val end = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, end))) }
    val focus = remember { FocusRequester() }
    val name = value.text.trim()
    val problem = when {
        '/' in name -> "Il nome non può contenere /"
        name.startsWith('.') -> "Il nome non può iniziare con un punto"
        else -> null
    }
    val valid = name.isNotEmpty() && problem == null && name != initial
    fun save() { if (valid) { onDismiss(); onName(name) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value, { value = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Nome") }, singleLine = true,
                isError = problem != null, supportingText = problem?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton({ save() }, enabled = valid) { Text(confirm) } },
        dismissButton = { TextButton(onDismiss) { Text("Annulla") } },
    )
}
