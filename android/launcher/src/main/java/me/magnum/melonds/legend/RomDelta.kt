package me.magnum.melonds.legend

import java.io.*
import java.util.zip.Adler32
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal object RomDelta {
    const val PATCH = "PokemonLegendBlack2.xdelta"
    const val META = "rom-update.json"

    private fun DataInputStream.number(): Int {
        var value = 0L
        repeat(5) {
            val b = readUnsignedByte()
            value = value * 128 + (b and 127)
            require(value <= Int.MAX_VALUE)
            if (b < 128) return value.toInt()
        }
        error("Invalid VCDIFF integer")
    }

    /** Many copies are a few bytes long: read the source in kept 64 KB pages instead of one call to storage each. */
    private class Pages(file: File) : Closeable {
        private val raf = RandomAccessFile(file, "r")
        private val total = raf.length()
        private val kept = object : LinkedHashMap<Long, ByteArray>(256, .75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<Long, ByteArray>) = size > 192
        }
        fun length() = total
        fun read(at: Long, out: ByteArray, off: Int, count: Int) {
            require(at >= 0 && at + count <= total)
            var done = 0
            while (done < count) {
                val page = (at + done) shr 16
                val start = ((at + done) and 65535).toInt()
                val data = kept.getOrPut(page) {
                    ByteArray(minOf(65536L, total - (page shl 16)).toInt()).also { raf.seek(page shl 16); raf.readFully(it) }
                }
                val span = minOf(count - done, data.size - start)
                System.arraycopy(data, start, out, off + done, span)
                done += span
            }
        }
        override fun close() = raf.close()
    }

    // Default VCDIFF table, xdelta3 Adler32, no secondary compression.
    // Keep only the active target window and its encoded sections in memory.
    internal fun decode(base: File, patch: File, dest: File, size: Long, cancel: AtomicBoolean) {
        Pages(base).use { src ->
            DataInputStream(patch.inputStream().buffered(65536)).use { p ->
                dest.outputStream().use { out ->
                    require(p.readInt() == 0xd6c3c400.toInt() && p.readUnsignedByte() == 0)
                    var total = 0L
                    val buf = ByteArray(1048576)
                    while (total < size) {
                        check(!cancel.get())
                        val flag = p.readUnsignedByte()
                        require(flag == 4 || flag == 5)
                        val length = if (flag == 5) p.number() else 0
                        val offset = if (flag == 5) p.number() else 0
                        require(offset.toLong() + length <= src.length())
                        val delta = p.number()
                        require(delta in 1..4194304)
                        val window = ByteArray(delta)
                        p.readFully(window)
                        val w = DataInputStream(window.inputStream())
                        val n = w.number()
                        require(n in 1..buf.size && total+n <= size && w.readUnsignedByte() == 0)
                        val sizes = IntArray(3) { w.number() }
                        val checksum = w.readInt()
                        var start = delta - w.available()
                        val parts = sizes.map {
                            require(it <= delta-start)
                            val section = DataInputStream(ByteArrayInputStream(window, start, it))
                            start += it
                            section
                        }
                        require(start == delta)
                        val (data, inst, addr) = parts
                        val near = IntArray(4)
                        val same = IntArray(768)
                        var slot = 0
                        var used = 0
                        fun add(count: Int) {
                            require(count in 1..(n-used))
                            data.readFully(buf, used, count)
                            used += count
                        }
                        fun copy(mode: Int, count: Int) {
                            require(count in 1..(n-used))
                            val a = when (mode) {
                                0 -> addr.number()
                                1 -> length + used - addr.number()
                                in 2..5 -> near[mode-2] + addr.number()
                                else -> same[(mode-6)*256 + addr.readUnsignedByte()]
                            }
                            require(a >= 0 && a < length + used)
                            near[slot] = a
                            slot = (slot+1)%4
                            same[a%768] = a
                            if (a < length) {
                                require(count <= length-a)
                                src.read(offset.toLong()+a, buf, used, count)
                                used += count
                            } else {
                                val from = a-length
                                val end = used+count
                                while (used < end) {
                                    val span = minOf(end-used, used-from)
                                    System.arraycopy(buf, from, buf, used, span)
                                    used += span
                                }
                            }
                        }
                        while (inst.available() > 0) {
                            when (val op = inst.readUnsignedByte()) {
                                0 -> {
                                    val count = inst.number()
                                    require(count in 1..(n-used))
                                    buf.fill(data.readByte(), used, used+count)
                                    used += count
                                }
                                1 -> add(inst.number())
                                in 2..18 -> add(op-1)
                                in 19..162 -> {
                                    val code = (op-19)%16
                                    copy((op-19)/16, if (code == 0) inst.number() else code+3)
                                }
                                in 163..234 -> {
                                    add(1+(op-163)%12/3)
                                    copy((op-163)/12, 4+(op-163)%3)
                                }
                                in 235..246 -> {
                                    add(1+(op-235)%4)
                                    copy(6+(op-235)/4, 4)
                                }
                                else -> {
                                    copy(op-247, 4)
                                    add(1)
                                }
                            }
                        }
                        require(used == n && data.available() == 0 && addr.available() == 0)
                        require(Adler32().apply { update(buf,0,n) }.value.toInt() == checksum)
                        out.write(buf,0,n)
                        total += n
                    }
                    require(p.read() == -1)
                    out.fd.sync()
                }
            }
        }
    }

    fun digest(file: File, cancel: AtomicBoolean): String {
        val h = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(262144)
            while (true) {
                check(!cancel.get())
                val n = input.read(buf)
                if (n < 0) break
                h.update(buf,0,n)
            }
        }
        return h.digest().joinToString("") { "%02x".format(it) }
    }

    fun prepare(remote: RemoteReleaseInfo, source: File?, version: String, dest: File,
                cancel: AtomicBoolean, status: (String) -> Unit, fetch: (String, File, Long) -> Unit) {
        val assets = remote.assets
        val full = assets[remote.romAssetName]
        val expected = full?.optString("digest").orEmpty().removePrefix("sha256:")
        val size = remote.fileSize
        val meta = assets[META]
        val delta = assets[PATCH]
        require(size in 1..1073741824L)
        fun fetchChecked(asset: JSONObject, file: File) {
            check(!cancel.get())
            fetch(asset.getString("browser_download_url"), file, asset.getLong("size"))
            require(file.length() == asset.getLong("size") && "sha256:"+digest(file,cancel) == asset.getString("digest"))
        }
        try {
            if (source != null && version != remote.version && meta != null && delta != null && expected.length == 64) {
                val manifest = File(dest.path+".json")
                val patch = File(dest.path+".xdelta")
                try {
                    require(meta.getLong("size") in 1..4096L && delta.getLong("size") in 1..minOf(size-1,33554432L))
                    status(tr("Đang kiểm tra ROM hiện tại…"))
                    fetchChecked(meta,manifest)
                    val j = JSONObject(manifest.readText())
                    require(j.getString("format") == "lb2-vcdiff-1" && j.getString("from") == version && j.getString("to") == remote.version)
                    require(j.getLong("targetSize") == size && j.getString("targetSha256") == expected)
                    require(j.getLong("patchSize") == delta.getLong("size") && "sha256:"+j.getString("patchSha256") == delta.getString("digest"))
                    require(source.length() == j.getLong("sourceSize") && digest(source,cancel) == j.getString("sourceSha256"))
                    fetchChecked(delta,patch)
                    status(tr("Đang áp dụng bản vá và kiểm tra ROM…"))
                    decode(source,patch,dest,size,cancel)
                    require(digest(dest,cancel) == expected)
                    return
                } catch (e: Exception) {
                    if (cancel.get() || e.message?.contains("ENOSPC") == true) throw e
                    dest.delete()
                    status(tr("Đang chuyển sang tải ROM đầy đủ…"))
                } finally {
                    manifest.delete()
                    patch.delete()
                }
            }
            check(!cancel.get())
            fetch(remote.downloadUrl,dest,size)
            require(dest.length() == size && (expected.isBlank() || expected == "null" || digest(dest,cancel) == expected)) {
                tr("ROM tải về không khớp bản phát hành.")
            }
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }
}
