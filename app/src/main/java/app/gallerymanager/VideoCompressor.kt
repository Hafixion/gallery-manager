package app.gallerymanager

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

data class VInfo(val w: Int, val h: Int, val durMs: Long, val fps: Float)

/** Hardware HEVC re-encode with Media3 Transformer (shared by videos and the clip inside motion photos). */
@androidx.annotation.OptIn(UnstableApi::class)
object VideoCompressor {
    const val MAX_EDGE = 1920
    const val MAX_FPS = 30f

    /** Bits per pixel per frame; the quality knob the user picks from test clips. */
    enum class Preset(val bpp: Double) { LOW(0.045), MID(0.065), HIGH(0.09) }
    var defaultPreset = Preset.MID

    fun info(path: String): VInfo? = try {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(path)
            fun i(k: Int) = r.extractMetadata(k)?.toIntOrNull() ?: 0
            val rot = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            var w = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH); var h = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val frames = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toFloatOrNull() ?: 0f
            val fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                ?: if (dur > 0 && frames > 0) frames * 1000f / dur else 30f
            VInfo(w, h, dur, fps)
        } finally { r.release() }
    } catch (e: Exception) { null }

    /** Output geometry for a source: long edge <= maxEdge, even dimensions. */
    fun target(i: VInfo, maxEdge: Int = MAX_EDGE): Triple<Int, Int, Float> {
        val s = min(1.0, maxEdge.toDouble() / maxOf(i.w, i.h))
        val w = ((i.w * s) / 2).roundToInt() * 2; val h = ((i.h * s) / 2).roundToInt() * 2
        return Triple(w, h, min(i.fps, MAX_FPS))
    }

    /**
     * Transcodes [input] to HEVC at [bitrate] bits/s. Blocks the calling (non-main) thread. Returns null on success,
     * otherwise an error text. Transformer needs a Looper, so it is created and started on the main thread.
     */
    fun transcode(ctx: Context, input: Uri, out: File, bitrate: Int, outH: Int, srcH: Int, fps: Float, srcFps: Float, timeoutMin: Long = 30): String? {
        out.delete()
        val latch = CountDownLatch(1)
        var err: String? = null
        var tr: Transformer? = null
        Handler(Looper.getMainLooper()).post {
            try {
                val enc = DefaultEncoderFactory.Builder(ctx).setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder().setBitrate(bitrate)
                        .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR).build()
                ).setEnableFallback(true).build()
                val t = Transformer.Builder(ctx).setVideoMimeType(MimeTypes.VIDEO_H265).setEncoderFactory(enc)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) { latch.countDown() }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            err = exportException.errorCodeName + ": " + exportException.message; latch.countDown()
                        }
                    }).build()
                tr = t
                val fx = ArrayList<androidx.media3.common.Effect>()
                if (outH < srcH) fx += Presentation.createForHeight(outH)
                if (srcFps > fps + 1f) fx += FrameDropEffect.createDefaultFrameDropEffect(fps)
                val item = EditedMediaItem.Builder(MediaItem.fromUri(input)).setEffects(Effects(emptyList(), fx)).build()
                t.start(item, out.path)
            } catch (e: Throwable) { err = e.javaClass.simpleName + ": " + e.message; latch.countDown() }
        }
        if (!latch.await(timeoutMin, TimeUnit.MINUTES)) {
            Handler(Looper.getMainLooper()).post { try { tr?.cancel() } catch (e: Throwable) {} }
            return "timeout"
        }
        if (err == null && (!out.exists() || out.length() == 0L)) err = "empty output"
        return err
    }

    fun bitrateFor(w: Int, h: Int, fps: Float, bpp: Double): Int = (w.toDouble() * h * fps * bpp).toInt().coerceAtLeast(300_000)

    /** Full video flow. [suffix] (test mode) writes name_<suffix>.mp4 and never touches the original. */
    fun process(ctx: Context, item: Item, preset: Preset = defaultPreset, trashOriginal: Boolean, suffix: String? = null): Result {
        val t0 = System.currentTimeMillis()
        fun r(status: String, note: String, nb: Long = 0, q: Int = 0) =
            Result(item.name + (suffix?.let { " [$it]" } ?: ""), status, note, item.size, nb, q, 1f, System.currentTimeMillis() - t0)
        if (!item.isVideo) return r("skip", "not a video")
        if (!item.mime.equals("video/mp4", true)) return r("skip", "not mp4 (${item.mime})")
        val cr = ctx.contentResolver
        val tmp = File(ctx.cacheDir, "gm-v-${item.id}${suffix ?: ""}.mp4")
        try {
            // Probe via a descriptor so the original is read in place.
            val inf = cr.openFileDescriptor(MediaStore.setRequireOriginal(item.uri), "r")?.use { fd ->
                val rr = MediaMetadataRetriever()
                try {
                    rr.setDataSource(fd.fileDescriptor)
                    fun i(k: Int) = rr.extractMetadata(k)?.toIntOrNull() ?: 0
                    val rot = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    var w = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH); var h = i(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    if (rot == 90 || rot == 270) { val x = w; w = h; h = x }
                    val dur = rr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                    val frames = rr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toFloatOrNull() ?: 0f
                    val fps = rr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                        ?: if (dur > 0 && frames > 0) frames * 1000f / dur else 30f
                    VInfo(w, h, dur, fps)
                } finally { rr.release() }
            } ?: return r("fail", "cannot open")
            if (inf.w == 0 || inf.durMs == 0L) return r("fail", "unreadable video")
            val (ow, oh, ofps) = target(inf)
            val bps = bitrateFor(ow, oh, ofps, preset.bpp)
            val srcBps = item.size * 8000L / inf.durMs
            if (suffix == null && srcBps <= bps * 1.25) return r("skip", "already efficient (${srcBps / 1000} kbps)")
            if (ctx.cacheDir.usableSpace < item.size / 2 + (300L shl 20)) return r("fail", "not enough free space")

            val e = transcode(ctx, item.uri, tmp, bps, oh, inf.h, ofps, inf.fps)
            if (e != null) return r("fail", e)
            val ni = info(tmp.path) ?: return r("fail", "output unreadable")
            if (abs(ni.durMs - inf.durMs) > maxOf(500, inf.durMs / 30)) return r("fail", "duration mismatch ${ni.durMs} vs ${inf.durMs}")
            if (tmp.length() >= item.size * 9 / 10) return r("keep", "no gain", tmp.length())

            val name = if (suffix != null) item.name.substringBeforeLast('.') + "_$suffix.mp4" else item.name
            if (item.dateTaken > 0) setMp4Date(tmp, item.dateTaken / 1000)
            val newUri = MediaWriter.insert(ctx, item, name, "video/mp4", tmp, video = true) ?: return r("fail", "write/verify failed")
            var note = "ok"
            if (suffix == null) {
                if (trashOriginal) {
                    val shown = MediaWriter.displayName(ctx, newUri)
                    note = "ok · " + Trash.discard(ctx, item, newUri, if (shown != item.name) item.name else null)
                }
                History.add(ctx, JSONObject().apply {
                    put("t", System.currentTimeMillis()); put("name", item.name); put("old", item.size); put("new", tmp.length())
                    put("origId", item.id); put("newUri", newUri.toString()); put("q", 0); put("scale", 1.0)
                })
            } else note = "ok · ${preset.name.lowercase()} ${bps / 1000} kbps ${ow}x${oh}@${ofps.toInt()}"
            return r("ok", note, tmp.length())
        } catch (e: Throwable) {
            return r("fail", e.javaClass.simpleName + ": " + e.message)
        } finally { tmp.delete() }
    }
}

