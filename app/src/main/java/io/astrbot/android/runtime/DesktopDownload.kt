package io.astrbot.android.runtime

import io.astrbot.android.AppText
import io.astrbot.android.LocalizedStateException
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Sources may change during a retry, but the pinned archive size and digest must stay the same. */
internal object DesktopDownload {
    suspend fun fetch(choice: QqChoice, archive: File, onFallback: () -> Unit) {
        val urls = choice.urls()
        checkLocalized(urls.isNotEmpty()) { AppText.get(R.string.qq_custom_invalid) }
        val client = QqDownloads.forDownload(choice)
        for ((index, url) in urls.withIndex()) {
            try {
                download(client, url, archive, choice.release.bytes)
                return
            } catch (error: IOException) {
                DesktopInstallStore.checkpoint()
                if (index < urls.lastIndex) {
                    onFallback()
                    continue
                }
                // Signed and user-entered URLs must not appear in logs or diagnostics.
                throw LocalizedStateException(when (error) {
                    is QqHttpError -> AppText.get(R.string.qq_http_failed, error.status)
                    is QqSourceError -> AppText.get(R.string.qq_source_failed)
                    else -> AppText.get(R.string.desktop_download_failed)
                })
            }
        }
    }

    private suspend fun download(client: OkHttpClient, url: HttpUrl, archive: File, size: Long) = coroutineScope {
        var lastTime = System.nanoTime()
        var lastBytes = archive.length()
        DesktopInstallStore.progress(lastBytes,size,0)
        while (archive.length() < size) {
            DesktopInstallStore.checkpoint()
            var offset = archive.length()
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
                .apply { if (offset > 0) header("Range","bytes=$offset-") }.build()
            val call = client.newCall(request)
            DesktopInstallStore.attach(call)
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    if (response.code != 200 && response.code != 206) throw QqHttpError(response.code)
                    val body = response.body ?: throw QqSourceError()
                    val expected = if (response.code == 206) size - offset else size
                    if (body.contentLength() >= 0 && body.contentLength() != expected) throw QqSourceError()
                    if (response.code == 200 && offset > 0) {
                        archive.outputStream().close(); offset = 0; lastBytes = 0; lastTime = System.nanoTime()
                    }
                    if (response.code == 206 && response.header("Content-Range") != "bytes $offset-${size - 1}/$size")
                        throw QqSourceError()
                    body.byteStream().use { input ->
                        java.io.FileOutputStream(archive,true).use { output ->
                            val buffer = ByteArray(65536)
                            var count = offset
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (DesktopInstallStore.interrupted()) break
                                val read = input.read(buffer)
                                if (read < 0) break
                                checkLocalized(count + read <= size) { AppText.get(R.string.desktop_integrity_failed) }
                                output.write(buffer,0,read); count += read
                                val now = System.nanoTime()
                                if (now - lastTime >= TimeUnit.MILLISECONDS.toNanos(250) || count == size) {
                                    val speed = ((count - lastBytes).coerceAtLeast(0) * 1_000_000_000.0 / (now-lastTime).coerceAtLeast(1)).toLong()
                                    DesktopInstallStore.progress(count,size,speed); lastTime = now; lastBytes = count
                                }
                            }
                        }
                    }
                }
            } catch (failure: IOException) {
                if (!DesktopInstallStore.interrupted()) throw failure
            } finally { DesktopInstallStore.attach(null); cancellation.cancelAndJoin() }
            if (!DesktopInstallStore.interrupted() && archive.length() < size) throw IOException("Incomplete archive")
        }
        DesktopInstallStore.checkpoint()
        DesktopInstallStore.progress(archive.length(),size,0)
    }
}
