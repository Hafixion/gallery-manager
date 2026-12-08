package app.gallerymanager

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.provider.MediaStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Samsung motion photo: [JPEG][24-byte 'MotionPhoto_Data' header][MP4][more SEF blocks][SEFH directory][u32 size]['SEFT'].
 * Port of motion_shrink.py (overnight run). The still is re-encoded as JPEG (a motion photo must stay JPEG), the clip is
 * re-encoded as HEVC to fit the remaining byte budget, XMP + SEF directory are rebuilt so Samsung Gallery still plays it.
 */
object MotionPhoto {
    private val ISO = Charsets.ISO_8859_1
    private class Ent(val a: Int, val t: Int, val sz: Int, val pos: Int)
    private class Sef(val ver: Int, val ents: List<Ent>)

    private fun parse(d: ByteArray): Sef? {
        val n = d.size
        if (n < 32 || String(d, n - 4, 4, ISO) != "SEFT") return null
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val dirsz = bb.getInt(n - 8); val sefh = n - 8 - dirsz
        if (sefh < 0 || String(d, sefh, 4, ISO) != "SEFH") return null
        val ver = bb.getInt(sefh + 4); val cnt = bb.getInt(sefh + 8)
        if (cnt <= 0 || cnt > 64) return null
        val ents = (0 until cnt).map { i ->
            val b = sefh + 12 + i * 12
            Ent(bb.getShort(b).toInt() and 0xFFFF, bb.getShort(b + 2).toInt() and 0xFFFF, bb.getInt(b + 8), sefh - bb.getInt(b + 4))
        }
        return Sef(ver, ents)
    }

    private fun indexOf(d: ByteArray, pat: ByteArray): Int {
        outer@ for (i in 0..d.size - pat.size) { for (j in pat.indices) if (d[i + j] != pat[j]) continue@outer; return i }
        return -1
    }

    private fun xmp(vidLen: Long, ts: Long) = """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core Test.SNAPSHOT">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about=""
        xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
        xmlns:Container="http://ns.google.com/photos/1.0/container/"
        xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
      GCamera:MotionPhoto="1"
      GCamera:MotionPhotoVersion="1"
      GCamera:MotionPhotoPresentationTimestampUs="$ts">
      <Container:Directory>
        <rdf:Seq>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Padding="24"/>
          </rdf:li>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$vidLen" Item:Padding="0"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>"""

    /** Adds an XMP APP1 segment after the leading APPn segments (JFIF/EXIF) of a JPEG. */
    private fun withXmp(jpg: ByteArray, xmp: String): ByteArray {
        var i = 2
        while (i + 4 <= jpg.size && (jpg[i].toInt() and 0xFF) == 0xFF && (jpg[i + 1].toInt() and 0xFF) in 0xE0..0xEF) {
            i += 2 + (((jpg[i + 2].toInt() and 0xFF) shl 8) or (jpg[i + 3].toInt() and 0xFF))
        }
        val payload = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(ISO) + xmp.toByteArray(Charsets.UTF_8)
        val len = payload.size + 2
        val seg = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + payload
        return jpg.copyOfRange(0, i) + seg + jpg.copyOfRange(i, jpg.size)
    }

    private fun jpeg(bmp: Bitmap, q: Int): ByteArray {
        val o = ByteArrayOutputStream(1 shl 20); bmp.compress(Bitmap.CompressFormat.JPEG, q, o); return o.toByteArray()
    }

