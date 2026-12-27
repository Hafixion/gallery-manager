package app.gallerymanager

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

private val PAD = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp)

@Composable
private fun Title(text: String, sub: String? = null) {
    Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
        Text(text, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = C.text)
        if (sub != null) Text(sub, color = C.muted, fontSize = 14.sp)
    }
}

@Composable
fun HomeScreen(s: AppState, build: Int, onGrant: () -> Unit, onManage: () -> Unit, onUpdate: (Update) -> Unit, onRunTest: () -> Unit, onAuto: (Boolean) -> Unit, onLive: (Boolean) -> Unit, onRunNow: () -> Unit) {
    var confirmLive by remember { mutableStateOf(false) }
    if (confirmLive) AlertDialog(
        onDismissRequest = { confirmLive = false },
        title = { Text("Switch to live mode?") },
        text = { Text("Runs will replace files in DCIM/Camera with compressed ones. Originals are kept in the app trash for 30 days.") },
        confirmButton = { TextButton(onClick = { confirmLive = false; onLive(true) }) { Text("Go live") } },
        dismissButton = { TextButton(onClick = { confirmLive = false }) { Text("Cancel") } },
    )
    val list = s.items
    val saved = s.history.sumOf { it.old - it.new }
    val camera = list?.filter { it.path == MediaScanner.AUTO_SCOPE && !it.isVideo && it.size > PhotoCompressor.CAP } ?: emptyList()
    val waitingBytes = camera.sumOf { it.size }
    LazyColumn(contentPadding = PAD, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Title("Gallery Manager", "build $build") }
        s.update?.let { u ->
            item {
                Panel(brush = Brush.linearGradient(listOf(C.mintDim, C.surface))) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Update ready", fontWeight = FontWeight.SemiBold, color = C.text)
                            Text("Build ${u.build}", color = C.muted, fontSize = 13.sp)
                        }
                        Button(onClick = { onUpdate(u) }) { Text("Update") }
                    }
                }
            }
        }
        item {
            Panel(brush = Brush.linearGradient(listOf(C.mintDim, C.surface))) {
                Label("Saved so far", C.mint)
                Text(fmt(saved), fontSize = 44.sp, fontWeight = FontWeight.Bold, color = C.text)
                Text("${s.history.size} photos compressed", color = C.muted)
            }
        }
        item {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            var status by remember { mutableStateOf(Backup.status(ctx)) }
            LaunchedEffect(Unit) { while (true) { status = Backup.status(ctx); kotlinx.coroutines.delay(2000) } }
            Panel {
                Label("Backup", C.mint)
                Text(status, color = C.text)
                if (Backup.config(ctx) != null) TextButton(onClick = { Backup.schedule(ctx) }) { Text("Back up now") }
            }
        }
        if (!s.media || !s.manage) item {
            Panel {
                Label("Setup", C.amber)
                Spacer(Modifier.height(10.dp))
                SetupRow("Photos and videos access", s.media, "Grant", onGrant)
                Spacer(Modifier.height(10.dp))
                SetupRow("Media management (replace files without prompts)", s.manage, "Open", onManage)
            }
        }
        if (list != null) {
            item {
                val photos = list.filter { !it.isVideo }; val videos = list.filter { it.isVideo }
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Stat("Photos", photos.size, fmt(photos.sumOf { it.size }), Modifier.weight(1f))
                    Stat("Videos", videos.size, fmt(videos.sumOf { it.size }), Modifier.weight(1f))
                }
            }
            item {
                Panel {
                    Label("Waiting in Camera")
                    Spacer(Modifier.height(6.dp))
                    Text("${camera.size} photos over 2 MB", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = C.text)
                    Text("${fmt(waitingBytes)} now, roughly ${fmt((waitingBytes * 0.8).toLong())} could be saved", color = C.muted, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                }
            }
            item {
                Panel {
                    Label("Automatic (DCIM/Camera only)")
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Nightly run", color = C.text, fontSize = 15.sp)
                            Text("About 02:00, while charging", color = C.muted, fontSize = 12.sp)
                        }
                        Switch(checked = s.auto, onCheckedChange = onAuto)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (s.live) "Live mode" else "Dry run (changes nothing)", color = C.text, fontSize = 15.sp)
                            Text(if (s.live) "Replaces files, originals kept 30 days" else "Only measures and reports", color = C.muted, fontSize = 12.sp)
                        }
                        Switch(checked = s.live, onCheckedChange = { if (it) confirmLive = true else onLive(false) })
                    }
                    s.report?.let { r ->
                        Spacer(Modifier.height(10.dp))
                        val whenTxt = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(r.optLong("t")))
                        if (!r.optBoolean("live"))
                            Text("Last dry run $whenTxt: ${r.optInt("photos")} photos + ${r.optInt("videos")} videos to do (${r.optInt("videoAlreadySmall")} videos already small), about ${fmt(r.optLong("estSaved"))} could be saved", color = C.muted, fontSize = 13.sp)
                        else
                            Text("Last live run $whenTxt: ${r.optInt("ok")} done, ${r.optInt("keep")} kept, ${r.optInt("fail")} failed, saved ${fmt(r.optLong("saved"))}" + (r.optString("note").let { if (it.isEmpty()) "" else " · $it" }), color = C.muted, fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    FilledTonalButton(enabled = !s.working, onClick = onRunNow) { Text(if (s.working) "Running…" else if (s.live) "Run now (live)" else "Run dry run now") }
                }
            }
            val testItems = list.filter { MediaScanner.isTest(it) }
            if (testItems.isNotEmpty() || s.results.isNotEmpty()) {
                item {
                    Panel {
                        Label("Test lab")
                        Spacer(Modifier.height(4.dp))
                        Text("${MediaScanner.TEST_SCOPE} and ${MediaScanner.VIDEO_TEST_SCOPE}", color = C.muted, fontSize = 13.sp)
                        val done = s.results.filter { it.status == "ok" }
                        if (s.running || s.results.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Bar(s.results.size.toFloat() / maxOf(1, s.total))
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "${done.size} done · ${fmt(done.sumOf { it.oldBytes })} → ${fmt(done.sumOf { it.newBytes })}" +
                                    (if (done.isNotEmpty()) " · avg ${done.sumOf { it.ms } / done.size} ms" else ""),
                                color = C.muted, fontSize = 13.sp,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(enabled = !s.running && testItems.isNotEmpty(), onClick = onRunTest) {
                            Text(if (s.running) "Running… ${s.results.size}/${s.total}" else "Run test (${testItems.size} files)")
                        }
                    }
                }
                items(s.results.toList()) { x ->
                    Panel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(x.name, color = C.text, fontSize = 14.sp)
                                Text(if (x.status == "ok") "${fmt(x.oldBytes)} → ${fmt(x.newBytes)} · q${x.quality} · ${x.ms} ms" else "${x.status}: ${x.note}", color = C.muted, fontSize = 12.sp)
                            }
                            if (x.status == "ok") Pill("−${100 - (x.newBytes * 100 / maxOf(1, x.oldBytes))}%")
                        }
                    }
                }
            }
        } else if (s.media) item { Text("Scanning…", color = C.muted) }
    }
}

