package exh.util

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.BANDWIDTH_HERO
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.NONE
import eu.kanade.domain.source.service.SourcePreferences.DataSaver.WSRV_NL
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.log.xLogD
import exh.log.xLogE
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import tachiyomi.core.common.preference.Preference
import java.io.IOException
import java.util.UUID

interface DataSaver {

    fun compress(imageUrl: String): String

    companion object {
        val NoOp = object : DataSaver {
            override fun compress(imageUrl: String): String = imageUrl
        }

        suspend fun HttpSource.getImage(page: Page, dataSaver: DataSaver): Response {
            if (dataSaver is BandwidthHeroDataSaver) {
                return dataSaver.getImage(this, page)
            }

            val imageUrl = page.imageUrl ?: return getImage(page)
            page.imageUrl = dataSaver.compress(imageUrl)
            return try {
                getImage(page)
            } finally {
                page.imageUrl = imageUrl
            }
        }
    }
}

fun DataSaver(source: Source, preferences: SourcePreferences): DataSaver {
    val dataSaver = preferences.dataSaver().get()
    if (dataSaver != NONE && source.id.toString() in preferences.dataSaverExcludedSources().get()) {
        return DataSaver.NoOp
    }
    return when (dataSaver) {
        NONE -> DataSaver.NoOp
        BANDWIDTH_HERO -> BandwidthHeroDataSaver(preferences)
        WSRV_NL -> WsrvNlDataSaver(preferences)
    }
}

@Serializable
internal data class BandwidthHeroRequest(
    val version: Int,
    @SerialName("client_request_id") val clientRequestId: String,
    val source: BandwidthHeroSource,
    val output: BandwidthHeroOutput,
)

@Serializable
internal data class BandwidthHeroSource(
    val url: String,
    val method: String,
    val headers: List<BandwidthHeroHeader>,
)

@Serializable
internal data class BandwidthHeroHeader(val name: String, val value: String)

@Serializable
internal data class BandwidthHeroOutput(
    val jpeg: Boolean,
    val grayscale: Boolean,
    val quality: Int,
)

@Serializable
private data class BandwidthHeroProblem(
    val code: String? = null,
    val cause: String? = null,
    val fix: String? = null,
    val details: JsonElement? = null,
)

private class CapturedRequestException : IOException("Bandwidth Hero request capture complete")

internal sealed interface ImageRequestCapture {
    data class Remote(val request: Request) : ImageRequestCapture
    data class Local(val response: Response) : ImageRequestCapture
}

private class BandwidthHeroDataSaver(preferences: SourcePreferences) : DataSaver {
    private val dataSaverServer = preferences.dataSaverServer().get().trimEnd('/')
    private val ignoreJpg = preferences.dataSaverIgnoreJpeg().get()
    private val ignoreGif = preferences.dataSaverIgnoreGif().get()
    private val jpeg = preferences.dataSaverImageFormatJpeg().get()
    private val quality = preferences.dataSaverImageQuality().get()
    private val grayscale = preferences.dataSaverColorBW().get()

    override fun compress(imageUrl: String): String = imageUrl

    suspend fun getImage(source: HttpSource, page: Page): Response {
        val imageUrl = page.imageUrl ?: return source.getImage(page)
        if (!shouldProxy(imageUrl)) return source.getImage(page)

        val captured = when (
            val capture = captureFinalApplicationRequest(source.client, source.imageRequestForDataSaver(page))
        ) {
            is ImageRequestCapture.Remote -> capture.request
            is ImageRequestCapture.Local -> {
                xLogD("Bandwidth Hero bypass: source client produced a local response for url=$imageUrl")
                return capture.response
            }
        }
        if (captured.method != "GET" || captured.body != null) {
            xLogD("Bandwidth Hero bypass: method=${captured.method}, hasBody=${captured.body != null}, url=${captured.url}")
            return source.getImage(page)
        }

        val requestId = UUID.randomUUID().toString()
        val loadedCookies = try {
            source.client.cookieJar.loadForRequest(captured.url).map { it.name to it.value }
        } catch (_: Exception) {
            emptyList()
        }
        val sourceHeaders = mergeBandwidthHeroCookies(captured, loadedCookies)
        val envelope = BandwidthHeroRequest(
            version = 1,
            clientRequestId = requestId,
            source = BandwidthHeroSource(
                url = captured.url.toString(),
                method = captured.method,
                headers = sourceHeaders,
            ),
            output = BandwidthHeroOutput(jpeg = jpeg, grayscale = grayscale, quality = quality),
        )
        val body = bandwidthHeroJson.encodeToString(envelope)
        val proxyUrl = "$dataSaverServer/v1/komikku"

        xLogD(
            "Bandwidth Hero capture: client_request_id=$requestId method=${captured.method} " +
                "url=${captured.url}\n${formatHeaders(sourceHeaders)}",
        )
        xLogD("Bandwidth Hero POST: client_request_id=$requestId url=$proxyUrl body=$body")

        val proxyRequest = Request.Builder()
            .url(proxyUrl)
            .header("X-Client-Request-ID", requestId)
            .post(body.toRequestBody(jsonMime))
            .build()
        val response = source.client.newCachelessCallWithProgress(proxyRequest, page).await()
        val serverRequestId = response.header("X-Request-ID") ?: "<missing>"
        xLogD(
            "Bandwidth Hero response: client_request_id=$requestId server_request_id=$serverRequestId " +
                "protocol=${response.protocol} status=${response.code} ${response.message}\n${response.headers}",
        )
        if (!response.isSuccessful) {
            val problemBody = response.peekBody(MAX_PROBLEM_BYTES).string()
            val problem = runCatching { bandwidthHeroJson.decodeFromString<BandwidthHeroProblem>(problemBody) }.getOrNull()
            xLogE(
                "Bandwidth Hero problem: client_request_id=$requestId server_request_id=$serverRequestId " +
                    "status=${response.code} code=${problem?.code} cause=${problem?.cause} fix=${problem?.fix} " +
                    "details=${problem?.details} body=$problemBody",
            )
            response.close()
            throw HttpException(response.code)
        }
        return response
    }

