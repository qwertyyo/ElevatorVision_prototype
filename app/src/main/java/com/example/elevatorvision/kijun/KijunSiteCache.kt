package com.example.elevatorvision.kijun

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.example.elevatorvision.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

data class KijunDownloadProgress(val completed: Int, val total: Int) {
    val fraction: Float get() = if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else 0f
    val percent: Int get() = (fraction * 100).toInt().coerceIn(0, 100)
}

/** Keeps a complete offline copy and caches resources opened online separately. */
class KijunSiteCache(context: Context) {
    private val appContext = context.applicationContext
    val baseUrl: String = appContext.getString(R.string.kijun_base_url).trimEnd('/') + "/"
    private val store = KijunOfflineStore(
        baseUri = URI(baseUrl),
        root = File(appContext.filesDir, "kijun_site"),
        snapshotLock = snapshotLock,
        refreshMutex = refreshMutex,
        locks = locks,
        logWarning = { message, error ->
            if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
        }
    )

    fun hasCompleteOfflineCopy(): Boolean = store.hasCompleteOfflineCopy()

    fun hasIndex(): Boolean = store.hasIndex()

    fun currentSnapshotId(): String? = store.currentSnapshotId()

    fun isOnline(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun canAutoUpdate(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        return isOnline() && !cm.isActiveNetworkMetered
    }

    /** Called by WebView on a worker thread. Only GET requests for supported resources are stored. */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        val url = request.url.toString()
        // Use the device's built-in Korean system font instead of downloading/parsing ~9 MB of
        // unsubsetted Google TTF files on every WebView open.
        if (store.isBlockedExternalFont(url)) {
            return WebResourceResponse("text/css", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }
        val (file, stream) = store.openForRequest(url, isOnline()) ?: return null
        return response(file, stream)
    }

    /** Startup refreshes on unmetered connections. An explicit refresh can use mobile data too. */
    suspend fun prefetchAll(
        manual: Boolean,
        onProgress: (KijunDownloadProgress) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isOnline() || (!manual && !canAutoUpdate())) return@withContext false
        store.sync(manual, onProgress)
    }

    private fun response(file: File, stream: InputStream): WebResourceResponse {
        val mime = when (file.extension.lowercase()) {
            "html" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "webp" -> "image/webp"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "avif" -> "image/avif"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            else -> "application/octet-stream"
        }
        val encoding = if (mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("javascript")) "utf-8" else null
        return WebResourceResponse(mime, encoding, stream).apply {
            if (file.extension.lowercase() in FONT_TYPES) {
                responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
            }
        }
    }

    companion object {
        private const val TAG = "KijunSiteCache"
        private val FONT_TYPES = setOf("woff", "woff2", "ttf", "otf")
        private val snapshotLock = Any()
        private val refreshMutex = Mutex()
        private val locks = ConcurrentHashMap<String, Any>()
    }
}

internal enum class FetchResult {
    OK,
    RETRYABLE,
    PERMANENT
}

