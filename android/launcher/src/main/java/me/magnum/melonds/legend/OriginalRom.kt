package me.magnum.melonds.legend

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import org.json.JSONObject

/** Releases after 4.0.3 hold one patch made from the clean Black 2 (USA, Europe), not a ROM. Same numbers as rom_delta.py. */
internal object OriginalRom {
    const val PATCH = "PokemonLegendBlack2-original.xdelta"
    const val META = "rom-original.json"
    private const val PATCH_LIMIT = 201326592L
    // Without the 0xff bytes at its end, so full and trimmed dumps give the same file.
    private const val SIZE = 294568184L
    private const val SHA = "50ab111a328b8531b8e50201c0daa68bb895ad79e8f0f6a79278e4d9ebb2318b"
    private val HEAD = "POKEMON B2\u0000\u0000IREO".toByteArray(Charsets.ISO_8859_1)

    class WrongRom : Exception(tr("File này không phải ROM Pokémon Black 2 gốc (USA, Europe). Hãy chọn file .nds gốc, chưa patch."))

    fun ready(store: File) = store.isFile && store.length() == SIZE

    /** Checks the file (.nds or .zip) a player picked and keeps it in [store]. */
    fun keep(input: InputStream, store: File, cancel: AtomicBoolean) {
        store.parentFile?.mkdirs()
        val part = File(store.path + ".part")
        try {
            val raw = input.buffered(1 shl 16)
            raw.mark(4)
            val zip = raw.read() == 'P'.code && raw.read() == 'K'.code
            raw.reset()
            val stream: InputStream = if (!zip) raw else ZipInputStream(raw).also { z ->
                while (true) {
                    val entry = z.nextEntry ?: throw WrongRom()
                    if (entry.name.lowercase().endsWith(".nds")) break
                }
            }
            val hash = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 18)
            val fill = ByteArray(1 shl 16) { -1 }
            var size = 0L
            var tail = 0L
            var first = true
            FileOutputStream(part).use { out ->
                while (true) {
                    check(!cancel.get())
                    var n = 0
                    while (n < buf.size) {
                        val got = stream.read(buf, n, buf.size - n)
                        if (got < 0) break
                        n += got
                    }
                    if (n == 0) break
                    if (first && (n < 16 || !buf.copyOf(16).contentEquals(HEAD))) throw WrongRom()
                    first = false
                    var body = n
                    while (body > 0 && buf[body-1] == (-1).toByte()) body--
                    if (body > 0) {
                        size += tail + body
                        if (size > SIZE) throw WrongRom()
                        while (tail > 0) {
                            val span = minOf(tail, fill.size.toLong()).toInt()
                            out.write(fill, 0, span)
                            hash.update(fill, 0, span)
                            tail -= span
                        }
                        out.write(buf, 0, body)
                        hash.update(buf, 0, body)
                    }
                    tail += n - body
                }
                out.fd.sync()
            }
            if (size != SIZE || hash.digest().joinToString("") { "%02x".format(it) } != SHA) throw WrongRom()
            android.system.Os.rename(part.path, store.path)
        } finally {
            part.delete()
        }
    }

    /** Builds the release in [dest], which is only left there when its hash is right. */
    fun prepare(remote: RemoteReleaseInfo, store: File, dest: File, cancel: AtomicBoolean,
                status: (String) -> Unit, fetch: (String, File, Long) -> Unit) {
        val meta = remote.assets.getValue(META)
        val delta = remote.assets.getValue(PATCH)
        val manifest = File(dest.path + ".json")
        val patch = File(dest.path + ".xdelta")
        fun fetchChecked(asset: JSONObject, file: File) {
            check(!cancel.get())
            fetch(asset.getString("browser_download_url"), file, asset.getLong("size"))
            check(!cancel.get())
            require(file.length() == asset.getLong("size") && "sha256:" + RomDelta.digest(file, cancel) == asset.getString("digest"))
        }
        try {
            require(meta.getLong("size") in 1..4096L && delta.getLong("size") in 1..PATCH_LIMIT)
            fetchChecked(meta, manifest)
            val j = JSONObject(manifest.readText())
            val size = j.getLong("targetSize")
            require(j.getString("format") == "lb2-original-1" && j.getString("to") == remote.version && size in 1..1073741824L)
            require(j.getLong("sourceSize") == SIZE && j.getString("sourceSha256") == SHA)
            require(j.getLong("patchSize") == delta.getLong("size") && "sha256:" + j.getString("patchSha256") == delta.getString("digest"))
            val need = delta.getLong("size") + size + 16777216L
            if ((dest.parentFile?.usableSpace ?: 0L) < need) throw IOException(tr("Không đủ dung lượng trống. Cần khoảng {} MB.", need shr 20))
            status(tr("Đang kiểm tra ROM gốc…"))
            if (RomDelta.digest(store, cancel) != SHA) { store.delete(); throw WrongRom() }
            fetchChecked(delta, patch)
            status(tr("Đang áp dụng bản vá và kiểm tra ROM…"))
            RomDelta.decode(store, patch, dest, size, cancel)
            require(RomDelta.digest(dest, cancel) == j.getString("targetSha256"))
        } catch (e: Throwable) {
            dest.delete()
            throw e
        } finally {
            manifest.delete()
            patch.delete()
        }
    }
}
