package app.gallerymanager

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Filled.Home), Library("Library", Icons.Filled.Menu),
    Trash("Trash", Icons.Filled.Delete), History("History", Icons.Filled.Refresh),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val myBuild = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
        setContent {
            GmTheme {
                val ctx = LocalContext.current
                val s = remember { AppState(ctx) }
                val delLauncher2 = remember { mutableStateOf<androidx.activity.result.ActivityResultLauncher<IntentSenderRequest>?>(null) }
                var tab by remember { mutableStateOf(Tab.Home) }
                val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { s.media = hasMedia(ctx) }
                val delLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
                    thread {
                        Trash.finishPending(ctx); s.rescan()
                        if (res.resultCode == RESULT_OK && Trash.pending(ctx).isNotEmpty()) Trash.deleteRequest(ctx)?.let { runOnUiThread { delLauncher2.value?.launch(IntentSenderRequest.Builder(it).build()) } }
                    }
                }

                delLauncher2.value = delLauncher
                val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner) {
                    val obs = LifecycleEventObserver { _, e ->
                        if (e == Lifecycle.Event.ON_RESUME) {
                            s.media = hasMedia(ctx); s.manage = android.provider.MediaStore.canManageMedia(ctx)
                            thread { Trash.finishPending(ctx); Trash.purge(ctx); if (!s.running && s.manage && Trash.pending(ctx).isNotEmpty()) Trash.deleteRequest(ctx)?.let { runOnUiThread { delLauncher.launch(IntentSenderRequest.Builder(it).build()) } }; s.update = Updater.latest()?.takeIf { it.build > myBuild }; s.refreshLocal() }
                        }
                    }
                    owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
                }
                LaunchedEffect(s.media) { if (s.media) { s.rescan(); if (Backup.config(ctx) != null) Backup.schedule(ctx) } }
                LaunchedEffect(Unit) { if (android.os.Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) }

                fun runTest() {
                    val all = s.items?.filter { MediaScanner.isTest(it) } ?: return
                    val photos = all.filter { !it.isVideo }; val vids = all.filter { it.isVideo }
                    s.running = true; s.results.clear(); s.total = photos.size + vids.size * VideoCompressor.Preset.values().size
                    fun done(res: Result) = runOnUiThread {
                        s.results.add(res)
                        if (s.results.size == s.total) {
                            s.running = false
                            Trash.deleteRequest(ctx)?.let { delLauncher.launch(IntentSenderRequest.Builder(it).build()) } ?: s.rescan()
                        }
                    }
                    val pool = Executors.newFixedThreadPool(3)
                    photos.forEach { it0 -> pool.execute { done(PhotoCompressor.process(ctx, it0, trashOriginal = true)) } }
                    pool.shutdown()
                    if (vids.isNotEmpty()) thread {
                        vids.forEach { v -> VideoCompressor.Preset.values().forEach { p ->
                            done(VideoCompressor.process(ctx, v, p, trashOriginal = false, suffix = p.name.lowercase()))
                        } }
                    }
                }

                Scaffold(
                    containerColor = C.bg,
                    bottomBar = {
                        NavigationBar(containerColor = C.surface) {
                            Tab.values().forEach { t ->
                                NavigationBarItem(
                                    selected = tab == t, onClick = { tab = t },
                                    icon = { Icon(t.icon, t.label) }, label = { Text(t.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = C.mint, selectedTextColor = C.mint, indicatorColor = C.mintDim,
                                        unselectedIconColor = C.muted, unselectedTextColor = C.muted,
                                    ),
                                )
                            }
                        }
                    },
                ) { pad ->
                    val m = Modifier.padding(pad)
                    androidx.compose.foundation.layout.Box(m) {
                        when (tab) {
                            Tab.Home -> HomeScreen(s, myBuild,
                                onGrant = { askMedia.launch(arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)) },
                                onManage = { startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + ctx.packageName))) },
                                onUpdate = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.apkUrl))) },
                                onRunTest = ::runTest,
                                onAuto = { on -> Prefs.setAuto(ctx, on); s.auto = on; Sched.apply(ctx); if (on && android.os.Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                onLive = { on -> Prefs.setLive(ctx, on); s.live = on },
                                onRunNow = {
                                    s.working = true; Sched.runNow(ctx)
                                    thread {
                                        val wm = androidx.work.WorkManager.getInstance(ctx)
                                        Thread.sleep(500)
                                        while (wm.getWorkInfosForUniqueWork("manual").get().any { !it.state.isFinished }) Thread.sleep(1000)
                                        s.refreshLocal(); s.rescan(); s.working = false
                                    }
                                })
                            Tab.Library -> LibraryScreen(s)
                            Tab.Trash -> TrashScreen(s)
                            Tab.History -> HistoryScreen(s)
                        }
                    }
                }
            }
        }
    }
}