    private fun shouldProxy(imageUrl: String): Boolean {
        if (dataSaverServer.isBlank() || imageUrl.contains(dataSaverServer)) return false
        if (ignoreJpg && (imageUrl.contains(".jpeg", true) || imageUrl.contains(".jpg", true))) return false
        if (ignoreGif && imageUrl.contains(".gif", true)) return false
        return true
    }

    private fun formatHeaders(headers: List<BandwidthHeroHeader>): String = headers.joinToString("\n") {
        "> ${it.name}: ${it.value}"
    }

    companion object {
        private const val MAX_PROBLEM_BYTES = 64L * 1024L
        private val bandwidthHeroJson = Json { encodeDefaults = true }
    }
}

internal fun captureFinalApplicationRequest(client: OkHttpClient, request: Request): ImageRequestCapture {
    var captured: Request? = null
    val captureClient = client.newBuilder()
        .addInterceptor { chain ->
            captured = chain.request()
            throw CapturedRequestException()
        }
        .build()
    return try {
        ImageRequestCapture.Local(captureClient.newCall(request).execute())
    } catch (e: IOException) {
        val finalRequest = captured ?: throw e
        ImageRequestCapture.Remote(finalRequest)
    }
}

internal fun mergeBandwidthHeroCookies(
    request: Request,
    cookieJarCookies: List<Pair<String, String>>,
): List<BandwidthHeroHeader> {
    val explicitCookies = request.headers.values("Cookie").flatMap(::parseCookiePairs)
    val explicitNames = explicitCookies.mapTo(mutableSetOf()) { it.first }
    val cookieValue = (explicitCookies + cookieJarCookies.filterNot { it.first in explicitNames })
        .distinctBy { it.first }
        .joinToString("; ") { (name, value) -> "$name=$value" }
    return buildList {
        request.headers.forEach { (name, value) ->
            if (!name.equals("Cookie", ignoreCase = true)) add(BandwidthHeroHeader(name, value))
        }
        if (cookieValue.isNotEmpty()) add(BandwidthHeroHeader("Cookie", cookieValue))
    }
}

private fun parseCookiePairs(value: String): List<Pair<String, String>> = value.split(';').mapNotNull { part ->
    val separator = part.indexOf('=')
    if (separator <= 0) null else part.substring(0, separator).trim() to part.substring(separator + 1).trim()
}

private class WsrvNlDataSaver(preferences: SourcePreferences) : DataSaver {
    private val ignoreJpg = preferences.dataSaverIgnoreJpeg().get()
    private val ignoreGif = preferences.dataSaverIgnoreGif().get()
    private val format = preferences.dataSaverImageFormatJpeg().get()
    private val quality = preferences.dataSaverImageQuality().get()

    override fun compress(imageUrl: String): String {
        return when {
            imageUrl.contains(".jpeg", true) || imageUrl.contains(".jpg", true) -> if (ignoreJpg) imageUrl else getUrl(imageUrl)
            imageUrl.contains(".gif", true) -> if (ignoreGif) imageUrl else getUrl(imageUrl)
            else -> getUrl(imageUrl)
        }
    }

    private fun getUrl(imageUrl: String): String {
        return "https://wsrv.nl/?url=$imageUrl" +
            if (imageUrl.contains(".webp", true) || imageUrl.contains(".gif", true)) {
                if (!format) "&q=$quality&n=-1" else "&output=jpg&q=$quality&n=-1"
            } else {
                if (format) "&output=jpg&q=$quality" else "&output=webp&q=$quality"
            }
    }
}
