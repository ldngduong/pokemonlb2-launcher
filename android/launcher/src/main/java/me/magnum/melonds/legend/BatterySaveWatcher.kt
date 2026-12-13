package me.magnum.melonds.legend

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Observes the battery file written by DraStic, independently of emulator save states. */
internal class BatterySaveWatcher(context: Context, private val account: String, baseline: String,
                                  private val continuesCloudSave: Boolean) {
    private val cloud = CloudSave(context)
    private val file = File(DraSticSession.dataDirectory(context), "backup/legend.sav")
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var lastQueued = baseline
    private var candidate = ""
    private var stableSignature: Pair<Long, Long>? = null

    fun start() {
        executor.scheduleWithFixedDelay({
            try {
                inspect()
            } catch (error: Exception) {
                // DraStic may be replacing the file. Only retry a newly stable image.
                candidate = ""
                stableSignature = null
                Log.d("LegendCloudSave", "Battery snapshot not ready", error)
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    fun stop() {
        executor.shutdown()
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun inspect() {
        if (file.length() == 0L) return
        val before = file.length() to file.lastModified()
        if (before == stableSignature) return
        val raw = DraSticGameFiles.readSave(FileInputStream(file))
        val after = file.length() to file.lastModified()
        if (before != after) {
            candidate = ""
            return
        }
        val digest = CloudSave.hex(raw)
        if (digest == lastQueued) {
            stableSignature = after
            candidate = ""
            return
        }
        if (digest == candidate) {
            cloud.queue(account, raw, continuesCloudSave)
            lastQueued = digest
            stableSignature = after
        }
        candidate = digest
    }
}