@Composable
private fun SetupRow(text: String, ok: Boolean, action: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = C.text, fontSize = 14.sp)
        if (ok) Pill("On") else FilledTonalButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun Stat(label: String, count: Int, size: String, modifier: Modifier) {
    Panel(modifier) {
        Label(label)
        Text("$count", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = C.text)
        Text(size, color = C.muted, fontSize = 13.sp)
    }
}

@Composable
fun LibraryScreen(s: AppState) {
    val folders = s.items?.let { MediaScanner.folders(it) }?.sortedByDescending { it.bytes }
    val max = folders?.maxOfOrNull { it.bytes } ?: 1L
    LazyColumn(contentPadding = PAD, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Title("Library", folders?.let { "${it.size} folders · ${fmt(it.sumOf { f -> f.bytes })}" } ?: "Scanning…") }
        items(folders ?: emptyList()) { f ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.path.trimEnd('/'), color = C.text, fontWeight = FontWeight.SemiBold)
                        Text("${f.photos} photos · ${f.videos} videos", color = C.muted, fontSize = 13.sp)
                    }
                    if (f.path == MediaScanner.AUTO_SCOPE) { Pill("auto"); Spacer(Modifier.width(8.dp)) }
                    if (f.path == MediaScanner.TEST_SCOPE || f.path == MediaScanner.VIDEO_TEST_SCOPE) { Pill("test", C.amber); Spacer(Modifier.width(8.dp)) }
                    Text(fmt(f.bytes), color = C.text, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(10.dp))
                Bar(f.bytes.toFloat() / max)
            }
        }
    }
}

@Composable
fun TrashScreen(s: AppState) {
    val ctx = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    LazyColumn(contentPadding = PAD, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Title("Trash", "Originals stay here 30 days, then are deleted") }
        if (s.trash.isEmpty()) item { Panel { Text("Nothing in the trash.", color = C.muted) } }
        else {
            item {
                Panel {
                    Label("Holding")
                    Text(fmt(s.trash.sumOf { it.size }), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = C.text)
                    Text("${s.trash.size} originals", color = C.muted)
                }
            }
            items(s.trash, key = { it.file.name }) { e ->
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Thumb(e.file.name) { BitmapFactory.decodeFile(e.file.path, BitmapFactory.Options().apply { inSampleSize = 16 }) }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.name, color = C.text, fontSize = 14.sp)
                            Text("${fmt(e.size)} · ${e.daysLeft} days left", color = C.muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = {
                            thread {
                                val ok = Trash.restore(ctx, e)
                                s.refreshLocal(); s.rescan()
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    Toast.makeText(ctx, if (ok) "Restored ${e.name}" else "Restore failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }) { Text("Restore") }
                    }
                }
            }
            item { OutlinedButton(onClick = { confirm = true }, Modifier.fillMaxWidth()) { Text("Empty trash now", color = C.red) } }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Empty trash?") },
        text = { Text("The ${s.trash.size} original photos will be deleted for good. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { Trash.emptyAll(ctx); s.refreshLocal(); confirm = false }) { Text("Delete", color = C.red) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}

@Composable
fun HistoryScreen(s: AppState) {
    val ctx = LocalContext.current
    val fmtDate = remember { SimpleDateFormat("d MMM · HH:mm", Locale.getDefault()) }
    LazyColumn(contentPadding = PAD, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Title("History", "${s.history.size} compressed") }
        if (s.history.isEmpty()) item { Panel { Text("Nothing compressed yet.", color = C.muted) } }
        items(s.history.take(300)) { h ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Thumb(h.newUri) { ctx.contentResolver.loadThumbnail(Uri.parse(h.newUri), Size(160, 160), null) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.name, color = C.text, fontSize = 14.sp)
                        Text("${fmt(h.old)} → ${fmt(h.new)} · ${fmtDate.format(Date(h.t))}", color = C.muted, fontSize = 12.sp)
                    }
                    Pill("−${100 - (h.new * 100 / maxOf(1, h.old))}%")
                }
            }
        }
    }
}
