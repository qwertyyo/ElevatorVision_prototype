package com.example.elevatorvision.kijun

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class KijunOfflineStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val base = URI("https://qwertyyo.github.io/kijun/")
    private val googleCssUrl = "https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR&display=swap"

    private fun sampleHtml(): String = """
        <!doctype html>
        <html>
        <head>
          <link rel="stylesheet" href="$googleCssUrl">
          <link rel="stylesheet" href="katex/katex.min.css">
          <script src="katex/katex.min.js"></script>
        </head>
        <body>
          <script id="data" type="application/json">
          {
            "b22": [{"text": "\u0010hel_p19_0.webp|600|400\u000e"}],
            "es_figures": {"1": {"file": "es_figure_Ⅰ_2.webp"}},
            "std": [{"img": [["std-9.webp", 1, 100, 100]]}],
            "alternative_criteria": {
              "media": {"m1": {"file": "object-abc.webp"}},
              "topics": [{"versions": [{"pages": [["cargo-01.webp", 1000, 1400]]}]}]
            }
          }
          </script>
        </body>
        </html>
    """.trimIndent()

    private fun baseAssets(): MutableMap<String, FakePayload> = linkedMapOf(
        "https://qwertyyo.github.io/kijun/index.html" to FakePayload(sampleHtml().toByteArray(), "\"idx-1\""),
        "https://qwertyyo.github.io/kijun/config.json" to FakePayload("{}".toByteArray(), "\"cfg-1\""),
        "https://qwertyyo.github.io/kijun/release.json" to FakePayload("{\"version\":\"1\"}".toByteArray(), "\"rel-1\""),
        "https://qwertyyo.github.io/kijun/katex/katex.min.css" to FakePayload(
            "@font-face{src:url(fonts/KaTeX_Main-Regular.woff2)}".toByteArray(),
            "\"kcss-1\""
        ),
        "https://qwertyyo.github.io/kijun/katex/katex.min.js" to FakePayload("window.katex={};".toByteArray(), "\"kjs-1\""),
        "https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2" to FakePayload("WOFF2".toByteArray(), "\"kf-1\""),
        "https://qwertyyo.github.io/kijun/fig/hel_p19_0.webp" to FakePayload("IMG_HEL".toByteArray(), "\"f1\""),
        "https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp" to FakePayload("IMG_ROMAN".toByteArray(), "\"f2\""),
        "https://qwertyyo.github.io/kijun/stdimg/std-9.webp" to FakePayload("IMG_STD".toByteArray(), "\"f3\""),
        "https://qwertyyo.github.io/kijun/alt-pages/object-abc.webp" to FakePayload("IMG_ALT_OBJ".toByteArray(), "\"f4\""),
        "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp" to FakePayload("IMG_ALT_PAGE".toByteArray(), "\"f5\""),
        googleCssUrl to FakePayload("@font-face{src:url(https://fonts.gstatic.com/s/ibm/a.ttf)}".toByteArray(), null),
        "https://fonts.gstatic.com/s/ibm/a.ttf" to FakePayload("TTF".toByteArray(), "\"gf-1\"")
    )

    @Test
    fun syncDownloadsAllImagesReportsProgressAndServesOffline() = runBlocking {
        val root = tempFolder.newFolder("kijun_site")
        // Simulate opening online once before any complete snapshot exists.
        root.resolve("index.html").writeText("<html>old online-only</html>")

        val server = FakeServer(baseAssets())
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.hasIndex())
        assertFalse(store.hasCompleteOfflineCopy())

        val updates = CopyOnWriteArrayList<KijunDownloadProgress>()
        val ok = store.sync(manual = true) { updates += it }

        assertTrue(ok)
        assertTrue(store.hasCompleteOfflineCopy())
        assertTrue(updates.isNotEmpty())
        assertEquals(updates.last().total, updates.last().completed)
        assertTrue(updates.last().total >= 11)

        val expectedOffline = mapOf(
            "https://qwertyyo.github.io/kijun/fig/hel_p19_0.webp" to "IMG_HEL",
            "https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp" to "IMG_ROMAN",
            "https://qwertyyo.github.io/kijun/stdimg/std-9.webp" to "IMG_STD",
            "https://qwertyyo.github.io/kijun/alt-pages/object-abc.webp" to "IMG_ALT_OBJ",
            "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp" to "IMG_ALT_PAGE",
            "https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2" to "WOFF2"
        )
        for ((url, expectedBody) in expectedOffline) {
            val opened = store.openForRequest(url, online = false)
            assertNotNull("Expected offline file for $url", opened)
            val bytes = opened!!.second.use { it.readBytes() }
            assertArrayEquals(expectedBody.toByteArray(), bytes)
        }
    }

    @Test
    fun retriesTransientErrorsAndSucceeds() = runBlocking {
        val root = tempFolder.newFolder("kijun_retry")
        val target = "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp"
        val server = FakeServer(baseAssets(), transientFailures = mapOf(target to 2))
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.sync(manual = true))
        assertEquals(3, server.requestCount(target))
        assertTrue(store.hasCompleteOfflineCopy())
    }

    @Test
    fun failsFastWithoutPublishingOnRequired404() = runBlocking {
        val root = tempFolder.newFolder("kijun_404")
        val assets = baseAssets()
        val missing = "https://qwertyyo.github.io/kijun/alt-pages/object-abc.webp"
        assets.remove(missing)
        val server = FakeServer(assets)
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertFalse(store.sync(manual = true))
        assertEquals(1, server.requestCount(missing))
        assertFalse(store.hasCompleteOfflineCopy())
    }

    @Test
    fun ignoresOptionalGoogleFontsFailureAndPublishesAllRequiredImages() = runBlocking {
        val root = tempFolder.newFolder("kijun_opt_font")
        val assets = baseAssets()
        assets.remove(googleCssUrl)
        val server = FakeServer(assets)
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.sync(manual = true))
        assertTrue(store.hasCompleteOfflineCopy())
        assertNotNull(store.openForRequest("https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp", online = false))
    }

    @Test
    fun autoUpdateSkipsWhenCompleteAndRepairsMissingImageWhenDocumentsUnchanged() = runBlocking {
        val root = tempFolder.newFolder("kijun_repair")
        val server = FakeServer(baseAssets())
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.sync(manual = true))
        val cargoUrl = "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp"
        val beforeSkip = server.requestCount(cargoUrl)

        // Same documents + all required files present -> auto-update skips image downloads.
        assertTrue(store.sync(manual = false))
        assertEquals(beforeSkip, server.requestCount(cargoUrl))

        // Delete one required image from active snapshot -> auto-update must detect & repair it.
        val activeSnapshot = store.currentSnapshot()!!
        assertTrue(activeSnapshot.resolve("alt-pages/cargo-01.webp").delete())

        assertTrue(store.sync(manual = false))
        assertTrue(server.requestCount(cargoUrl) > beforeSkip)
        assertNotNull(store.openForRequest(cargoUrl, online = false))
    }

    private data class FakePayload(val bytes: ByteArray, val etag: String?)

    private class FakeServer(
        private val assets: Map<String, FakePayload>,
        private val transientFailures: Map<String, Int> = emptyMap()
    ) {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        fun requestCount(url: String): Int = counts[url]?.get() ?: 0

        fun connect(uri: URI): HttpURLConnection {
            val key = uri.toASCIIString()
            return FakeHttpURLConnection(uri.toURL(), key, assets, transientFailures, counts)
        }
    }

    private class FakeHttpURLConnection(
        url: URL,
        private val key: String,
        private val assets: Map<String, FakePayload>,
        private val transientFailures: Map<String, Int>,
        private val counts: ConcurrentHashMap<String, AtomicInteger>
    ) : HttpURLConnection(url) {
        private val headers = linkedMapOf<String, String>()
        private var resolvedCode: Int? = null
        private var payload: FakePayload? = null

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) headers[key] = value
        }

        private fun resolve() {
            if (resolvedCode != null) return
            val attempt = counts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
            val failCount = transientFailures[key] ?: 0
            if (attempt <= failCount) {
                if (attempt == 1) throw IOException("simulated reset")
                resolvedCode = 503
                return
            }
            val found = assets[key]
            if (found == null) {
                resolvedCode = 404
                return
            }
            payload = found
            val reqEtag = headers["If-None-Match"]
            resolvedCode = if (!found.etag.isNullOrEmpty() && reqEtag == found.etag) 304 else 200
        }

        override fun getResponseCode(): Int {
            resolve()
            return resolvedCode!!
        }

        override fun getContentLengthLong(): Long {
            resolve()
            return if (resolvedCode == 200) payload!!.bytes.size.toLong() else -1L
        }

        override fun getHeaderField(name: String?): String? {
            resolve()
            return if (name.equals("ETag", ignoreCase = true)) payload?.etag else null
        }

        override fun getInputStream(): InputStream {
            resolve()
            if (resolvedCode != 200) throw IOException("HTTP $resolvedCode")
            return ByteArrayInputStream(payload!!.bytes)
        }

        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
    }
}
