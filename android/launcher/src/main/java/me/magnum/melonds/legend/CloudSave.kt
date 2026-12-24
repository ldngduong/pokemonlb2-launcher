package me.magnum.melonds.legend

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal class CloudSave(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.noBackupFilesDir, "cloud-save").apply { mkdirs() }
    private val credentials = AtomicFile(File(dir, "account"))
    private val flow = AtomicFile(File(dir, "sign-in"))
    private val prefs = app.getSharedPreferences("legend_cloud_sync", Context.MODE_PRIVATE)

    data class Account(val id: String, val email: String, val token: String, val name: String)
    data class Remote(val data: ByteArray, val revision: String, val updated: Long)

    class HttpFailure(val status: Int, val code: String) : IOException(
        when (code) {
            "oauth_unconfigured" -> tr("Đăng nhập Google đang chờ cấu hình máy chủ.")
            "sign_in_required" -> tr("Phiên đã hết hạn. Hãy đăng nhập lại bằng Google.")
            "save_has_changed" -> tr("Cloud có tiến trình khác. Hãy chọn giữ save trên máy hoặc khôi phục từ cloud.")
            "invalid_oauth_claim" -> tr("Phiên đăng nhập đã hết hạn. Hãy thử đăng nhập lại.")
            else -> tr("Cloud save tạm thời không khả dụng (HTTP {}).", status)
        }
    )

    fun account(): Account? = synchronized(lock) {
        readSecret(credentials)?.let {
            Account(it.getString("account"), it.getString("email"), it.getString("token"), it.optString("name"))
        }
    }

    fun signInUrl(): Uri = synchronized(networkLock) {
        val response = json("POST", "/v1/oauth/start", json = JSONObject().put("app", app.packageName))
        val address = Uri.parse(response.getString("authorizationUrl"))
        if (address.scheme != "https" || address.host != "accounts.google.com") {
            throw IOException(tr("Địa chỉ Google sign-in không hợp lệ."))
        }
        synchronized(lock) {
            writeSecret(flow, JSONObject().put("proof", response.getString("proof"))
                .put("expires", System.currentTimeMillis() + response.getLong("expiresIn") * 1000))
        }
        address
    }

    fun completeSignIn(uri: Uri) = synchronized(networkLock) {
        val proof = synchronized(lock) {
            val pending = readSecret(flow) ?: throw IOException(tr("Hãy bắt đầu đăng nhập từ cài đặt launcher."))
            if (pending.getLong("expires") < System.currentTimeMillis()) {
                flow.delete()
                throw IOException(tr("Phiên đăng nhập đã hết hạn. Hãy thử lại."))
            }
            pending.getString("proof")
        }
        val claim = uri.getQueryParameter("claim")
            ?: throw IOException(tr("Chưa hoàn thành đăng nhập Google."))
        val response = json("POST", "/v1/oauth/claim", json = JSONObject().put("claim", claim).put("proof", proof))
        val id = response.getString("account")
        if (!digestPattern.matches(id)) throw IOException(tr("Tài khoản cloud không hợp lệ."))
        synchronized(lock) {
            writeSecret(credentials, response)
            flow.delete()
            if (prefs.getString("status.$id", "") == "expired") status(id, "")
        }
        schedulePending()
    }

    fun signOut(): Boolean = synchronized(networkLock) {
        val old = synchronized(lock) {
            val previous = account()
            credentials.delete()
            flow.delete()
            previous
        } ?: return@synchronized true
        try {
            json("POST", "/v1/logout", old.token, JSONObject())
            true
        } catch (failure: HttpFailure) {
            failure.status == 401
        } catch (_: IOException) {
            false
        }
    }

    fun describe(account: Account): String = synchronized(lock) {
        when (prefs.getString("status.${account.id}", "")) {
            "conflict" -> tr("Có hai tiến trình khác nhau. Hãy chọn bản muốn giữ.")
            "expired" -> tr("Phiên đã hết hạn. Hãy đăng nhập lại.")
            "invalid" -> tr("Không thể đồng bộ file save đang chờ. Save trong máy vẫn còn.")
            else -> if (pending(account.id).baseFile.isFile) tr("Có save đang chờ đồng bộ.")
            else if (prefs.contains("rev.${account.id}")) tr("Save đã đồng bộ.")
            else tr("Sẵn sàng tự đồng bộ khi bạn lưu trong game.")
        }
    }

    fun hasConflict(): Boolean = synchronized(lock) {
        val id = account()?.id ?: return@synchronized false
        prefs.getString("status.$id", "") == "conflict"
    }

    fun addStatusListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun removeStatusListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun canContinue(accountId: String, baseline: String): Boolean = synchronized(lock) {
        if (!prefs.contains("rev.$accountId")) return@synchronized true
        if (baseline == prefs.getString("digest.$accountId", null)) return@synchronized true
        val queued = pending(accountId)
        queued.baseFile.isFile && runCatching { hex(queued.readFully()) == baseline }.getOrDefault(false)
    }

    // The account and lineage are pinned when DraStic opens the game.
    fun queue(accountId: String, data: ByteArray, continuesCloudSave: Boolean) {
        synchronized(lock) {
            if (!digestPattern.matches(accountId) || account()?.id != accountId) return
            val pending = pending(accountId)
            if (!pending.baseFile.isFile || !pending.readFully().contentEquals(data)) write(pending, data)
            if (!continuesCloudSave) status(accountId, "conflict")
        }
        schedulePending()
    }

    fun schedulePending() {
        synchronized(lock) {
            val id = account()?.id ?: return
            if (!pending(id).baseFile.isFile || prefs.getString("status.$id", "") in setOf("expired", "conflict", "invalid")) return
            WorkManager.getInstance(app).enqueueUniqueWork("legend-cloud-battery", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<CloudSaveWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build())
        }
    }

    fun pushPending(): Boolean = synchronized(networkLock) {
        val current = account() ?: return@synchronized true
        val file = pending(current.id)
        val snapshot = synchronized(lock) {
            if (prefs.getString("status.${current.id}", "") in setOf("expired", "conflict", "invalid") || !file.baseFile.isFile) {
                null
            } else file.readFully()
        } ?: return@synchronized true
        try {
            val base = prefs.getString("rev.${current.id}", "0") ?: "0"
            val revision = upload(current, base, snapshot)
            synchronized(lock) {
                val stillQueued = file.baseFile.isFile && file.readFully().contentEquals(snapshot)
                val changedLineage = !stillQueued && prefs.getString("status.${current.id}", "") == "conflict"
                record(current.id, revision, snapshot)
                if (stillQueued) file.delete()
                if (changedLineage) status(current.id, "conflict")
            }
            true
        } catch (failure: HttpFailure) {
            when (failure.status) {
                401 -> status(current.id, "expired")
                409 -> status(current.id, "conflict")
                422 -> status(current.id, "invalid")
                else -> return@synchronized false
            }
            true
        }
    }

    fun latest(): Remote? = synchronized(networkLock) { fetch(requireAccount()) }

    fun keepLocal(data: ByteArray, expected: String) = synchronized(networkLock) {
        val current = requireAccount()
        val revision = upload(current, expected, data)
        synchronized(lock) {
            record(current.id, revision, data)
            pending(current.id).delete()
        }
    }

    fun restore(expected: String, apply: (ByteArray) -> Unit) = synchronized(networkLock) {
        val current = requireAccount()
        val latest = fetch(current) ?: throw IOException(tr("Tài khoản chưa có save trên cloud."))
        if (latest.revision != expected) throw IOException(tr("Cloud vừa thay đổi. Hãy kiểm tra tiến trình lại."))
        apply(latest.data)
        synchronized(lock) {
            record(current.id, latest.revision, latest.data)
            pending(current.id).delete()
        }
    }

    private fun fetch(current: Account): Remote? {
        try {
            return request("GET", "/v1/save", current.token) { connection ->
                val revision = connection.getHeaderField("ETag")?.trim('"').orEmpty()
                if (!revisionPattern.matches(revision)) throw IOException(tr("Phiên bản save cloud không hợp lệ."))
                val data = DraSticGameFiles.readSave(connection.inputStream)
                if (hex(data) != connection.getHeaderField("X-Save-SHA256")) throw IOException(tr("Mã kiểm tra save cloud không khớp."))
                Remote(data, revision, connection.getHeaderField("X-Save-Updated")?.toLongOrNull() ?: 0L)
            }
        } catch (failure: HttpFailure) {
            if (failure.status == 404) return null
            if (failure.status == 401) status(current.id, "expired")
            throw failure
        }
    }

    private fun upload(current: Account, base: String, data: ByteArray): String =
        request("PUT", "/v1/save", current.token, data, "application/octet-stream", base) { connection ->
            val body = responseJson(connection)
            val revision = body.getString("revision")
            if (!revisionPattern.matches(revision) || body.getString("digest") != hex(data)) {
                throw IOException(tr("Phản hồi đồng bộ save không hợp lệ."))
            }
            revision
        }

    private fun requireAccount() = account() ?: throw IOException(tr("Chưa kết nối tài khoản Google."))
    private fun pending(id: String) = AtomicFile(File(dir, "$id.sav"))
    private fun status(id: String, status: String) { prefs.edit().putString("status.$id", status).commit() }
    private fun record(id: String, revision: String, data: ByteArray) {
        if (!prefs.edit().putString("rev.$id", revision).putString("digest.$id", hex(data)).remove("status.$id").commit()) {
            throw IOException(tr("Không lưu được trạng thái cloud."))
        }
    }

    private fun json(method: String, path: String, token: String? = null, json: JSONObject): JSONObject =
        request(method, path, token, json.toString().toByteArray(), "application/json", read = ::responseJson)

    private fun responseJson(connection: HttpsURLConnection) = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })

    private fun <T> request(method: String, path: String, token: String?, data: ByteArray? = null,
                            contentType: String? = null, base: String? = null, read: (HttpsURLConnection) -> T): T {
        val connection = URL(origin + path).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            base?.let { connection.setRequestProperty("If-Match", "\"$it\"") }
            if (data != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(data.size)
                connection.outputStream.use { it.write(data) }
            }
            val code = connection.responseCode
            if (code != 200) {
                val reason = connection.errorStream?.use { stream ->
                    val prefix = ByteArray(1024)
                    val length = stream.read(prefix)
                    if (length < 0) "" else runCatching { JSONObject(String(prefix, 0, length)).optString("error") }.getOrDefault("")
                }.orEmpty()
                throw HttpFailure(code, reason)
            }
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun readSecret(file: AtomicFile): JSONObject? {
        if (!file.baseFile.exists()) return null
        return try {
            val saved = JSONObject(file.readFully().decodeToString())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(saved.getString("iv"), Base64.NO_WRAP)))
            JSONObject(cipher.doFinal(Base64.decode(saved.getString("data"), Base64.NO_WRAP)).decodeToString())
        } catch (_: Exception) {
            null
        }
    }

    private fun writeSecret(file: AtomicFile, body: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val saved = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(cipher.doFinal(body.toString().toByteArray()), Base64.NO_WRAP))
        write(file, saved.toString().toByteArray())
    }

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }

    companion object {
        private const val origin = "https://save.duongle.dev"
        private const val keyAlias = "legend.cloud.credentials"
        private val lock = Any()
        private val networkLock = Any()
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val revisionPattern = Regex("[0-9a-f]{32}")
        fun eligible(rom: File): Boolean = runCatching {
            FileInputStream(rom).use { input ->
                val header = ByteArray(16)
                java.io.DataInputStream(input).readFully(header)
                header.decodeToString(0, 12).trimEnd('\u0000', ' ') == "LEGEND B2" &&
                    header.decodeToString(12, 16).startsWith("IRE")
            }
        }.getOrDefault(false)

        fun hex(data: ByteArray): String = DraSticGameFiles.hex(DraSticGameFiles.digest(data))
    }
}

class CloudSaveWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        if (CloudSave(applicationContext).pushPending()) Result.success() else Result.retry()
    } catch (_: Exception) {
        Result.retry()
    }
}