    /** JPEG ladder: q85, q78, q72, then size-estimated downscale until <= target. */
    private fun fitStill(src: Bitmap, target: Long): Pair<ByteArray, Int> {
        var best = jpeg(src, 85)
        if (best.size <= target) return best to 85
        for (q in intArrayOf(78, 72)) { best = jpeg(src, q); if (best.size <= target) return best to q }
        var scale = 1f
        repeat(4) {
            scale *= sqrt(target.toFloat() / best.size).coerceIn(0.5f, 0.97f) * 0.97f
            val small = Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(64), (src.height * scale).toInt().coerceAtLeast(64), true)
            best = jpeg(small, 78); small.recycle()
            if (best.size <= target) return best to 78
        }
        return best to 78
    }

    fun isMotion(d: ByteArray): Boolean = parse(d) != null && indexOf(d, "MotionPhoto_Data".toByteArray(ISO)) >= 0

    fun process(ctx: android.content.Context, item: Item, trashOriginal: Boolean): Result {
        val t0 = System.currentTimeMillis()
        fun r(status: String, note: String, nb: Long = 0, q: Int = 0) =
            Result(item.name, status, note, item.size, nb, q, 1f, System.currentTimeMillis() - t0)
        val cr = ctx.contentResolver
        val work = ArrayList<File>()
        try {
            val d = cr.openInputStream(MediaStore.setRequireOriginal(item.uri))?.use { it.readBytes() } ?: return r("fail", "cannot read")
            val p = parse(d) ?: return r("skip", "motion photo: unknown layout")
            val ents = p.ents.sortedBy { it.pos }
            val vi = ents.indexOfFirst { it.t == 2608 }
            if (vi < 0) return r("skip", "motion photo: no video block")
            val start0 = ents[0].pos
            val jpgSrc = d.copyOfRange(0, start0)
            val vs = ents[vi].pos
            val hdr = d.copyOfRange(vs, vs + 24)
            val mp4 = d.copyOfRange(vs + 24, vs + ents[vi].sz)
            val pre = ents.take(vi).map { d.copyOfRange(it.pos, it.pos + it.sz) }
            val post = ents.drop(vi + 1).map { d.copyOfRange(it.pos, it.pos + it.sz) }
            val ts = Regex("MotionPhotoPresentationTimestampUs=\"(-?\\d+)\"").find(String(jpgSrc, ISO))?.groupValues?.get(1)?.toLong() ?: -1L

            val clipSrc = File(ctx.cacheDir, "gm-m-${item.id}.src.mp4").also { work += it; it.writeBytes(mp4) }
            val ci = VideoCompressor.info(clipSrc.path) ?: return r("fail", "clip unreadable")
            val durS = ci.durMs / 1000.0
            if (ci.w == 0 || durS <= 0) return r("fail", "clip has no video")

            var pre0 = 1f
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpgSrc))) { dec, info, _ ->
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val edge = maxOf(info.size.width, info.size.height)
                if (edge > PhotoCompressor.MAX_EDGE) {
                    pre0 = PhotoCompressor.MAX_EDGE.toFloat() / edge
                    dec.setTargetSize((info.size.width * pre0).toInt(), (info.size.height * pre0).toInt())
                }
            }
            val fixed = pre.sumOf { it.size } + post.sumOf { it.size } + 24 + 12 + 12 * ents.size + 8 + 1800L
            val tmpJ = File(ctx.cacheDir, "gm-m-${item.id}.jpg").also { work += it }
            val tmpM = File(ctx.cacheDir, "gm-m-${item.id}.new.mp4").also { work += it }

            var stillBytes: ByteArray? = null; var newMp4: ByteArray? = null; var q = 0
            for (stillTarget in longArrayOf(1_300_000L, 950_000L)) {
                val (sb, sq) = fitStill(bmp, stillTarget)
                tmpJ.writeBytes(sb)
                PhotoCompressor.copyExif(ctx, item.uri, tmpJ)
                val still = tmpJ.readBytes()
                val budget = PhotoCompressor.CAP * 96 / 100 - still.size - fixed
                if (budget < 120_000) continue
                var clip: ByteArray? = if (mp4.size <= budget) mp4 else null
                if (clip == null) {
                    val steps = listOf(1080 to 1.0, 1080 to 0.8, 720 to 0.8, 540 to 0.7, 540 to 0.5)
                    for ((cap, mult) in steps) {
                        val (ow, oh, ofps) = VideoCompressor.target(ci, maxEdge = (cap * 16 / 9))
                        val byBudget = (budget * 8 * 0.88 / durS - 48_000) * mult
                        val bps = minOf(byBudget, VideoCompressor.bitrateFor(ow, oh, ofps, VideoCompressor.Preset.MID.bpp).toDouble()).toInt()
                        if (bps < 200_000) continue
                        val e = VideoCompressor.transcode(ctx, android.net.Uri.fromFile(clipSrc), tmpM, bps, oh, ci.h, ofps, ci.fps, timeoutMin = 5)
                        if (e == null && tmpM.length() <= budget) { clip = tmpM.readBytes(); break }
                    }
                }
                if (clip != null) { stillBytes = still; newMp4 = clip; q = sq; break }
            }
            val sbytes = stillBytes ?: return r("keep", "motion photo: cannot fit 2 MB")
            val clip = newMp4!!

            val blocks = pre + listOf(hdr + clip) + post
            val vidLen = clip.size + post.sumOf { it.size } + 12L + 12 * ents.size + 8
            val newJpg = withXmp(sbytes, xmp(vidLen, ts))
            val body = blocks.fold(ByteArray(0)) { a, b -> a + b }
            val sefPos = newJpg.size + body.size
            var cur = newJpg.size
            val dir = ByteBuffer.allocate(12 * ents.size).order(ByteOrder.LITTLE_ENDIAN)
            for ((e, b) in ents.zip(blocks)) {
                dir.putShort(e.a.toShort()); dir.putShort(e.t.toShort()); dir.putInt(sefPos - cur); dir.putInt(b.size); cur += b.size
            }
            val tail = ByteBuffer.allocate(12 + 12 * ents.size + 8).order(ByteOrder.LITTLE_ENDIAN)
            tail.put("SEFH".toByteArray(ISO)); tail.putInt(p.ver); tail.putInt(ents.size); tail.put(dir.array())
            tail.putInt(12 + 12 * ents.size); tail.put("SEFT".toByteArray(ISO))
            val out = newJpg + body + tail.array()

            // self-check: layout must parse and the video block must start with an MP4 'ftyp'
            val chk = parse(out)?.ents?.sortedBy { it.pos }?.getOrNull(vi)
            if (chk == null || String(out, chk.pos + 24 + 4, 4, ISO) != "ftyp") return r("fail", "self-check failed")
            if (out.size.toLong() > PhotoCompressor.CAP || out.size.toLong() >= item.size) return r("keep", "no gain", out.size.toLong(), q)

            val outF = File(ctx.cacheDir, "gm-m-${item.id}.out.jpg").also { work += it; it.writeBytes(out) }
            val newUri = MediaWriter.insert(ctx, item, item.name, "image/jpeg", outF, video = false) ?: return r("fail", "write/verify failed")
            var note = "ok · motion"
            if (trashOriginal) {
                val shown = MediaWriter.displayName(ctx, newUri)
                note += " · " + Trash.discard(ctx, item, newUri, if (shown != item.name) item.name else null)
            }
            History.add(ctx, JSONObject().apply {
                put("t", System.currentTimeMillis()); put("name", item.name); put("old", item.size); put("new", out.size.toLong())
                put("origId", item.id); put("newUri", newUri.toString()); put("q", q); put("scale", pre0.toDouble())
            })
            return r("ok", note, out.size.toLong(), q)
        } catch (e: Throwable) {
            return r("fail", e.javaClass.simpleName + ": " + e.message)
        } finally { work.forEach { it.delete() } }
    }
}
