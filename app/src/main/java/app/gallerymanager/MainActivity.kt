package app.gallerymanager

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.concurrent.thread

private val MUTED = Color(0xFF8B94A5)

private fun fmt(b: Long): String = when {
    b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "%.0f MB".format(b / 1048576.0)
    else -> "%d KB".format(b / 1024)
}

private fun hasMedia(c: Context) = listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    .all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val myBuild = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF7CC4FF), background = Color(0xFF0F1115), surface = Color(0xFF171B23))) {
                val ctx = LocalContext.current
                var update by remember { mutableStateOf<Update?>(null) }
                var media by remember { mutableStateOf(hasMedia(ctx)) }
                var manage by remember { mutableStateOf(MediaStore.canManageMedia(ctx)) }
                var items by remember { mutableStateOf<List<Item>?>(null) }
                val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    media = hasMedia(ctx)
                }
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner) {
                    val obs = LifecycleEventObserver { _, e ->
                        if (e == Lifecycle.Event.ON_RESUME) {
                            media = hasMedia(ctx); manage = MediaStore.canManageMedia(ctx)
                            thread { update = Updater.latest()?.takeIf { it.build > myBuild } }
                        }
                    }
                    owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
                }
                LaunchedEffect(media) { if (media) thread { items = MediaScanner.scan(ctx) } }

                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().padding(20.dp)) {
                    update?.let { u ->
                        Panel { Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Update ready (build ${u.build})", Modifier.weight(1f), color = Color.White)
                            Button(onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.apkUrl))) }) { Text("Update") }
                        } }
                        Spacer(Modifier.height(12.dp))
                    }
                    Text("Gallery Manager", style = MaterialTheme.typography.headlineMedium, color = Color.White)
                    Text("build $myBuild", color = MUTED)
                    Spacer(Modifier.height(16.dp))

                    if (!media) {
                        Panel { Column {
                            Text("Allow access to photos and videos", color = Color.White)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { askMedia.launch(arrayOf(
                                Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                                Manifest.permission.ACCESS_MEDIA_LOCATION)) }) { Text("Grant") }
                        } }
                    } else if (!manage) {
                        Panel { Column {
                            Text("Allow media management (lets the app replace files without a prompt each time)", color = Color.White)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + ctx.packageName))) }) { Text("Open setting") }
                        } }
                    }
                    Spacer(Modifier.height(12.dp))

                    val list = items
                    if (media && list == null) Text("Scanning…", color = MUTED)
                    if (list != null) {
                        val photos = list.filter { !it.isVideo }; val videos = list.filter { it.isVideo }
                        val big = photos.count { it.size > 2L * 1048576 }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Stat("Photos", "${photos.size}", fmt(photos.sumOf { it.size }), Modifier.weight(1f))
                            Stat("Videos", "${videos.size}", fmt(videos.sumOf { it.size }), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("$big photos are over 2 MB", color = MUTED)
                        Spacer(Modifier.height(12.dp))
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(MediaScanner.folders(list)) { f ->
                                Panel { Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.path.trimEnd('/'), color = Color.White)
                                        Text("${f.photos} photos · ${f.videos} videos", color = MUTED)
                                    }
                                    Text(fmt(f.bytes), color = Color.White)
                                } }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Box(Modifier.padding(14.dp)) { content() }
    }
}

@Composable
private fun Stat(label: String, count: String, size: String, modifier: Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp)) {
            Text(label, color = MUTED)
            Text(count, style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Text(size, color = MUTED)
        }
    }
}
