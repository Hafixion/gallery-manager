package app.gallerymanager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.MediaStore
import androidx.compose.runtime.*
import kotlin.concurrent.thread

fun hasMedia(c: Context) = listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    .all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** Everything the screens show; mutated from MainActivity. */
class AppState(val ctx: Context) {
    var media by mutableStateOf(hasMedia(ctx))
    var manage by mutableStateOf(MediaStore.canManageMedia(ctx))
    var items by mutableStateOf<List<Item>?>(null)
    var update by mutableStateOf<Update?>(null)
    val results = mutableStateListOf<Result>()
    var running by mutableStateOf(false)
    var total by mutableStateOf(0)
    var history by mutableStateOf<List<Hist>>(emptyList())
    var auto by mutableStateOf(Prefs.auto(ctx))
    var live by mutableStateOf(Prefs.live(ctx))
    var report by mutableStateOf<org.json.JSONObject?>(Prefs.report(ctx))
    var working by mutableStateOf(false)
    var trash by mutableStateOf<List<Trash.Entry>>(emptyList())

    fun refreshLocal() { report = Prefs.report(ctx); history = History.all(ctx).sortedByDescending { it.t }; trash = Trash.list(ctx) }
    fun rescan() { thread { items = MediaScanner.scan(ctx); refreshLocal() } }
}
