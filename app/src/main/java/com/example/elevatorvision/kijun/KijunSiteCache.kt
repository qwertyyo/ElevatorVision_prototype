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
import kotlinx.coroutines.Job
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
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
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
        when (store.externalFontKind(url)) {
            ExternalFontKind.STYLESHEET ->
                return WebResourceResponse("text/css", "utf-8", ByteArrayInputStream(ByteArray(0)))
            ExternalFontKind.BINARY ->
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    404,
                    "Not Found",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
            null -> Unit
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

    fun externalFontKind(url: String): ExternalFontKind? = resources.externalFontKind(url)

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

    private enum class FastPathDocState {
        UNCHANGED,
        UPDATED_IN_PENDING
    }

    private enum class FastPathOutcome {
        UP_TO_DATE,
        CHANGED,
        FALLBACK,
        FAILED
    }

    private class BatchFailedException(val failed: KijunResource) : Exception("Failed to fetch ${failed.path}")

    private suspend fun updateSnapshot(
        manual: Boolean,
        onProgress: (KijunDownloadProgress) -> Unit
    ): Boolean {
        val previous = synchronized(snapshotLock) { currentSnapshot() }
        val documents = DOCUMENTS.map(resources::siteFile)

        // Zero-copy fast path: when an auto-sync finds a verified snapshot with the current
        // completeness marker, revalidate only the 3 top-level documents against `previous`
        // without copying unchanged 304 files into `pending/` or parsing the 10 MB index.html.
        var documentsReadyInPending = false
        if (!manual && previous != null && File(previous, COMPLETE_MARKER).isFile) {
            when (fastPathRevalidateDocuments(documents, previous)) {
                FastPathOutcome.UP_TO_DATE -> return true
                FastPathOutcome.FAILED -> return false
                FastPathOutcome.CHANGED -> documentsReadyInPending = true
                FastPathOutcome.FALLBACK -> Unit
            }
        }

        if (!documentsReadyInPending) {
            if (downloadBatch(documents, previous) == null) return false
        }

        val indexResources = resources.fromIndex(File(pending, INDEX).readText())
        if (!manual && previous != null &&
            documents.all { sameDocument(it.path, previous) } &&
            snapshotHasAllRequired(previous, indexResources)
        ) {
            writeAtomically(File(previous, COMPLETE_MARKER), COMPLETE_VERSION)
            pending.deleteRecursively()
            return true
        }

        val seen = documents.toMutableSet()
        val pendingResources = indexResources - seen
        var cssBatch = pendingResources.filterTo(mutableSetOf()) { it.path.endsWith(".css", ignoreCase = true) }
        val assetQueue = pendingResources.filterTo(mutableSetOf()) { !it.path.endsWith(".css", ignoreCase = true) }
        val tracker = ProgressTracker(
            initialCompleted = documents.size,
            initialTotal = documents.size + cssBatch.size + assetQueue.size,
            onProgress = onProgress
        )
        tracker.emitInitial()

        // Download stylesheets first so font/import dependencies are added to the total up front.
        while (cssBatch.isNotEmpty()) {
            val succeeded = downloadBatch(cssBatch, previous, tracker) ?: return false
            seen += cssBatch
            val discovered = succeeded
                .flatMapTo(mutableSetOf()) { sheet ->
                    resources.fromStylesheet(sheet, File(pending, sheet.path).readText())
                }
                .minus(seen)
                .minus(assetQueue)
            if (discovered.isNotEmpty()) {
                tracker.addTotal(discovered.size)
            }
            val nextCss = mutableSetOf<KijunResource>()
            for (item in discovered) {
                if (item.path.endsWith(".css", ignoreCase = true)) {
                    nextCss += item
                } else {
                    assetQueue += item
                }
            }
            cssBatch = nextCss
        }

        val assets = assetQueue - seen
        if (assets.isNotEmpty()) {
            if (downloadBatch(assets, previous, tracker) == null) return false
            seen += assets
        }

        check(seen.all { usable(File(pending, it.path)) })
        prunePending(seen.mapTo(mutableSetOf()) { it.path })
        writeAtomically(File(pending, COMPLETE_MARKER), COMPLETE_VERSION)
        publishSnapshot()
        cleanupLegacyRootFiles()
        tracker.finish()
        return true
    }

    private suspend fun fastPathRevalidateDocuments(
        documents: List<KijunResource>,
        previous: File
    ): FastPathOutcome {
        if (!documents.all { usable(File(previous, it.path)) }) {
            return FastPathOutcome.FALLBACK
        }
        val failed = AtomicReference<KijunResource?>(null)
        val states = try {
            coroutineScope {
                documents.map { doc ->
                    async {
                        ensureActive()
                        val state = revalidateDocumentWithRetry(doc, previous)
                        if (state == null) {
                            failed.compareAndSet(null, doc)
                            throw BatchFailedException(doc)
                        }
                        doc to state
                    }
                }.awaitAll()
            }
        } catch (e: BatchFailedException) {
            val first = failed.get() ?: e.failed
            logWarning("Fast-path check failed (${first.path})", null)
            return FastPathOutcome.FAILED
        }

        val allSameContent = states.all { (doc, state) ->
            state == FastPathDocState.UNCHANGED || sameDocument(doc.path, previous)
        }
        if (allSameContent) {
            // Propagate any fresh ETags received via 200 OK with identical bytes so future startups hit 304.
            for ((doc, state) in states) {
                if (state == FastPathDocState.UPDATED_IN_PENDING) {
                    val freshEtag = readValidEtag(etagFile(pending, doc))
                    if (freshEtag != null) {
                        writeAtomically(etagFile(previous, doc), freshEtag)
                    }
                }
            }
            if (pending.exists()) pending.deleteRecursively()
            return FastPathOutcome.UP_TO_DATE
        }

        // At least one document changed: copy the unchanged 304 documents locally into `pending/`.
        for ((doc, state) in states) {
            if (state == FastPathDocState.UNCHANGED) {
                copyFromSnapshotToPending(previous, doc)
            }
        }
        return FastPathOutcome.CHANGED
    }

    private suspend fun revalidateDocumentWithRetry(
        doc: KijunResource,
        previous: File
    ): FastPathDocState? {
        val attempts = retryBackoffMs.size + 1
        for (attempt in 0 until attempts) {
            currentCoroutineContext().ensureActive()
            val (result, state) = revalidateDocument(doc, previous)
            when (result) {
                FetchResult.OK -> return state
                FetchResult.PERMANENT -> return null
                FetchResult.RETRYABLE -> {
                    if (attempt < retryBackoffMs.size) {
                        delay(retryBackoffMs[attempt])
                    }
                }
            }
        }
        return null
    }

    private suspend fun revalidateDocument(
        doc: KijunResource,
        previous: File
    ): Pair<FetchResult, FastPathDocState?> {
        val job = currentCoroutineContext()[Job]
        val activeConn = AtomicReference<HttpURLConnection?>()
        val handle = job?.invokeOnCompletion { activeConn.getAndSet(null)?.disconnect() }
        return try {
            synchronized(locks.computeIfAbsent(doc.path) { Any() }) {
                revalidateDocumentLocked(doc, previous, activeConn) { job?.isCancelled == true }
            }
        } finally {
            handle?.dispose()
        }
    }

    private fun revalidateDocumentLocked(
        doc: KijunResource,
        previous: File,
        activeConn: AtomicReference<HttpURLConnection?>,
        isCancelled: () -> Boolean
    ): Pair<FetchResult, FastPathDocState?> {
        if (isCancelled()) throw CancellationException()
        val prevFile = File(previous, doc.path)
        if (!usable(prevFile)) return FetchResult.RETRYABLE to null
        val prevEtagFile = etagFile(previous, doc)
        val prevEtag = readValidEtag(prevEtagFile)
        val destFile = File(pending, doc.path)
        val destEtagFile = etagFile(pending, doc)
        val temp = File(destFile.parentFile, destFile.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection(doc.url, prevEtag)
            activeConn.set(conn)
            if (isCancelled()) throw CancellationException()
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    val freshEtag = sanitizeEtag(conn.getHeaderField("ETag"))
                    if (freshEtag != null && freshEtag != prevEtag) {
                        writeAtomically(prevEtagFile, freshEtag)
                    }
                    FetchResult.OK to FastPathDocState.UNCHANGED
                }
                HttpURLConnection.HTTP_OK -> {
                    destFile.parentFile?.mkdirs()
                    val downloaded = downloadResponseToTemp(conn, doc, temp, isCancelled)
                    if (downloaded != FetchResult.OK) return downloaded to null
                    install(temp, destFile, destEtagFile, sanitizeEtag(conn.getHeaderField("ETag")))
                    FetchResult.OK to FastPathDocState.UPDATED_IN_PENDING
                }
                HttpURLConnection.HTTP_CLIENT_TIMEOUT, 429, in 500..599 -> {
                    logWarning("HTTP $code for ${doc.path} (retryable)", null)
                    FetchResult.RETRYABLE to null
                }
                else -> {
                    logWarning("HTTP $code for ${doc.path}", null)
                    FetchResult.PERMANENT to null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCancelled()) throw CancellationException("Revalidation cancelled for ${doc.path}", e)
            logWarning("Revalidation failed: ${doc.path} (${e.javaClass.simpleName}: ${e.message})", e)
            FetchResult.RETRYABLE to null
        } finally {
            activeConn.compareAndSet(conn, null)
            conn?.disconnect()
            temp.delete()
        }
    }

    private fun copyFromSnapshotToPending(previous: File, resource: KijunResource) {
        synchronized(locks.computeIfAbsent(resource.path) { Any() }) {
            val source = File(previous, resource.path)
            val dest = File(pending, resource.path)
            val temp = File(dest.parentFile, dest.name + ".part")
            try {
                dest.parentFile?.mkdirs()
                Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
                install(temp, dest, etagFile(pending, resource), readValidEtag(etagFile(previous, resource)))
            } finally {
                temp.delete()
            }
        }
    }

    private fun snapshotHasAllRequired(snapshot: File, indexResources: Set<KijunResource>): Boolean =
        runCatching {
            val checked = mutableSetOf<KijunResource>()
            var batch = indexResources.toMutableSet()
            while (batch.isNotEmpty()) {
                if (!batch.all { usable(File(snapshot, it.path)) }) return@runCatching false
                checked += batch
                batch = batch
                    .filter { it.path.endsWith(".css", ignoreCase = true) }
                    .flatMapTo(mutableSetOf()) { sheet ->
                        resources.fromStylesheet(sheet, File(snapshot, sheet.path).readText())
                    }
                    .filterTo(mutableSetOf()) { it !in checked }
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
        tracker: ProgressTracker? = null
    ): Set<KijunResource>? {
        val failed = AtomicReference<KijunResource?>(null)
        return try {
            coroutineScope {
                val permits = Semaphore(8)
                batch.map { resource ->
                    async {
                        permits.withPermit {
                            ensureActive()
                            val ok = fetchWithRetry(resource, pending, previous)
                            if (!ok) {
                                failed.compareAndSet(null, resource)
                                throw BatchFailedException(resource)
                            }
                            tracker?.onItemCompleted()
                            resource
                        }
                    }
                }.awaitAll().toSet()
            }
        } catch (e: BatchFailedException) {
            val first = failed.get() ?: e.failed
            logWarning(
                "Required resource failed (${first.path}); aborting batch of ${batch.size}",
                null
            )
            null
        }
    }

    private suspend fun fetchWithRetry(
        resource: KijunResource,
        destination: File,
        previous: File?
    ): Boolean {
        val job = currentCoroutineContext()[Job]
        val attempts = retryBackoffMs.size + 1
        for (attempt in 0 until attempts) {
            currentCoroutineContext().ensureActive()
            val activeConn = AtomicReference<HttpURLConnection?>()
            val handle = job?.invokeOnCompletion { activeConn.getAndSet(null)?.disconnect() }
            val result = try {
                fetch(resource, destination, previous, activeConn) { job?.isCancelled == true }
            } finally {
                handle?.dispose()
            }
            when (result) {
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

    /** Removes stale files and old metadata from `pending/` so failed prior syncs never leak. */
    private fun prunePending(expectedPaths: Set<String>) {
        if (!pending.isDirectory) return
        val metaDir = File(pending, ".meta")
        pending.walkBottomUp().forEach { entry ->
            if (entry == pending) return@forEach
            if (entry.isDirectory) {
                if (entry.list().isNullOrEmpty()) {
                    entry.delete()
                }
                return@forEach
            }
            val rel = entry.relativeTo(pending).invariantSeparatorsPath
            val keep = if (entry.toPath().startsWith(metaDir.toPath())) {
                val metaRel = entry.relativeTo(metaDir).invariantSeparatorsPath
                metaRel.endsWith(".etag") && metaRel.removeSuffix(".etag") in expectedPaths
            } else {
                rel in expectedPaths
            }
            if (!keep) {
                entry.delete()
            }
        }
    }

    /** Deletes legacy online-fallback files directly under `root/` once a snapshot is active. */
    private fun cleanupLegacyRootFiles() {
        root.listFiles()?.forEach { child ->
            if (child != snapshots) {
                runCatching { child.deleteRecursively() }
            }
        }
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
            runCatching { move(next, pending) }.onFailure { rollbackError -> e.addSuppressed(rollbackError) }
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

    private fun fetch(
        resource: KijunResource,
        destination: File,
        previous: File?,
        activeConn: AtomicReference<HttpURLConnection?>? = null,
        isCancelled: () -> Boolean = { false }
    ): FetchResult =
        synchronized(locks.computeIfAbsent(resource.path) { Any() }) {
            fetchLocked(resource, destination, previous, activeConn, isCancelled)
        }

    private fun fetchLocked(
        resource: KijunResource,
        destination: File,
        previous: File?,
        activeConn: AtomicReference<HttpURLConnection?>?,
        isCancelled: () -> Boolean
    ): FetchResult {
        if (isCancelled()) throw CancellationException()
        val file = File(destination, resource.path)
        val etagFile = etagFile(destination, resource)
        val sourceRoot = listOfNotNull(destination, previous, root)
            .firstOrNull { usable(File(it, resource.path)) }
        val source = sourceRoot?.resolve(resource.path)
        val temp = File(file.parentFile, file.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            val etag = sourceRoot?.let { readValidEtag(etagFile(it, resource)) }
            conn = openConnection(resource.url, etag)
            activeConn?.set(conn)
            if (isCancelled()) throw CancellationException()
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (source == null || !usable(source)) return FetchResult.RETRYABLE
                    val freshEtag = sanitizeEtag(conn.getHeaderField("ETag")) ?: etag
                    if (source != file) {
                        file.parentFile?.mkdirs()
                        Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
                        install(temp, file, etagFile, freshEtag)
                    } else if (freshEtag != null && freshEtag != etag) {
                        writeAtomically(etagFile, freshEtag)
                    }
                    FetchResult.OK
                }
                HttpURLConnection.HTTP_OK -> {
                    file.parentFile?.mkdirs()
                    val downloaded = downloadResponseToTemp(conn, resource, temp, isCancelled)
                    if (downloaded != FetchResult.OK) return downloaded
                    install(temp, file, etagFile, sanitizeEtag(conn.getHeaderField("ETag")))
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCancelled()) throw CancellationException("Download cancelled for ${resource.path}", e)
            logWarning("Download failed: ${resource.path} (${e.javaClass.simpleName}: ${e.message})", e)
            FetchResult.RETRYABLE
        } finally {
            activeConn?.compareAndSet(conn, null)
            conn?.disconnect()
            temp.delete()
        }
    }

    private fun openConnection(url: URI, etag: String?): HttpURLConnection =
        connect(url).apply {
            connectTimeout = 8_000
            readTimeout = 20_000
            setRequestProperty("Accept-Encoding", "gzip")
            if (!etag.isNullOrEmpty()) setRequestProperty("If-None-Match", etag)
        }

    private fun downloadResponseToTemp(
        conn: HttpURLConnection,
        resource: KijunResource,
        temp: File,
        isCancelled: () -> Boolean
    ): FetchResult {
        val encoding = conn.contentEncoding?.trim()?.lowercase()
        val wire = CountingInputStream(conn.inputStream)
        val decodedLength = when {
            encoding == "gzip" || encoding == "x-gzip" -> {
                wire.use { raw ->
                    GZIPInputStream(raw, IO_BUFFER_SIZE).use { gzip ->
                        val length = copyToFile(gzip, temp, isCancelled)
                        // Confirm EOF on the underlying wire stream (draining final chunked terminator
                        // and rejecting corrupt trailing bytes) before closing the wrapper.
                        if (raw.read() != -1) {
                            logWarning("Unexpected trailing bytes after gzip stream for ${resource.path}", null)
                            return FetchResult.RETRYABLE
                        }
                        length
                    }
                }
            }
            encoding.isNullOrEmpty() || encoding == "identity" -> {
                wire.use { raw -> copyToFile(raw, temp, isCancelled) }
            }
            else -> {
                runCatching { wire.close() }
                logWarning("Unsupported Content-Encoding '$encoding' for ${resource.path}", null)
                return FetchResult.RETRYABLE
            }
        }
        val expected = conn.contentLengthLong
        if (decodedLength == 0L || (expected >= 0L && wire.bytesRead != expected)) {
            return FetchResult.RETRYABLE
        }
        return FetchResult.OK
    }

    private fun copyToFile(input: InputStream, dest: File, isCancelled: () -> Boolean): Long {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var total = 0L
        dest.outputStream().use { out ->
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw CancellationException()
                }
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) {
                    out.write(buffer, 0, count)
                    total += count
                }
            }
        }
        return total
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

    private fun readValidEtag(file: File): String? {
        if (!file.isFile) return null
        val raw = runCatching { file.readText() }.getOrNull()
        val valid = sanitizeEtag(raw)
        if (valid == null) {
            runCatching { Files.deleteIfExists(file.toPath()) }
        }
        return valid
    }

    private fun etagFile(directory: File, resource: KijunResource) =
        File(directory, ".meta/${resource.path}.etag")

    private class ProgressTracker(
        initialCompleted: Int,
        initialTotal: Int,
        private val onProgress: (KijunDownloadProgress) -> Unit
    ) {
        private val lock = Any()
        private var completed = initialCompleted
        private var total = initialTotal

        fun emitInitial() = synchronized(lock) {
            onProgress(KijunDownloadProgress(completed, total))
        }

        fun onItemCompleted() = synchronized(lock) {
            completed++
            if (completed > total) total = completed
            onProgress(KijunDownloadProgress(completed, total))
        }

        fun addTotal(delta: Int) = synchronized(lock) {
            if (delta <= 0) return@synchronized
            total += delta
            onProgress(KijunDownloadProgress(completed, total))
        }

        fun finish() = synchronized(lock) {
            completed = total
            onProgress(KijunDownloadProgress(completed, total))
        }
    }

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

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) bytesRead += skipped
            return skipped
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

        private fun sanitizeEtag(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.length > 512) return null
            return trimmed.takeIf { value -> value.all { it in ' '..'~' } }
        }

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
            try {
                Files.move(source.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), destination.toPath(), REPLACE_EXISTING)
            }
        }
    }
}
