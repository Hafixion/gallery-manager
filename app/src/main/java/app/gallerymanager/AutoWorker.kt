package app.gallerymanager

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

/** User switches, stored in SharedPreferences "gm". Live mode is OFF until the user turns it on. */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("gm", Context.MODE_PRIVATE)
    fun auto(c: Context) = p(c).getBoolean("auto", false)
    fun live(c: Context) = p(c).getBoolean("live", false)
    fun setAuto(c: Context, v: Boolean) = p(c).edit().putBoolean("auto", v).apply()
    fun setLive(c: Context, v: Boolean) = p(c).edit().putBoolean("live", v).apply()
    fun report(c: Context): JSONObject? = p(c).getString("report", null)?.let { try { JSONObject(it) } catch (e: Exception) { null } }
    fun setReport(c: Context, j: JSONObject) = p(c).edit().putString("report", j.toString()).apply()
}

object Sched {
    fun apply(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (!Prefs.auto(ctx)) { wm.cancelUniqueWork("nightly"); return }
        val cal = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 2); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }
        if (cal.timeInMillis < System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        val req = PeriodicWorkRequestBuilder<AutoWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(cal.timeInMillis - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).build())
            .build()
        wm.enqueueUniquePeriodicWork("nightly", ExistingPeriodicWorkPolicy.UPDATE, req)
    }
    fun runNow(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork("manual", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<AutoWorker>().build())
    }
}

/** Nightly job over DCIM/Camera/ only. Dry run (default) only measures and writes a report. */
class AutoWorker(private val ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val seenFile = File(ctx.filesDir, "seen.txt")
    private fun seen(): MutableSet<String> = if (seenFile.exists()) seenFile.readLines().toMutableSet() else mutableSetOf()

    private fun channel() {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("gm", "Gallery Manager", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notif(text: String, tap: Boolean = false, ongoing: Boolean = true) = NotificationCompat.Builder(ctx, "gm")
        .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Gallery Manager").setContentText(text)
        .setOngoing(ongoing).setOnlyAlertOnce(true).setAutoCancel(!ongoing)
        .apply { if (tap) setContentIntent(PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)) }
        .build()

    override suspend fun getForegroundInfo() = ForegroundInfo(7, notif("Working…").also { channel() }, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun thermalOk(): Boolean =
        ctx.getSystemService(PowerManager::class.java).currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!hasMedia(ctx)) return@withContext Result.failure()
        channel()
        val live = Prefs.live(ctx)
        try { setForeground(getForegroundInfo()) } catch (e: Exception) { /* run without if refused */ }
        Trash.finishPending(ctx)
        val now = System.currentTimeMillis()
        // With backup set up, nothing is compressed until the PC has confirmed a copy of it.
        val safe = if (Backup.config(ctx) != null) Backup.confirmed(ctx) else null
        val seen = seen()
        val todo = MediaScanner.scan(ctx).filter {
            it.path == MediaScanner.AUTO_SCOPE && (safe == null || "${it.id}:${it.size}" in safe) && "${it.id}:${it.size}" !in seen &&
                (it.dateTaken == 0L || now - it.dateTaken > 2 * 3600_000L) &&
                (if (it.isVideo) it.mime.equals("video/mp4", true) && it.durationMs > 0 else it.mime == "image/jpeg" && it.size > PhotoCompressor.CAP)
        }
        val rep = JSONObject().put("t", now).put("live", live).put("candidates", todo.size)
        val videoBps = VideoCompressor.bitrateFor(1920, 1080, 30f, VideoCompressor.Preset.MID.bpp)
        if (!live) {
            var est = 0L; var bytes = 0L; var photos = 0; var vids = 0; var vSkip = 0
            for (it in todo) {
                bytes += it.size
                if (it.isVideo) {
                    val srcBps = it.size * 8000L / it.durationMs
                    if (srcBps <= videoBps * 1.25) { vSkip++; bytes -= it.size; continue }
                    vids++; est += it.size - minOf(it.size, it.durationMs * videoBps / 8000L)
                } else { photos++; est += it.size - minOf(it.size, maxOf(PhotoCompressor.CAP / 2, it.size * 17 / 100)) }
            }
            rep.put("photos", photos).put("videos", vids).put("videoAlreadySmall", vSkip).put("bytes", bytes).put("estSaved", est)
            Prefs.setReport(ctx, rep)
            ctx.getSystemService(NotificationManager::class.java).notify(8, notif("Dry run: $photos photos + $vids videos could save ~${fmt(est)}", tap = true, ongoing = false))
            return@withContext Result.success()
        }
        var ok = 0; var fail = 0; var keep = 0; var saved = 0L; var n = 0
        val newSeen = seen
        for (it in todo) {
            if (isStopped) break
            var waited = 0
            while (!thermalOk() && waited < 20) { Thread.sleep(30_000); waited++ }
            if (!thermalOk()) { rep.put("note", "paused: phone too warm"); break }
            val r = if (it.isVideo) VideoCompressor.process(ctx, it, trashOriginal = true) else PhotoCompressor.process(ctx, it, trashOriginal = true)
            when (r.status) {
                "ok" -> { ok++; saved += r.oldBytes - r.newBytes }
                "fail" -> fail++
                else -> { keep++; newSeen += "${it.id}:${it.size}" }   // keep/skip: do not retry every night
            }
            if (++n % 10 == 0) {
                seenFile.writeText(newSeen.joinToString("\n"))
                ctx.getSystemService(NotificationManager::class.java).notify(7, notif("$n/${todo.size} · saved ${fmt(saved)}"))
            }
        }
        seenFile.writeText(newSeen.joinToString("\n"))
        rep.put("ok", ok).put("fail", fail).put("keep", keep).put("saved", saved)
        Prefs.setReport(ctx, rep)
        val pend = Trash.pending(ctx).isNotEmpty()
        ctx.getSystemService(NotificationManager::class.java).notify(8,
            notif(if (pend) "Done: $ok compressed. Tap to finish removing originals" else "Done: $ok compressed, saved ${fmt(saved)}", tap = true, ongoing = false))
        if (isStopped) Result.retry() else Result.success()
    }
}
