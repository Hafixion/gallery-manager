package app.gallerymanager

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * One-way backup to our receiver on the home PC (server/backupd.py). Configured by backup.json in the app's
 * external files folder: {"urls": ["http://192.168.x.x:9195", ...], "token": "..."}. No file = backup off.
 */
object Backup {
    private val SCOPE = listOf(
        "DCIM/Camera/", "DCIM/Screenshots/", "DCIM/Snapchat/", "Pictures/Instagram/", "Pictures/WhatsApp/", "Movies/WhatsApp/", "Download/",
    )

    fun config(ctx: Context): JSONObject? = try {
        JSONObject(File(ctx.getExternalFilesDir(null), "backup.json").readText())
    } catch (e: Exception) { null }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("backup", Context.MODE_PRIVATE)
    fun status(ctx: Context): String = prefs(ctx).getString("status", null) ?: if (config(ctx) == null) "Not set up" else "Not run yet"
    private fun setStatus(ctx: Context, s: String) = prefs(ctx).edit().putString("status", s).apply()

    private fun doneFile(ctx: Context) = File(ctx.filesDir, "backed-up.txt")
    /** Keys "id:size" of items the PC has confirmed. */
    fun confirmed(ctx: Context): Set<String> = if (doneFile(ctx).exists()) doneFile(ctx).readLines().toSet() else emptySet()

