package app.gallerymanager

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.sqrt

data class Result(
    val name: String, val status: String, val note: String,
    val oldBytes: Long, val newBytes: Long, val quality: Int, val scale: Float, val ms: Long,
)

/** Photo ceiling: every photo ends up <= CAP bytes (user decision, 2 MB). */
object PhotoCompressor {
    const val CAP = 2L * 1024 * 1024
    const val MAX_EDGE = 3000                 // user decision: long edge capped at 3000 px, quality 85
    private const val TARGET = (CAP * 96) / 100   // small safety margin under the cap

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH, ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
    )

    private fun isMotion(ctx: Context, uri: Uri): Boolean = try {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val buf = ByteArray(262144); val n = s.read(buf)
            n > 0 && String(buf, 0, n, Charsets.ISO_8859_1).contains("MotionPhoto")
        } ?: false
    } catch (e: Exception) { false }

    private fun enc(bmp: Bitmap, q: Int): ByteArray {
        val o = ByteArrayOutputStream(1 shl 20)
        bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, o)
        return o.toByteArray()
    }

    /** Quality ladder at full size, then a size-estimated downscale until <= TARGET. */
    private fun fit(src: Bitmap): Triple<ByteArray, Int, Float> {
        var best = enc(src, 85)
        if (best.size <= TARGET) return Triple(best, 85, 1f)
        for (q in intArrayOf(78, 72)) {
            best = enc(src, q); if (best.size <= TARGET) return Triple(best, q, 1f)
        }
        var scale = 1f
        repeat(4) {
            scale *= sqrt(TARGET.toFloat() / best.size).coerceIn(0.5f, 0.97f) * 0.97f
            val w = (src.width * scale).toInt().coerceAtLeast(64); val h = (src.height * scale).toInt().coerceAtLeast(64)
            val small = Bitmap.createScaledBitmap(src, w, h, true)
            best = enc(small, 78); small.recycle()
            if (best.size <= TARGET) return Triple(best, 78, scale)
        }
        return Triple(best, 78, scale)
    }

    /** Copies camera EXIF (dates, GPS, lens...) from the original into [dst]; pixels are already rotated, so orientation = normal. */
    fun copyExif(ctx: Context, orig: Uri, dst: File) {
        try {
            ctx.contentResolver.openInputStream(MediaStore.setRequireOriginal(orig))?.use { ins ->
                val src = ExifInterface(ins)
                val d = ExifInterface(dst)
                for (t in EXIF_TAGS) src.getAttribute(t)?.let { d.setAttribute(t, it) }
                d.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                d.saveAttributes()
            }
        } catch (e: Exception) { /* keep the pixels even if the metadata copy fails */ }
    }

    fun process(ctx: Context, item: Item, trashOriginal: Boolean): Result {
        val t0 = System.currentTimeMillis()
        fun r(status: String, note: String, nb: Long = 0, q: Int = 0, s: Float = 1f) =
            Result(item.name, status, note, item.size, nb, q, s, System.currentTimeMillis() - t0)
        if (item.isVideo) return r("skip", "video")
        if (item.mime != "image/jpeg") return r("skip", "not JPEG (${item.mime})")
        if (item.size <= CAP) return r("skip", "already under 2 MB")
        if (isMotion(ctx, item.uri)) return MotionPhoto.process(ctx, item, trashOriginal)
        val cr = ctx.contentResolver
        val tmp = File(ctx.cacheDir, "gm-${item.id}.webp")
        try {
            var pre = 1f
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, item.uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val edge = maxOf(info.size.width, info.size.height)
                if (edge > MAX_EDGE) {
                    pre = MAX_EDGE.toFloat() / edge
                    d.setTargetSize((info.size.width * pre).toInt(), (info.size.height * pre).toInt())
                }
            }
            val (bytes, q, scale0) = fit(bmp)
            val scale = scale0 * pre
            bmp.recycle()
            if (bytes.size >= item.size) return r("keep", "no gain", bytes.size.toLong(), q, scale)
            tmp.writeBytes(bytes)

            copyExif(ctx, item.uri, tmp)

            val name = item.name.substringBeforeLast('.') + ".webp"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/webp")
                put(MediaStore.MediaColumns.RELATIVE_PATH, item.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (item.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, item.dateTaken)
            }
            val base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val newUri = cr.insert(base, values) ?: return r("fail", "insert failed")
            try {
                cr.openOutputStream(newUri)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    if (item.favorite) put(MediaStore.MediaColumns.IS_FAVORITE, 1)
                }
                cr.update(newUri, done, null, null)
            } catch (e: Exception) { cr.delete(newUri, null, null); return r("fail", "write: ${e.message}") }

            // verify the new row before touching the original
            val finalSize = tmp.length()
            val okSize = finalSize <= CAP && cr.query(newUri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                c.moveToFirst() && c.getLong(0) == finalSize
            } ?: false
            if (!okSize) { cr.delete(newUri, null, null); return r("fail", "verify failed") }

            if (item.dateTaken > 0) MediaWriter.keepDate(ctx, newUri, item.dateTaken)

            var note = "ok"
            if (trashOriginal) note = "ok · " + Trash.discard(ctx, item)
            History.add(ctx, JSONObject().apply {
                put("t", System.currentTimeMillis()); put("name", item.name); put("old", item.size); put("new", finalSize)
                put("origId", item.id); put("newUri", newUri.toString()); put("q", q); put("scale", scale.toDouble())
            })
            return r("ok", note, finalSize, q, scale)
        } catch (e: Throwable) {
            return r("fail", e.javaClass.simpleName + ": " + e.message)
        } finally { tmp.delete() }
    }
}

data class Hist(val t: Long, val name: String, val old: Long, val new: Long, val origId: Long, val newUri: String)

object History {
    fun all(ctx: Context): List<Hist> = try {
        File(ctx.filesDir, "history.jsonl").readLines().mapNotNull { l ->
            try { JSONObject(l).let { Hist(it.getLong("t"), it.getString("name"), it.getLong("old"), it.getLong("new"), it.getLong("origId"), it.getString("newUri")) } }
            catch (e: Exception) { null }
        }
    } catch (e: Exception) { emptyList() }

    @Synchronized fun add(ctx: Context, j: JSONObject) {
        File(ctx.filesDir, "history.jsonl").appendText(j.toString() + "\n")
    }
}
