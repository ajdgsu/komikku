package exh.util

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class DataSaverTest {

    @Test
    fun `source generated image response bypasses bandwidth hero`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(png.toResponseBody("image/png".toMediaType()))
                    .build()
            }
            .build()
        val request = Request.Builder()
            .url("http://tachiyomi-lib-textinterceptor/comments")
            .build()

        val capture = captureFinalApplicationRequest(client, request)

        assertTrue(capture is ImageRequestCapture.Local)
        (capture as ImageRequestCapture.Local).response.use { response ->
            assertEquals("image/png", response.body.contentType().toString())
            assertTrue(response.body.bytes().contentEquals(png))
        }
    }

    @Test
    fun `network image request is captured for bandwidth hero`() {
        val request = Request.Builder()
            .url("https://example.org/image.webp")
            .header("Referer", "https://example.org/reader")
            .build()

        val capture = captureFinalApplicationRequest(OkHttpClient(), request)

        assertTrue(capture is ImageRequestCapture.Remote)
        assertEquals(request, (capture as ImageRequestCapture.Remote).request)
    }

    @Test
    fun `request envelope preserves URL headers and output options`() {
        val envelope = BandwidthHeroRequest(
            version = 1,
            clientRequestId = "request-id",
            source = BandwidthHeroSource(
                url = "https://example.org/漫画.webp?a=1&b=x=y",
                method = "GET",
                headers = listOf(
                    BandwidthHeroHeader("Referer", "https://example.org/reader"),
                    BandwidthHeroHeader("X-Repeated", "first"),
                    BandwidthHeroHeader("X-Repeated", "second"),
                ),
            ),
            output = BandwidthHeroOutput(jpeg = true, grayscale = false, quality = 83),
        )

        val json = Json { encodeDefaults = true }.encodeToString(envelope)

        assertTrue(json.contains("\"version\":1"))
        assertTrue(json.contains("\"client_request_id\":\"request-id\""))
        assertTrue(json.contains("%") || json.contains("漫画"))
        assertTrue(json.contains("a=1&b=x=y"))
        assertEquals(2, "X-Repeated".toRegex().findAll(json).count())
        assertTrue(json.contains("\"quality\":83"))
    }

    @Test
    fun `explicit request cookies win and jar fills missing names`() {
        val request = Request.Builder()
            .url("https://example.org/image.webp")
            .addHeader("User-Agent", "Komikku-Test")
            .addHeader("Cookie", "session=explicit; theme=dark")
            .build()

        val headers = mergeBandwidthHeroCookies(
            request,
            listOf("session" to "jar", "token" to "abc"),
        )

        assertEquals("Komikku-Test", headers.single { it.name == "User-Agent" }.value)
        assertEquals("session=explicit; theme=dark; token=abc", headers.single { it.name == "Cookie" }.value)
        assertEquals(1, headers.count { it.name.equals("Cookie", ignoreCase = true) })
    }

    @Test
    fun `translated data saver quality summaries contain no bare percent`() {
        val invalidPercent = Regex("(?<!%)%(?![%0-9a-zA-Z])")
        val projectDirectory = Path.of(System.getProperty("user.dir"))
        val repositoryRoot = if (Files.isDirectory(projectDirectory.resolve("i18n-sy"))) {
            projectDirectory
        } else {
            projectDirectory.parent
        }
        val resourceRoot = repositoryRoot.resolve("i18n-sy/src/commonMain/moko-resources")
        Files.list(resourceRoot).use { locales ->
            locales.filter { Files.isDirectory(it) }.forEach { localePath ->
                val locale = localePath.fileName.toString()
                val stringsFile = localePath.resolve("strings.xml")
                if (!Files.isRegularFile(stringsFile)) return@forEach
                val xml = String(Files.readAllBytes(stringsFile))
                val summary = Regex("<string name=\"data_saver_image_quality_summary\">(.*?)</string>")
                    .find(xml)
                    ?.groupValues
                    ?.get(1)
                    ?: return@forEach
                assertFalse(invalidPercent.containsMatchIn(summary), "$locale contains a bare percent: $summary")
            }
        }
    }
}
