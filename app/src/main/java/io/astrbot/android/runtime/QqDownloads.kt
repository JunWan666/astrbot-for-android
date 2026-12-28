package io.astrbot.android.runtime

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class QqRelease(
    val version: String, val bytes: Long, val sha256: String, val mirror: HttpUrl, val official: HttpUrl?
)

internal class QqCatalog(config: JSONObject) {
    val releases = config.getJSONArray("versions").let { entries ->
        List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            QqRelease(
                entry.getString("version"), entry.getLong("bytes"), entry.getString("sha256"),
                entry.getString("mirror").toHttpUrl(),
                entry.optString("official").takeIf { it.isNotEmpty() }?.toHttpUrl()
            )
        }
    }
    val default = releases.single { it.version == config.getString("defaultVersion") }

    fun installed(marker: JSONObject?): QqRelease? = releases.firstOrNull {
        it.version == marker?.optString("version") && it.sha256 == marker.optString("archiveSHA256")
    }

    // The website can replace a build without changing the advertised short version.
    fun current(linux: JSONObject): QqRelease? = releases.firstOrNull {
        it.official?.toString() == linux.getJSONObject("armDownloadUrl").getString("deb") &&
            it.version.substringBefore('-') == linux.getString("version")
    }
}

internal enum class QqSource { AUTO, MIRROR, CUSTOM }

internal data class QqChoice(val release: QqRelease, val source: QqSource, val custom: String = "") {
    fun urls(): List<HttpUrl> = when (source) {
        QqSource.AUTO -> listOfNotNull(release.official, release.mirror)
        QqSource.MIRROR -> listOf(release.mirror)
        QqSource.CUSTOM -> listOfNotNull(QqDownloads.customUrl(custom))
    }
}

internal class QqHttpError(val status: Int) : IOException()
internal class QqSourceError : IOException()

internal object QqDownloads {
    private const val CONFIG = "https://qq-web.cdn-go.cn/im.qq.com_new/latest/rainbow/pcConfig.json"
    private const val SIGN = "https://im.qq.com/http2rpc/gotrpc/noauth/trpc.qqntv2.urlsign.UrlSign/GetSign"
    private val client = OkHttpClient.Builder().followRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.MINUTES).build()

    fun customUrl(text: String): HttpUrl? = text.trim().takeIf {
        it.length <= 4096 && it.startsWith("https://", ignoreCase = true) && it.none(Char::isWhitespace)
    }?.toHttpUrlOrNull()?.takeIf { safe(it) }

    private fun safe(url: HttpUrl) = url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null

    private fun metadata(response: Response): JSONObject = response.use {
        if (it.code != 200) throw QqHttpError(it.code)
        val input = it.body?.source() ?: throw QqSourceError()
        if (input.request(256 * 1024 + 1L)) throw QqSourceError()
        JSONObject(input.readUtf8())
    }

    fun latest(): JSONObject {
        val call = client.newCall(Request.Builder().url(CONFIG).build())
        call.timeout().timeout(15, TimeUnit.SECONDS)
        return metadata(call.execute()).getJSONObject("Linux")
    }

    // Only the URL embedded in the APK is sent to Tencent. Get a fresh URL on every resume.
    private fun signed(chain: Interceptor.Chain, original: HttpUrl): HttpUrl {
        if (!safe(original) || original.host != "qqdl.gtimg.cn" || original.query != null) throw QqSourceError()
        val request = Request.Builder().url(SIGN)
            .header("x-oidb", """{"uint32_command":"0x9b8e","uint32_service_type":1}""")
            .post(JSONObject().put("url", original.toString()).toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            val result = metadata(chain.proceed(request))
            if (result.getInt("retcode") != 0) throw QqSourceError()
            val url = result.getJSONObject("data").getString("url").toHttpUrlOrNull() ?: throw QqSourceError()
            if (url.newBuilder().query(null).build() != original) throw QqSourceError()
            return url
        } catch (_: JSONException) {
            throw QqSourceError()
        }
    }

    fun forDownload(choice: QqChoice) = client.newBuilder().addInterceptor(redirects(choice)).build()

    // Preserve Range across GitHub's temporary asset URL. Check every hop before sending the request.
    private fun redirects(choice: QqChoice) = Interceptor { chain ->
        val request = chain.request()
        val official = choice.source == QqSource.AUTO && request.url == choice.release.official
        var url = if (official) signed(chain, request.url) else request.url
        for (step in 0..5) {
            val allowed = when {
                choice.source == QqSource.CUSTOM -> true
                official -> url.host == "qqdl.gtimg.cn"
                else -> url.host in setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
            }
            if (!safe(url) || !allowed) throw QqSourceError()
            val response = chain.proceed(request.newBuilder().url(url).build())
            if (!response.isRedirect) return@Interceptor response
            url = response.use { it.header("Location")?.let(url::resolve) ?: throw QqSourceError() }
        }
        throw QqSourceError()
    }
}
