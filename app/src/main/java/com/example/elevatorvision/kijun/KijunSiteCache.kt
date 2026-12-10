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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Keeps a complete offline copy and caches resources opened online separately. */
class KijunSiteCache(context: Context) {
    private val appContext = context.applicationContext
    val baseUrl: String = appContext.getString(R.string.kijun_base_url).trimEnd('/') + "/"
    private val resources = KijunResources(URI(baseUrl))
    private val root = File(appContext.filesDir, "kijun_site")
    private val snapshots = File(root, ".snapshots")
    private val pending = File(snapshots, "pending")
    private val active = File(snapshots, "active")

    fun hasIndex(): Boolean = synchronized(snapshotLock) {
        currentSnapshot() != null || usable(File(root, INDEX))
    }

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
        val resource = resources.request(request.url.toString()) ?: return null
        val onlineFile = File(root, resource.path)
        if (isOnline() && fetch(resource, root, null)) return response(onlineFile)
        return synchronized(snapshotLock) {
            val offlineFile = currentSnapshot()?.resolve(resource.path)
            when {
                offlineFile != null && usable(offlineFile) -> response(offlineFile)
                usable(onlineFile) -> response(onlineFile)
                else -> null
            }
        }
    }

    /** Startup refreshes on unmetered connections. An explicit refresh can use mobile data too. */
    suspend fun prefetchAll(manual: Boolean): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            if (!isOnline() || (!manual && !canAutoUpdate())) return@withLock false
            try {
                updateSnapshot(manual)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Offline update failed", e)
                false
            }
        }
    }

    private suspend fun updateSnapshot(manual: Boolean): Boolean {
        val previous = synchronized(snapshotLock) { currentSnapshot() }
        val documents = DOCUMENTS.map(resources::siteFile)
        if (!downloadBatch(documents, previous)) return false
        if (!manual && previous != null && documents.all { sameDocument(it.path, previous) }) return true

        val expected = documents.toMutableSet()
        var batch = resources.fromIndex(File(pending, INDEX).readText()) - expected
        while (batch.isNotEmpty()) {
            if (!downloadBatch(batch, previous)) return false
            expected += batch
            batch = batch.filter { it.path.endsWith(".css", ignoreCase = true) }
                .flatMapTo(mutableSetOf()) { resources.fromStylesheet(it, File(pending, it.path).readText()) }
                .minus(expected)
        }

        check(expected.all { usable(File(pending, it.path)) })
        publishSnapshot()
        return true
    }

    private fun sameDocument(path: String, previous: File): Boolean {
        val old = File(previous, path)
        val new = File(pending, path)
        return usable(old) && old.length() == new.length() && old.readBytes().contentEquals(new.readBytes())
    }

    private suspend fun downloadBatch(batch: Collection<KijunResource>, previous: File?): Boolean = coroutineScope {
        val permits = Semaphore(8)
        batch.map { resource ->
            async {
                permits.withPermit {
                    ensureActive()
                    fetch(resource, pending, previous)
                }
            }
        }.awaitAll().all { it }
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

    private fun currentSnapshot(): File? {
        val name = runCatching { active.readText().trim() }.getOrNull() ?: return null
        if (!SNAPSHOT_NAME.matches(name)) return null
        return File(snapshots, name).takeIf { usable(File(it, INDEX)) }
    }

    private fun fetch(resource: KijunResource, destination: File, previous: File?): Boolean =
        synchronized(locks.computeIfAbsent(resource.path) { Any() }) {
            fetchLocked(resource, destination, previous)
        }

    private fun fetchLocked(resource: KijunResource, destination: File, previous: File?): Boolean {
        val file = File(destination, resource.path)
        val etagFile = etagFile(destination, resource)
        val sourceRoot = listOfNotNull(destination, previous, root)
            .firstOrNull { usable(File(it, resource.path)) }
        val source = sourceRoot?.resolve(resource.path)
        val temp = File(file.parentFile, file.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            val etag = sourceRoot?.let { etagFile(it, resource) }?.takeIf { it.isFile }?.readText()
            conn = (resource.url.toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 15_000
                setRequestProperty("Accept-Encoding", "identity")
                if (!etag.isNullOrEmpty()) setRequestProperty("If-None-Match", etag)
            }
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (source == null || !usable(source)) return false
                    if (source != file) {
                        file.parentFile?.mkdirs()
                        Files.copy(source.toPath(), temp.toPath(), REPLACE_EXISTING)
                        install(temp, file, etagFile, etag)
                    }
                    true
                }
                HttpURLConnection.HTTP_OK -> {
                    file.parentFile?.mkdirs()
                    val length = conn.inputStream.use { input -> temp.outputStream().use { input.copyTo(it) } }
                    val expected = conn.contentLengthLong
                    if (length == 0L || (expected >= 0L && length != expected)) return false
                    install(temp, file, etagFile, conn.getHeaderField("ETag"))
                    true
                }
                else -> {
                    Log.w(TAG, "HTTP ${conn.responseCode} for ${resource.path}")
                    false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Download failed: ${resource.path} (${e.javaClass.simpleName})")
            false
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

    private fun response(file: File): WebResourceResponse {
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
        return WebResourceResponse(mime, encoding, file.inputStream()).apply {
            if (file.extension.lowercase() in FONT_TYPES) {
                responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
            }
        }
    }

    companion object {
        private const val TAG = "KijunSiteCache"
        private const val INDEX = "index.html"
        private val DOCUMENTS = listOf(INDEX, "config.json", "release.json")
        private val FONT_TYPES = setOf("woff", "woff2", "ttf", "otf")
        private val SNAPSHOT_NAME = Regex("""offline-[0-9a-f-]+""")
        private val snapshotLock = Any()
        private val refreshMutex = Mutex()
        private val locks = ConcurrentHashMap<String, Any>()

        private fun usable(file: File): Boolean = file.isFile && file.length() > 0

        private fun move(source: File, destination: File) {
            Files.move(source.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}
