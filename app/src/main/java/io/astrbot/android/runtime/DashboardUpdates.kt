package io.astrbot.android.runtime

import android.content.Context
import android.os.FileObserver
import io.astrbot.android.AppText
import io.astrbot.android.R
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONObject
import java.io.File

/** One authenticated dashboard request and its status, shared through the private manager mount. */
internal class DashboardUpdates(context: Context) {
    private val file = File(context.filesDir, "manager/dashboard-update.json")

    data class Task(val id: String, val version: String, val nonce: String, val previousStartTime: Long) {
        val requestedVersion get() = version.takeUnless { it == "latest" }
    }

    private fun read(): JSONObject? = runCatching {
        file.takeIf { it.isFile && it.length() in 1..8192 }?.let { JSONObject(it.readText()) }
    }.getOrNull()

    private fun task(record: JSONObject): Task? {
        val id = record.optString("id")
        val version = record.optString("version")
        val nonce = record.optString("nonce")
        if (!id.matches(Regex("[0-9a-zA-Z_-]{1,80}")) ||
            !(version == "latest" || ComponentVersion.supported(version)) || nonce.isEmpty()) return null
        return Task(id, version, nonce, record.optLong("previousStartTime"))
    }

    @Suppress("DEPRECATION")
    fun changes() = callbackFlow {
        val directory = requireNotNull(file.parentFile)
        directory.mkdirs()
        val observer = object : FileObserver(directory.path, FileObserver.MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == file.name) trySend(Unit)
            }
        }
        observer.startWatching()
        trySend(Unit)
        awaitClose { observer.stopWatching() }
    }

    fun interruptPrevious() {
        val value = read() ?: return
        if (value.optString("status") in setOf("queued", "running")) task(value)?.let(::interrupted)
    }

    fun claim(nonce: String?): Task? {
        val value = read()?.takeIf { it.optString("status") == "queued" } ?: return null
        val task = task(value) ?: return null
        if (nonce == null || nonce != task.nonce) {
            interrupted(task)
            return null
        }
        progress(task, "preparing", 0, AppText.get(R.string.upstream_checking, "AstrBot"))
        return task
    }

    fun running(id: String?): Task? = read()?.takeIf {
        it.optString("id") == id && it.optString("status") == "running"
    }?.let(::task)

    fun progress(task: Task, stage: String, percent: Int, message: String) = write(task, "running", stage, percent, message)
    fun complete(task: Task, message: String) = write(task, "success", "done", 100, message)
    fun fail(task: Task, message: String) = write(task, "error", "failed", 0, message)
    fun interrupted(task: Task) = fail(task, AppText.get(R.string.upstream_web_interrupted))

    private fun write(task: Task, status: String, stage: String, percent: Int, message: String) {
        DurableFiles.write(file, JSONObject().put("id", task.id).put("nonce", task.nonce).put("version", task.version)
            .put("status", status).put("stage", stage).put("percent", percent).put("message", message.take(1000))
            .put("previousStartTime", task.previousStartTime).put("updatedAt", System.currentTimeMillis()))
    }
}
