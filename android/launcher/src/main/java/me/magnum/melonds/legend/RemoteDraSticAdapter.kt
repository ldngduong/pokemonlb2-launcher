package me.magnum.melonds.legend

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Official ROM releases can supply a patch and mailbox addresses. The Lua body ships with the app. */
internal object RemoteDraSticAdapter {
    private const val ASSET = "PokemonLegendBlack2-DraSticAdapter.lba"
    private const val MAX_BYTES = 64 * 1024
    private const val TAG = "LegendAdapter"
    private val version = Regex("""(?:^|[ .(])Beta[ .](\d+\.\d+\.\d+)(?:[ ).]|$)""", RegexOption.IGNORE_CASE)
    private val hashFormat = Regex("[0-9a-f]{64}", RegexOption.IGNORE_CASE)

    class Adapter(val patch: ByteArray, val luaPrefix: String)

    @JvmStatic
    fun load(context: Context, source: File, digest: ByteArray): Adapter? {
        val revision = DraSticGameFiles.hex(digest)
        val dir = File(context.cacheDir, "rom-adapters")
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val cache = AtomicFile(File(dir, "$revision.lba"))
        try {
            cache.openRead().use { return parse(readLimited(it, MAX_BYTES), digest, source.length()) }
        } catch (e: IOException) {
            cache.delete()
        } catch (e: IllegalArgumentException) {
            cache.delete()
        }

        return try {
            val tag = version.find(source.name)?.groupValues?.get(1)?.let { "v$it" }
            val api = tag?.let { ReleaseClient.RELEASES_API_LATEST.substringBeforeLast('/') + "/tags/$it" }
                ?: ReleaseClient.RELEASES_API_LATEST
            val metadata = ReleaseClient.openWithRedirects(api, 3500)
            val release = try {
                if (metadata.responseCode != 200) return null
                JSONObject(metadata.inputStream.use { readLimited(it, 256 * 1024) }.toString(Charsets.UTF_8))
            } finally {
                metadata.disconnect()
            }
            val entries = release.getJSONArray("assets")
            val asset = (0 until entries.length()).map(entries::getJSONObject)
                .singleOrNull { it.optString("name") == ASSET } ?: return null
            val sha = asset.getString("digest").removePrefix("sha256:")
            val size = asset.getLong("size")
            val url = asset.getString("browser_download_url")
            val releaseTag = release.getString("tag_name")
            require(sha.matches(hashFormat) && size in 1L..MAX_BYTES.toLong())
            require(releaseTag.matches(Regex("v[0-9]+[.][0-9]+[.][0-9]+")))
            require(url == "${ReleaseClient.RELEASES_WEB_PAGE}/download/$releaseTag/$ASSET")
            val download = ReleaseClient.openWithRedirects(url, 3500)
            val bytes = try {
                if (download.responseCode != 200) return null
                download.inputStream.use { readLimited(it, MAX_BYTES) }
            } finally {
                download.disconnect()
            }
            require(bytes.size.toLong() == size && DraSticGameFiles.hex(DraSticGameFiles.digest(bytes))
                .equals(sha, ignoreCase = true))
            val adapter = parse(bytes, digest, source.length())
            val output = cache.startWrite()
            try {
                output.write(bytes)
                cache.finishWrite(output)
            } catch (e: IOException) {
                cache.failWrite(output)
                throw e
            }
            adapter
        } catch (e: Exception) {
            Log.w(TAG, "Could not load an official adapter for the installed ROM", e)
            null
        }
    }

    private fun parse(bytes: ByteArray, digest: ByteArray, romSize: Long): Adapter {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == 0x4c424131) // LBA1
        val magic = input.readInt()
        val heartbeat = input.readInt()
        val pointer = input.readInt()
        val arena = input.readInt()
        require(magic in 0x023a0000..0x023dfff4 && magic % 4 == 0 &&
            heartbeat == magic + 4 && pointer == magic + 8 && arena in 0x02300000..magic && arena % 4 == 0)
        val patch = bytes.copyOfRange(20, bytes.size)
        val header = DataInputStream(ByteArrayInputStream(patch))
        require(header.readInt() == 0x4c424431 && header.readLong() == romSize)
        val before = ByteArray(32).also(header::readFully)
        require(MessageDigest.isEqual(before, digest))
        val prefix = "local magic, heartbeat, pointer = 0x${magic.toString(16)}, 0x${heartbeat.toString(16)}, 0x${pointer.toString(16)}\n" +
            "local arena_limit = 0x${arena.toString(16)}\n"
        return Adapter(patch, prefix)
    }

    private fun readLimited(input: java.io.InputStream, limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return output.toByteArray()
            if (output.size() + read > limit) throw IOException("Adapter response is too large")
            output.write(buffer, 0, read)
        }
    }
}
