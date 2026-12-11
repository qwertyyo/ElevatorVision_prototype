package com.example.elevatorvision.kijun

import kotlinx.coroutines.Dispatchers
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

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
            },
            "law": [{"text": "\u2063TBL{\"rows\":[[{\"t\":\"\\u0010law-kc1.webp|300|400\\u000e\"}]]}"}]
          }
          </script>
        </body>
        </html>
    """.trimIndent()

    private fun baseAssets(): MutableMap<String, FakePayload> = linkedMapOf(
        "https://qwertyyo.github.io/kijun/index.html" to FakePayload(sampleHtml().toByteArray(), "\"idx-1\"", contentEncoding = "gzip"),
        "https://qwertyyo.github.io/kijun/config.json" to FakePayload("{}".toByteArray(), "\"cfg-1\""),
        "https://qwertyyo.github.io/kijun/release.json" to FakePayload("{\"version\":\"1\"}".toByteArray(), "\"rel-1\""),
        "https://qwertyyo.github.io/kijun/katex/katex.min.css" to FakePayload(
            "@font-face{src:url(fonts/KaTeX_Main-Regular.woff2)}".toByteArray(),
            "\"kcss-1\"",
            contentEncoding = "gzip"
        ),
        "https://qwertyyo.github.io/kijun/katex/katex.min.js" to FakePayload("window.katex={};".toByteArray(), "\"kjs-1\"", contentEncoding = "gzip"),
        "https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2" to FakePayload("WOFF2".toByteArray(), "\"kf-1\""),
        "https://qwertyyo.github.io/kijun/fig/hel_p19_0.webp" to FakePayload("IMG_HEL".toByteArray(), "\"f1\""),
        "https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp" to FakePayload("IMG_ROMAN".toByteArray(), "\"f2\""),
        "https://qwertyyo.github.io/kijun/fig/law-kc1.webp" to FakePayload("IMG_KC".toByteArray(), "\"f6\""),
        "https://qwertyyo.github.io/kijun/stdimg/std-9.webp" to FakePayload("IMG_STD".toByteArray(), "\"f3\""),
        "https://qwertyyo.github.io/kijun/alt-pages/object-abc.webp" to FakePayload("IMG_ALT_OBJ".toByteArray(), "\"f4\""),
        "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp" to FakePayload("IMG_ALT_PAGE".toByteArray(), "\"f5\"")
    )

    @Test
    fun syncDownloadsGzippedDocumentsAndAllImagesCleansLegacyRootAndEmitsMonotonicProgress() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_site")
        root.resolve("index.html").writeText("<html>old online-only</html>")
        root.resolve("fig").mkdirs()
        root.resolve("fig/legacy_only.webp").writeText("LEGACY")

        val server = FakeServer(baseAssets())
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.hasIndex())
        assertFalse(store.hasCompleteOfflineCopy())

        val updates = CopyOnWriteArrayList<KijunDownloadProgress>()
        val ok = store.sync(manual = true) { updates += it }

        assertTrue(ok)
        assertTrue(store.hasCompleteOfflineCopy())
        assertNotNull(store.currentSnapshotId())
        assertFalse("pending/ must be removed after publish", root.resolve(".snapshots/pending").exists())
        assertFalse("legacy root index.html must be cleaned", root.resolve("index.html").exists())
        assertFalse("legacy root fig/ must be cleaned", root.resolve("fig/legacy_only.webp").exists())

        assertTrue(updates.isNotEmpty())
        for (i in updates.indices) {
            assertTrue("completed <= total", updates[i].completed <= updates[i].total)
            if (i > 0) {
                assertTrue("completed must not decrease", updates[i].completed >= updates[i - 1].completed)
                assertTrue("total must not decrease", updates[i].total >= updates[i - 1].total)
            }
        }
        assertEquals(updates.last().total, updates.last().completed)
        assertEquals(100, updates.last().percent)
        assertEquals(0, server.requestCount(googleCssUrl))

        val totalRequestsAfterSync = server.totalRequests()

        val expectedAssets = mapOf(
            "https://qwertyyo.github.io/kijun/" to sampleHtml(),
            "https://qwertyyo.github.io/kijun/fig/hel_p19_0.webp" to "IMG_HEL",
            "https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp" to "IMG_ROMAN",
            "https://qwertyyo.github.io/kijun/fig/law-kc1.webp" to "IMG_KC",
            "https://qwertyyo.github.io/kijun/stdimg/std-9.webp" to "IMG_STD",
            "https://qwertyyo.github.io/kijun/alt-pages/object-abc.webp" to "IMG_ALT_OBJ",
            "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp" to "IMG_ALT_PAGE",
            "https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2" to "WOFF2"
        )
        // Snapshot-first: opening while ONLINE must serve from snapshot with ZERO network calls.
        for ((url, expectedBody) in expectedAssets) {
            val opened = store.openForRequest(url, online = true)
            assertNotNull("Expected snapshot file for $url", opened)
            val bytes = opened!!.second.use { it.readBytes() }
            assertArrayEquals(expectedBody.toByteArray(), bytes)
        }
        assertEquals(totalRequestsAfterSync, server.totalRequests())

        // Opening while OFFLINE serves the exact same files.
        for ((url, expectedBody) in expectedAssets) {
            val opened = store.openForRequest(url, online = false)
            assertNotNull("Expected offline file for $url", opened)
            val bytes = opened!!.second.use { it.readBytes() }
            assertArrayEquals(expectedBody.toByteArray(), bytes)
        }
    }

    @Test
    fun retriesTransientErrorsAndSucceeds() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_retry")
        val target = "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp"
        val server = FakeServer(baseAssets(), transientFailures = mapOf(target to 2))
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.sync(manual = true))
        assertEquals(3, server.requestCount(target))
        assertTrue(store.hasCompleteOfflineCopy())
    }

    @Test
    fun failsFastAndCancelsRemainingBatchOnRequired404() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_404")
        val manyFigs = (1..40).joinToString(",") { i -> """{"file":"fig_$i.webp"}""" }
        val html = """
            <!doctype html><html><body>
            <script id="data" type="application/json">{"es_figures": [$manyFigs]}</script>
            </body></html>
        """.trimIndent()
        val assets = linkedMapOf(
            "https://qwertyyo.github.io/kijun/index.html" to FakePayload(html.toByteArray(), "\"idx\""),
            "https://qwertyyo.github.io/kijun/config.json" to FakePayload("{}".toByteArray(), "\"cfg\""),
            "https://qwertyyo.github.io/kijun/release.json" to FakePayload("{}".toByteArray(), "\"rel\"")
        )
        // fig_1 is missing (404); fig_2..fig_40 exist with a small delay so fail-fast aborts before downloading all of them.
        for (i in 2..40) {
            assets["https://qwertyyo.github.io/kijun/fig/fig_$i.webp"] =
                FakePayload("IMG_$i".toByteArray(), "\"e$i\"", delayMs = 80L)
        }
        val server = FakeServer(assets)
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertFalse(store.sync(manual = true))
        assertEquals(1, server.requestCount("https://qwertyyo.github.io/kijun/fig/fig_1.webp"))
        assertFalse(store.hasCompleteOfflineCopy())
        val imageRequests = (2..40).sumOf { i -> server.requestCount("https://qwertyyo.github.io/kijun/fig/fig_$i.webp") }
        assertTrue("Expected fail-fast to abort before fetching all 39 delayed images, fetched $imageRequests", imageRequests < 25)
    }

    @Test
    fun fastPathAutoSkipLeavesNoPendingDirectoryAndHandlesChangedReleaseDoc() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_fastpath")
        val assets = baseAssets()
        val server = FakeServer(assets)
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        assertTrue(store.sync(manual = true))
        val initialSnapshot = store.currentSnapshotId()
        val cargoUrl = "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp"
        val beforeSkip = server.requestCount(cargoUrl)

        // Seed a leftover pending directory (as from an older build) and verify fast-skip cleans it.
        root.resolve(".snapshots/pending/fig").mkdirs()
        root.resolve(".snapshots/pending/fig/leftover.webp").writeText("STALE")

        assertTrue(store.sync(manual = false))
        assertEquals(beforeSkip, server.requestCount(cargoUrl))
        assertEquals(initialSnapshot, store.currentSnapshotId())
        assertFalse("Fast-path skip must leave no pending/ dir", root.resolve(".snapshots/pending").exists())

        // Now update only release.json while index.html & config.json return 304 -> fast-path transitions to full sync cleanly.
        assets["https://qwertyyo.github.io/kijun/release.json"] =
            FakePayload("{\"version\":\"2\"}".toByteArray(), "\"rel-2\"")
        assertTrue(store.sync(manual = false))
        assertFalse(root.resolve(".snapshots/pending").exists())
        val updatedRelease = store.openForRequest("https://qwertyyo.github.io/kijun/release.json", online = false)
        assertNotNull(updatedRelease)
        assertEquals("{\"version\":\"2\"}", updatedRelease!!.second.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    @Test
    fun prunesStalePendingFilesAndRepairsLegacySnapshotWithoutMarker() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_prune_repair")
        val server = FakeServer(baseAssets())
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L, 1L))

        // Seed stale files in pending/ from an earlier interrupted run.
        root.resolve(".snapshots/pending/fig").mkdirs()
        root.resolve(".snapshots/pending/fig/obsolete.webp").writeText("OLD")
        root.resolve(".snapshots/pending/.meta/fig").mkdirs()
        root.resolve(".snapshots/pending/.meta/fig/obsolete.webp.etag").writeText("\"old\"")

        assertTrue(store.sync(manual = true))
        val published = store.currentSnapshot()!!
        assertFalse("Obsolete pending file must be pruned", published.resolve("fig/obsolete.webp").exists())
        assertFalse("Obsolete pending etag must be pruned", published.resolve(".meta/fig/obsolete.webp.etag").exists())

        // Simulate legacy snapshot without complete.v3 marker (all files present): auto-sync writes marker & removes pending/.
        assertTrue(published.resolve(".meta/complete.v3").delete())
        assertTrue(store.sync(manual = false))
        assertTrue(published.resolve(".meta/complete.v3").isFile)
        assertFalse(root.resolve(".snapshots/pending").exists())

        // Simulate legacy snapshot without marker AND missing an image -> auto-sync repairs it.
        assertTrue(published.resolve(".meta/complete.v3").delete())
        assertTrue(published.resolve("alt-pages/cargo-01.webp").delete())
        val cargoUrl = "https://qwertyyo.github.io/kijun/alt-pages/cargo-01.webp"
        val beforeRepair = server.requestCount(cargoUrl)
        assertTrue(store.sync(manual = false))
        assertTrue(server.requestCount(cargoUrl) > beforeRepair)
        assertTrue(store.currentSnapshot()!!.resolve(".meta/complete.v3").isFile)
        assertNotNull(store.openForRequest(cargoUrl, online = false))
    }

    @Test
    fun handlesXGzipChunkedAndRejectsUnsupportedOrCorruptEncodings() = runBlocking(Dispatchers.IO) {
        // 1. x-gzip with unknown content-length (-1, chunked) succeeds.
        val okRoot = tempFolder.newFolder("kijun_xgzip")
        val okAssets = baseAssets()
        okAssets["https://qwertyyo.github.io/kijun/index.html"] = FakePayload(
            sampleHtml().toByteArray(),
            "\"idx-xgzip\"",
            contentEncoding = "x-gzip",
            chunked = true
        )
        val okStore = KijunOfflineStore(base, okRoot, connect = FakeServer(okAssets)::connect, retryBackoffMs = longArrayOf(1L))
        assertTrue(okStore.sync(manual = true))
        val opened = okStore.openForRequest("https://qwertyyo.github.io/kijun/", online = false)
        assertEquals(sampleHtml(), opened!!.second.use { it.readBytes().toString(Charsets.UTF_8) })

        // 2. Unsupported Content-Encoding ("br") fails without corrupting snapshot.
        val brRoot = tempFolder.newFolder("kijun_br")
        val brAssets = baseAssets()
        brAssets["https://qwertyyo.github.io/kijun/config.json"] = FakePayload(
            "{}".toByteArray(),
            "\"cfg-br\"",
            contentEncoding = "br",
            rawWireOverride = byteArrayOf(1, 2, 3, 4)
        )
        val brStore = KijunOfflineStore(base, brRoot, connect = FakeServer(brAssets)::connect, retryBackoffMs = longArrayOf(1L))
        assertFalse(brStore.sync(manual = true))
        assertFalse(brStore.hasCompleteOfflineCopy())

        // 3. Truncated gzip stream fails cleanly.
        val truncRoot = tempFolder.newFolder("kijun_trunc")
        val truncAssets = baseAssets()
        val fullGzip = gzipBytes("{}".toByteArray())
        truncAssets["https://qwertyyo.github.io/kijun/config.json"] = FakePayload(
            "{}".toByteArray(),
            "\"cfg-trunc\"",
            contentEncoding = "gzip",
            rawWireOverride = fullGzip.copyOf(fullGzip.size - 4)
        )
        val truncStore = KijunOfflineStore(base, truncRoot, connect = FakeServer(truncAssets)::connect, retryBackoffMs = longArrayOf(1L))
        assertFalse(truncStore.sync(manual = true))
        assertFalse(truncStore.hasCompleteOfflineCopy())

        // 4. Advertised Content-Length mismatch (truncated HTTP transfer) fails cleanly.
        val mismatchRoot = tempFolder.newFolder("kijun_mismatch")
        val mismatchAssets = baseAssets()
        mismatchAssets["https://qwertyyo.github.io/kijun/config.json"] = FakePayload(
            "{}".toByteArray(),
            "\"cfg-mismatch\"",
            contentEncoding = "gzip",
            advertisedLengthOverride = fullGzip.size.toLong() + 10L
        )
        val mismatchStore = KijunOfflineStore(base, mismatchRoot, connect = FakeServer(mismatchAssets)::connect, retryBackoffMs = longArrayOf(1L))
        assertFalse(mismatchStore.sync(manual = true))
        assertFalse(mismatchStore.hasCompleteOfflineCopy())

        // 5. Unread trailing chunk after gzip stream EOF fails cleanly.
        val trailRoot = tempFolder.newFolder("kijun_trail")
        val trailAssets = baseAssets()
        trailAssets["https://qwertyyo.github.io/kijun/config.json"] = FakePayload(
            "{}".toByteArray(),
            "\"cfg-trail\"",
            contentEncoding = "gzip",
            chunked = true,
            wireChunks = listOf(fullGzip, byteArrayOf(0x41, 0x42, 0x43))
        )
        val trailStore = KijunOfflineStore(base, trailRoot, connect = FakeServer(trailAssets)::connect, retryBackoffMs = longArrayOf(1L))
        assertFalse(trailStore.sync(manual = true))
        assertFalse(trailStore.hasCompleteOfflineCopy())
    }

    @Test
    fun selfHealsCorruptEtagFiles() = runBlocking(Dispatchers.IO) {
        val root = tempFolder.newFolder("kijun_etag")
        val server = FakeServer(baseAssets())
        val store = KijunOfflineStore(base, root, connect = server::connect, retryBackoffMs = longArrayOf(1L))

        assertTrue(store.sync(manual = true))
        val activeSnapshot = store.currentSnapshot()!!
        // Corrupt the saved ETag with CR/LF injection characters.
        activeSnapshot.resolve(".meta/index.html.etag").writeText("\"idx-1\"\r\nX-Injected: bad")

        // Auto-sync must discard corrupt ETag, avoid sending CR/LF header, and heal the ETag file.
        assertTrue(store.sync(manual = false))
        assertEquals("\"idx-1\"", activeSnapshot.resolve(".meta/index.html.etag").readText())
        assertFalse(root.resolve(".snapshots/pending").exists())
    }

    private fun gzipBytes(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    private data class FakePayload(
        val bytes: ByteArray,
        val etag: String?,
        val contentEncoding: String? = null,
        val chunked: Boolean = false,
        val rawWireOverride: ByteArray? = null,
        val advertisedLengthOverride: Long? = null,
        val wireChunks: List<ByteArray>? = null,
        val delayMs: Long = 0L
    ) {
        val wireBytes: ByteArray by lazy {
            if (rawWireOverride != null) rawWireOverride
            else if (contentEncoding == "gzip" || contentEncoding == "x-gzip") {
                ByteArrayOutputStream().apply {
                    GZIPOutputStream(this).use { it.write(bytes) }
                }.toByteArray()
            } else bytes
        }
    }

    private class FakeServer(
        private val assets: Map<String, FakePayload>,
        private val transientFailures: Map<String, Int> = emptyMap()
    ) {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        fun requestCount(url: String): Int = counts[url]?.get() ?: 0

        fun totalRequests(): Int = counts.values.sumOf { it.get() }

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
        @Volatile
        private var disconnected = false

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) {
                if (value.contains('\r') || value.contains('\n')) {
                    throw IllegalArgumentException("Invalid header value for $key")
                }
                headers[key] = value
            }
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
            if (found.delayMs > 0L) {
                val end = System.currentTimeMillis() + found.delayMs
                while (System.currentTimeMillis() < end) {
                    if (disconnected) throw IOException("disconnected")
                    Thread.sleep(5L)
                }
            }
            if (disconnected) throw IOException("disconnected")
            payload = found
            val reqEtag = headers["If-None-Match"]
            resolvedCode = if (!found.etag.isNullOrEmpty() && reqEtag == found.etag) 304 else 200
        }

        private fun activeEncoding(): String? {
            val enc = payload?.contentEncoding ?: return null
            return if ((enc == "gzip" || enc == "x-gzip") &&
                headers["Accept-Encoding"]?.contains("gzip", ignoreCase = true) != true
            ) null else enc
        }

        override fun getResponseCode(): Int {
            resolve()
            return resolvedCode!!
        }

        override fun getContentEncoding(): String? {
            resolve()
            return if (resolvedCode == 200) activeEncoding() else null
        }

        override fun getContentLengthLong(): Long {
            resolve()
            if (resolvedCode != 200) return -1L
            val found = payload!!
            if (found.advertisedLengthOverride != null) return found.advertisedLengthOverride
            if (found.chunked) return -1L
            return if (activeEncoding() != null) found.wireBytes.size.toLong() else found.bytes.size.toLong()
        }

        override fun getHeaderField(name: String?): String? {
            resolve()
            return when {
                name.equals("ETag", ignoreCase = true) -> payload?.etag
                name.equals("Content-Encoding", ignoreCase = true) -> getContentEncoding()
                else -> null
            }
        }

        override fun getInputStream(): InputStream {
            resolve()
            if (resolvedCode != 200) throw IOException("HTTP $resolvedCode")
            val chunks = payload!!.wireChunks
            if (chunks != null) return ChunkedTestInputStream(chunks)
            val bytes = if (activeEncoding() != null) payload!!.wireBytes else payload!!.bytes
            return ByteArrayInputStream(bytes)
        }

        private class ChunkedTestInputStream(private val chunks: List<ByteArray>) : InputStream() {
            private var index = 0
            private var offset = 0

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n <= 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (index < chunks.size && offset >= chunks[index].size) {
                    index++
                    offset = 0
                }
                if (index >= chunks.size) return -1
                val cur = chunks[index]
                val count = minOf(len, cur.size - offset)
                System.arraycopy(cur, offset, b, off, count)
                offset += count
                return count
            }
        }

        override fun connect() = Unit
        override fun disconnect() {
            disconnected = true
        }
        override fun usingProxy(): Boolean = false
    }
}