    fun schedule(ctx: Context) {
        val net = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork("backup", ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.HOURS).setConstraints(net).build())
        wm.enqueueUniqueWork("backup-now", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(net).build())
        watch(ctx, ExistingWorkPolicy.KEEP)
    }

    /** Runs a backup shortly after a photo or video appears. The trigger fires once, so each run re-arms it. */
    fun watch(ctx: Context, policy: ExistingWorkPolicy) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            // Longer than the "still being written" cut-off in inventory().
            .setTriggerContentUpdateDelay(150, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(10, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("backup-new", policy,
            OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(c).addTag("watch").build())
    }

    private class Entry(
        val key: String, val uri: android.net.Uri, val path: String, val size: Long, val mtime: Long,
        val taken: Long, val fav: Boolean, val trashed: Boolean, val expires: Long,
    ) { var sha = "" }

    private fun inventory(ctx: Context): List<Entry> {
        val out = ArrayList<Entry>()
        val cols = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.IS_FAVORITE, MediaStore.MediaColumns.IS_TRASHED, MediaStore.MediaColumns.DATE_EXPIRES,
        )
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        for (base in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            val cur = ctx.contentResolver.query(base, cols, args, null) ?: throw IllegalStateException("media query failed")
            cur.use {
                while (it.moveToNext()) {
                    val dir = it.getString(1) ?: continue
                    if (SCOPE.none { s -> dir.startsWith(s, ignoreCase = true) }) continue
                    val id = it.getLong(0); val size = it.getLong(3); val mtime = it.getLong(4)
                    if (size == 0L || System.currentTimeMillis() / 1000 - mtime < 120) continue   // still being written
                    out += Entry("$id:$size", ContentUris.withAppendedId(base, id), dir + it.getString(2), size, mtime,
                        it.getLong(5) / 1000, it.getInt(6) == 1, it.getInt(7) == 1, it.getLong(8))
                }
            }
        }
        return out
    }

    private fun open(ctx: Context, e: Entry) = ctx.contentResolver.openInputStream(
        if (e.trashed) e.uri else MediaStore.setRequireOriginal(e.uri))!!

    private fun hash(ctx: Context, e: Entry): String {
        val d = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 20)
        open(ctx, e).use { s -> while (true) { val n = s.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun request(base: String, token: String, method: String, path: String) =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 4000; readTimeout = 120_000
            setRequestProperty("X-Token", token)
        }

    private fun json(c: HttpURLConnection): JSONObject {
        if (c.responseCode != 200) throw IllegalStateException("PC answered ${c.responseCode}: " + (c.errorStream?.bufferedReader()?.readText() ?: ""))
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    private fun meta(e: Entry) = JSONObject().apply {
        put("sha", e.sha); put("path", e.path); put("taken", e.taken); put("mtime", e.mtime)
        put("fav", e.fav); put("trashed", e.trashed); put("expires", e.expires)
    }

    private fun upload(ctx: Context, base: String, token: String, e: Entry) {
        val have = json(request(base, token, "GET", "/file/${e.sha}")).getLong("have")
        val c = request(base, token, "PUT", "/file/${e.sha}")
        c.doOutput = true
        c.setRequestProperty("X-Offset", have.toString())
        c.setRequestProperty("X-Meta", meta(e).toString().toByteArray().joinToString("") { "%02x".format(it) })
        c.setFixedLengthStreamingMode(e.size - have)
        open(ctx, e).use { s ->
            var skip = have
            while (skip > 0) skip -= s.skip(skip).also { if (it <= 0) throw IllegalStateException("cannot resume") }
            c.outputStream.use { s.copyTo(it, 1 shl 20) }
        }
        json(c)
    }

    fun notify(ctx: Context, id: Int, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("backup", "Backup alerts", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(id, NotificationCompat.Builder(ctx, "backup").setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Gallery backup").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).build())
    }

    private fun onWifi(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private val busy = java.util.concurrent.atomic.AtomicBoolean()

    fun run(ctx: Context, stopped: () -> Boolean, progress: (String) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        try { pass(ctx, stopped, progress) } finally { busy.set(false) }
    }

    private fun pass(ctx: Context, stopped: () -> Boolean, progress: (String) -> Unit) {
        val cfg = config(ctx) ?: return
        val token = cfg.getString("token")
        val urls = cfg.getJSONArray("urls").let { a -> (0 until a.length()).map { a.getString(it) } }
        val base = if (!onWifi(ctx)) null else urls.firstOrNull { u -> try { json(request(u, token, "GET", "/")); true } catch (e: Exception) { false } }
        if (base == null) return stale(ctx, "Home PC not reachable")
        try {
            val all = inventory(ctx)
            val cacheFile = File(ctx.filesDir, "hashes.tsv")
            val cache = if (cacheFile.exists()) cacheFile.readLines().mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap(HashMap()) else HashMap()
            cacheFile.appendText("")
            var n = 0
            for (e in all) {
                if (stopped()) return
                val k = "${e.key}:${e.mtime}"
                e.sha = cache[k] ?: try {
                    hash(ctx, e).also { cacheFile.appendText("$k\t$it\n") }
                } catch (x: Exception) { android.util.Log.w("GMBackup", "unreadable ${e.path}", x); "" }
                if (++n % 100 == 0) progress("Checking $n/${all.size}")
            }
            // A file that could not be read must not look deleted: skip this round's scan if there are any.
            val unreadable = all.count { it.sha.isEmpty() && !it.trashed }
            if (unreadable > 0) return stale(ctx, "$unreadable files could not be read")
            val items = JSONArray(); all.filter { it.sha.isNotEmpty() }.forEach { items.put(meta(it)) }
            val body = JSONObject().put("items", items).toString().toByteArray()
            val c = request(base, token, "POST", "/scan"); c.doOutput = true
            c.outputStream.use { it.write(body) }
            val res = json(c)
            val need = res.getJSONArray("need").let { a -> (0 until a.length()).map { a.getString(it) }.toHashSet() }
            val todo = all.filter { it.sha in need }.distinctBy { it.sha }
            var sent = 0; var failed = 0
            for (e in todo) {
                if (stopped() || !onWifi(ctx)) break
                try { upload(ctx, base, token, e); sent++; need.remove(e.sha) }
                catch (x: Exception) { failed++; android.util.Log.w("GMBackup", "upload ${e.path}", x); if (failed > 5) break }
                progress("Backing up $sent/${todo.size}")
            }
            doneFile(ctx).writeText(all.filter { it.sha.isNotEmpty() && it.sha !in need && !it.trashed }.joinToString("\n") { it.key })
            val alerts = res.getJSONArray("alerts")
            for (i in 0 until alerts.length()) alerts.getJSONObject(i).let { notify(ctx, 100 + (it.getString("id").hashCode() and 0xff), it.getString("text")) }
            val left = todo.size - sent
            if (left == 0) prefs(ctx).edit().putLong("ok", System.currentTimeMillis()).apply()
            setStatus(ctx, "${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}: sent $sent, $left waiting")
        } catch (e: Exception) {
            android.util.Log.w("GMBackup", "backup failed", e)
            stale(ctx, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun stale(ctx: Context, why: String) {
        setStatus(ctx, why)
        val last = prefs(ctx).getLong("ok", 0)
        if (last > 0 && System.currentTimeMillis() - last > 3 * 86400_000L) notify(ctx, 99, "No complete backup for 3 days. $why")
    }
}

class BackupWorker(private val ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!hasMedia(ctx) || Backup.config(ctx) == null) return@withContext Result.success()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("gm", "Gallery Manager", NotificationManager.IMPORTANCE_LOW))
        fun note(t: String) = NotificationCompat.Builder(ctx, "gm").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Gallery backup").setContentText(t).setOngoing(true).setOnlyAlertOnce(true).build()
        var foreground = false
        Backup.run(ctx, { isStopped }) { t ->
            if (!foreground) try {
                setForegroundAsync(ForegroundInfo(9, note(t), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)); foreground = true
            } catch (e: Exception) { /* run without if refused */ }
            else nm.notify(9, note(t))
        }
        if ("watch" in tags) Backup.watch(ctx, ExistingWorkPolicy.APPEND_OR_REPLACE)
        Result.success()
    }
}

/** Re-arms the schedule after an app update; WorkManager itself restores it after a reboot. */
class UpdatedReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: android.content.Intent) {
        if (intent.action == android.content.Intent.ACTION_MY_PACKAGE_REPLACED && Backup.config(ctx) != null) Backup.schedule(ctx)
    }
}
