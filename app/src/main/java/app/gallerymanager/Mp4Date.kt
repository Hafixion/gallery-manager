package app.gallerymanager

import java.io.RandomAccessFile

/** Writes [unixSeconds] into an MP4's mvhd/tkhd/mdhd boxes. Android reads "date taken" from these. */
fun setMp4Date(file: java.io.File, unixSeconds: Long) {
    val v = unixSeconds + 2082844800L
    RandomAccessFile(file, "rw").use { f ->
        fun walk(start: Long, end: Long) {
            var s = start
            while (s + 8 <= end) {
                f.seek(s)
                var size = f.readInt().toLong() and 0xffffffffL
                val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
                var head = 8L
                if (size == 1L) { size = f.readLong(); head = 16 } else if (size == 0L) size = end - s
                if (size < head) return
                if (type == "moov" || type == "trak" || type == "mdia") walk(s + head, s + size)
                else if (type == "mvhd" || type == "tkhd" || type == "mdhd") {
                    f.seek(s + head)
                    val long = f.read() == 1
                    f.seek(s + head + 4)
                    repeat(2) { if (long) f.writeLong(v) else f.writeInt(v.toInt()) }
                }
                s += size
            }
        }
        walk(0, f.length())
    }
}