/** Pure-JVM offline snapshot manager so sync, retries and completeness can be unit-tested. */
internal class KijunOfflineStore(
    baseUri: URI,
    val root: File,
    private val snapshotLock: Any = Any(),
    private val refreshMutex: Mutex = Mutex(),
    private val locks: ConcurrentHashMap<String, Any> = ConcurrentHashMap(),
    private val connect: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection },
    private val retryBackoffMs: LongArray = RETRY_BACKOFF_MS,
    private val logWarning: (String, Throwable?) -> Unit = { _, _ -> }
) {
    private val resources = KijunResources(baseUri)
    private val snapshots = File(root, ".snapshots")
    private val pending = File(snapshots, "pending")
    private val active = File(snapshots, "active")

    fun hasCompleteOfflineCopy(): Boolean = synchronized(snapshotLock) {
        currentSnapshot() != null
    }

    fun hasIndex(): Boolean = synchronized(snapshotLock) {
        currentSnapshot() != null || usable(File(root, INDEX))
    }

    fun currentSnapshotId(): String? = synchronized(snapshotLock) {
        currentSnapshot()?.name
    }

    fun isBlockedExternalFont(url: String): Boolean = resources.isBlockedExternalFont(url)

    fun openForRequest(url: String, online: Boolean): Pair<File, InputStream>? {
        val resource = resources.request(url) ?: return null
        // Snapshot-first: when a verified offline snapshot has this resource, serve it directly
        // from local storage with zero network blocking or lock contention. Background/manual
        // prefetchAll() keeps the snapshot updated atomically.
        val fromSnapshot = synchronized(snapshotLock) {
            val offlineFile = currentSnapshot()?.resolve(resource.path)
            if (offlineFile != null && usable(offlineFile)) {
                runCatching { offlineFile to BufferedInputStream(offlineFile.inputStream(), IO_BUFFER_SIZE) }.getOrNull()
            } else {
                null
            }
        }
        if (fromSnapshot != null) return fromSnapshot

        // Fallback before the first offline snapshot exists (or for any file absent from it).
        val onlineFile = File(root, resource.path)
        if (online && fetch(resource, root, null) == FetchResult.OK && usable(onlineFile)) {
            return runCatching { onlineFile to BufferedInputStream(onlineFile.inputStream(), IO_BUFFER_SIZE) }.getOrNull()
        }
        return if (usable(onlineFile)) {
            runCatching { onlineFile to BufferedInputStream(onlineFile.inputStream(), IO_BUFFER_SIZE) }.getOrNull()
        } else {
            null
        }
    }

    suspend fun sync(
        manual: Boolean,
        onProgress: (KijunDownloadProgress) -> Unit = {}
    ): Boolean = refreshMutex.withLock {
        try {
            updateSnapshot(manual, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarning("Offline update failed", e)
            false
        }
    }

    private suspend fun updateSnapshot(
        manual: Boolean,
        onProgress: (KijunDownloadProgress) -> Unit
    ): Boolean {
        val previous = synchronized(snapshotLock) { currentSnapshot() }
        val documents = DOCUMENTS.map(resources::siteFile)
        if (downloadBatch(documents, previous) == null) return false

        // Fast path: if documents did not change and the active snapshot already carries the
        // current completeness marker, skip reading/parsing the 10 MB index.html JSON on startup.
        if (!manual && previous != null &&
            File(previous, COMPLETE_MARKER).isFile &&
            documents.all { sameDocument(it.path, previous) }
        ) {
            return true
        }

        val indexResources = resources.fromIndex(File(pending, INDEX).readText())
        if (!manual && previous != null &&
            documents.all { sameDocument(it.path, previous) } &&
            snapshotHasAllRequired(previous, indexResources)
        ) {
            writeAtomically(File(previous, COMPLETE_MARKER), COMPLETE_VERSION)
            return true
        }

        val seen = documents.toMutableSet()
        val expectedRequired = documents.toMutableSet()
        var batch = indexResources - seen
        val completed = AtomicInteger(documents.size)
        val total = AtomicInteger(documents.size + batch.size)
        onProgress(KijunDownloadProgress(completed.get(), total.get()))

        while (batch.isNotEmpty()) {
            val succeeded = downloadBatch(batch, previous, completed, total, onProgress) ?: return false
            seen += batch
            expectedRequired += batch.filterNot { it.optional }
            val nextBatch = succeeded
                .filter { it.path.endsWith(".css", ignoreCase = true) }
                .flatMapTo(mutableSetOf()) { sheet ->
                    val css = File(pending, sheet.path).readText()
                    resources.fromStylesheet(sheet, css).map { child ->
                        if (sheet.optional) child.copy(optional = true) else child
                    }
                }
                .minus(seen)
            if (nextBatch.isNotEmpty()) {
                total.addAndGet(nextBatch.size)
                onProgress(KijunDownloadProgress(completed.get(), total.get()))
            }
            batch = nextBatch
        }

        check(expectedRequired.all { usable(File(pending, it.path)) })
        writeAtomically(File(pending, COMPLETE_MARKER), COMPLETE_VERSION)
        publishSnapshot()
        onProgress(KijunDownloadProgress(total.get(), total.get()))
        return true
    }

    private fun snapshotHasAllRequired(snapshot: File, indexResources: Set<KijunResource>): Boolean =
        runCatching {
            val checked = mutableSetOf<KijunResource>()
            var batch = indexResources.filterTo(mutableSetOf()) { !it.optional }
            while (batch.isNotEmpty()) {
                if (!batch.all { usable(File(snapshot, it.path)) }) return@runCatching false
                checked += batch
                batch = batch
                    .filter { it.path.endsWith(".css", ignoreCase = true) }
                    .flatMapTo(mutableSetOf()) { sheet ->
                        resources.fromStylesheet(sheet, File(snapshot, sheet.path).readText())
                    }
                    .filterTo(mutableSetOf()) { !it.optional && it !in checked }
            }
            true
        }.getOrDefault(false)

    private fun sameDocument(path: String, previous: File): Boolean {
        val old = File(previous, path)
        val new = File(pending, path)
        return usable(old) && usable(new) && filesEqual(old, new)
    }

    private suspend fun downloadBatch(
        batch: Collection<KijunResource>,
        previous: File?,
        completed: AtomicInteger? = null,
        total: AtomicInteger? = null,
        onProgress: ((KijunDownloadProgress) -> Unit)? = null
    ): Set<KijunResource>? = coroutineScope {
        val permits = Semaphore(8)
        val results = batch.map { resource ->
            async {
                permits.withPermit {
                    ensureActive()
                    val ok = fetchWithRetry(resource, pending, previous)
                    if (completed != null && total != null && onProgress != null) {
                        onProgress(KijunDownloadProgress(completed.incrementAndGet(), total.get()))
                    }
                    resource to ok
                }
            }
        }.awaitAll()

        val failedRequired = results.filter { (res, ok) -> !ok && !res.optional }.map { it.first }
        if (failedRequired.isNotEmpty()) {
            logWarning(
                "Required resources failed (${failedRequired.size}/${batch.size}): " +
                    failedRequired.take(5).joinToString { it.path },
                null
            )
            return@coroutineScope null
        }

        val failedOptional = results.filter { (res, ok) -> !ok && res.optional }.map { it.first }
        if (failedOptional.isNotEmpty()) {
            logWarning(
                "Optional external resources skipped (${failedOptional.size}): " +
                    failedOptional.take(3).joinToString { it.path },
                null
            )
        }

        results.filter { it.second }.mapTo(mutableSetOf()) { it.first }
    }

    private suspend fun fetchWithRetry(
        resource: KijunResource,
        destination: File,
        previous: File?
    ): Boolean {
        val attempts = retryBackoffMs.size + 1
        for (attempt in 0 until attempts) {
            currentCoroutineContext().ensureActive()
            when (fetch(resource, destination, previous)) {
                FetchResult.OK -> return true
                FetchResult.PERMANENT -> return false
                FetchResult.RETRYABLE -> {
                    if (attempt < retryBackoffMs.size) {
                        delay(retryBackoffMs[attempt])
                    }
                }
            }
        }
        return false
    }

    /** A failed refresh leaves the active copy available and retains downloaded files for a retry. */
    private fun publishSnapshot() {
        val next = File(snapshots, "offline-${UUID.randomUUID()}")
        move(pending, next)
        try {
            synchronized(snapshotLock) {
                writeAtomically(active, next.name)
            }
        } catch (e: Exception) {
            move(next, pending)
            throw e
        }
        snapshots.listFiles()?.filter { it != next && SNAPSHOT_NAME.matches(it.name) }
            ?.forEach { it.deleteRecursively() }
    }

    internal fun currentSnapshot(): File? {
        val name = runCatching { active.readText().trim() }.getOrNull() ?: return null
        if (!SNAPSHOT_NAME.matches(name)) return null
        return File(snapshots, name).takeIf { usable(File(it, INDEX)) }
    }

    private fun fetch(resource: KijunResource, destination: File, previous: File?): FetchResult =
        synchronized(locks.computeIfAbsent(resource.path) { Any() }) {
            fetchLocked(resource, destination, previous)
        }

    private fun fetchLocked(resource: KijunResource, destination: File, previous: File?): FetchResult {
        val file = File(destination, resource.path)
        val etagFile = etagFile(destination, resource)
        val sourceRoot = listOfNotNull(destination, previous, root)
            .firstOrNull { usable(File(it, resource.path)) }
        val source = sourceRoot?.resolve(resource.path)
        val temp = File(file.parentFile, file.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            val etag = sourceRoot?.let { etagFile(it, resource) }?.takeIf { it.isFile }?.readText()
            conn = connect(resource.url).apply {
                connectTimeout = 8_000
                readTimeout = 20_000
                setRequestProperty("Accept-Encoding", "gzip")
                if (!etag.isNullOrEmpty()) setRequestProperty("If-None-Match", etag)
            }
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (source == null || !usable(source)) return FetchResult.RETRYABLE
                    if (source != file) {
                        file.parentFile?.mkdirs()
                        Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
                        install(temp, file, etagFile, etag)
                    }
                    FetchResult.OK
                }
                HttpURLConnection.HTTP_OK -> {
                    file.parentFile?.mkdirs()
                    val gzipped = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    val wire = CountingInputStream(conn.inputStream)
                    val decoded: InputStream = if (gzipped) GZIPInputStream(wire) else wire
                    val decodedLength = decoded.use { input ->
                        temp.outputStream().use { input.copyTo(it, IO_BUFFER_SIZE) }
                    }
                    val expected = conn.contentLengthLong
                    if (decodedLength == 0L || (expected >= 0L && wire.bytesRead != expected)) {
                        return FetchResult.RETRYABLE
                    }
                    install(temp, file, etagFile, conn.getHeaderField("ETag"))
                    FetchResult.OK
                }
                HttpURLConnection.HTTP_CLIENT_TIMEOUT, 429, in 500..599 -> {
                    logWarning("HTTP $code for ${resource.path} (retryable)", null)
                    FetchResult.RETRYABLE
                }
                else -> {
                    logWarning("HTTP $code for ${resource.path}", null)
                    FetchResult.PERMANENT
                }
            }
        } catch (e: Exception) {
            logWarning("Download failed: ${resource.path} (${e.javaClass.simpleName})", null)
            FetchResult.RETRYABLE
        } finally {
            conn?.disconnect()
            temp.delete()
        }
    }

    private fun install(temp: File, file: File, etagFile: File, etag: String?) {
        // Invalidate the old ETag before replacing the asset so an interruption can't reuse it.
        Files.deleteIfExists(etagFile.toPath())
        move(temp, file)
        if (!etag.isNullOrEmpty()) writeAtomically(etagFile, etag)
    }

    private fun writeAtomically(file: File, text: String) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".part")
        try {
            temp.writeText(text)
            move(temp, file)
        } finally {
            temp.delete()
        }
    }

    private fun etagFile(directory: File, resource: KijunResource) =
        File(directory, ".meta/${resource.path}.etag")

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) bytesRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) bytesRead += count
            return count
        }
    }

    companion object {
        private const val INDEX = "index.html"
        private const val COMPLETE_VERSION = "v3"
        private const val COMPLETE_MARKER = ".meta/complete.$COMPLETE_VERSION"
        private const val IO_BUFFER_SIZE = 64 * 1024
        private val DOCUMENTS = listOf(INDEX, "config.json", "release.json")
        private val SNAPSHOT_NAME = Regex("""offline-[0-9a-f-]+""")
        private val RETRY_BACKOFF_MS = longArrayOf(300L, 900L)

        private fun usable(file: File): Boolean = file.isFile && file.length() > 0

        private fun filesEqual(a: File, b: File): Boolean {
            if (a.length() != b.length()) return false
            val bufA = ByteArray(IO_BUFFER_SIZE)
            val bufB = ByteArray(IO_BUFFER_SIZE)
            a.inputStream().use { inA ->
                b.inputStream().use { inB ->
                    while (true) {
                        val nA = inA.read(bufA)
                        if (nA <= 0) return inB.read() == -1
                        var readB = 0
                        while (readB < nA) {
                            val n = inB.read(bufB, readB, nA - readB)
                            if (n <= 0) return false
                            readB += n
                        }
                        for (i in 0 until nA) {
                            if (bufA[i] != bufB[i]) return false
                        }
                    }
                }
            }
        }

        private fun move(source: File, destination: File) {
            Files.move(source.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}