object MediaWriter {
    /** Inserts [file] as a new MediaStore row next to [item] (pending → written → verified); returns its uri or null. */
    fun insert(ctx: Context, item: Item, name: String, mime: String, file: File, video: Boolean): Uri? {
        val cr = ctx.contentResolver
        val base = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                   else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, item.path); put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (item.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, item.dateTaken)
        }
        val uri = cr.insert(base, values) ?: return null
        try {
            cr.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
            cr.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0); if (item.favorite) put(MediaStore.MediaColumns.IS_FAVORITE, 1)
            }, null, null)
            val ok = cr.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { it.moveToFirst() && it.getLong(0) == file.length() } ?: false
            if (!ok) { cr.delete(uri, null, null); return null }
            if (item.dateTaken > 0) keepDate(ctx, uri, item.dateTaken)
            return uri
        } catch (e: Exception) { try { cr.delete(uri, null, null) } catch (x: Exception) {}; return null }
    }

    /** Keeps the file's modified time at the original date; a rescan would otherwise date it today. */
    fun keepDate(ctx: Context, uri: Uri, millis: Long) {
        try {
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) File(it.getString(0)).setLastModified(millis)
            }
        } catch (e: Exception) { android.util.Log.w("GM", "keepDate failed", e) }
    }

    fun displayName(ctx: Context, uri: Uri): String? =
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
}
