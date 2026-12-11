package com.example.elevatorvision.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Log
import com.example.elevatorvision.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

internal data class AppRelease(
    val versionCode: Long,
    val size: Long,
    val sha256: String,
    val notes: String
)

internal class GitHubAppUpdate(private val context: Context) {
    suspend fun check(): AppRelease? = withContext(Dispatchers.IO) {
        val connection = open("ElevatorVision_update.json")
        val bytes = ByteArrayOutputStream()
        try {
            connection.inputStream.use { input ->
                val buffer = ByteArray(4096)
                var count = input.read(buffer)
                while (count != -1) {
                    if (bytes.size() + count > 8192) throw IOException("Oversized update manifest")
                    bytes.write(buffer, 0, count)
                    count = input.read(buffer)
                }
            }
        } finally {
            connection.disconnect()
        }

        val json = JSONObject(bytes.toString("UTF-8"))
        val version = json.getLong("versionCode")
        val size = json.getLong("size")
        val hash = json.getString("sha256")
        require(json.getString("applicationId") == context.packageName)
        require(version in 1..Int.MAX_VALUE.toLong() && size in 1..MAX_APK_SIZE && SHA_256.matches(hash))
        val notes = if (json.isNull("notes")) "" else json.optString("notes").take(300)
        if (version <= BuildConfig.VERSION_CODE) null
        else AppRelease(version, size, hash, notes)
    }

    suspend fun install(release: AppRelease, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val apk = File.createTempFile("app-update-", ".apk", context.cacheDir)
        try {
            download(release, apk, onProgress)
            verifyPackage(release, apk)
            stage(apk)
        } finally {
            apk.delete()
        }
    }

    private suspend fun download(release: AppRelease, apk: File, onProgress: (Float) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = open("ElevatorVision_v2.2.apk")
        var received = 0L
        var percent = -1
        try {
            val advertisedSize = connection.contentLengthLong
            if (advertisedSize >= 0 && advertisedSize != release.size) throw IOException("APK size changed")
            connection.inputStream.use { input ->
                apk.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        received += count
                        if (received > release.size) throw IOException("APK exceeds declared size")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val nextPercent = (received * 100 / release.size).toInt()
                        if (nextPercent != percent) {
                            percent = nextPercent
                            withContext(Dispatchers.Main.immediate) { onProgress(percent / 100f) }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        require(received == release.size && hash == release.sha256) { "APK checksum mismatch" }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(release: AppRelease, apk: File) {
        val pm = context.packageManager
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flag)
        val newer = requireNotNull(pm.getPackageArchiveInfo(apk.path, flag)) { "Unreadable APK" }
        fun version(pkg: PackageInfo) =
            if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
        fun certificates(pkg: PackageInfo): Set<Signature> =
            if (Build.VERSION.SDK_INT >= 28) pkg.signingInfo?.apkContentsSigners.orEmpty().toSet()
            else pkg.signatures.orEmpty().toSet()

        require(newer.packageName == context.packageName &&
            version(newer) == release.versionCode && version(newer) > version(installed)) { "APK identity mismatch" }
        val current = certificates(installed)
        require(current.isNotEmpty() && current == certificates(newer)) { "APK certificate mismatch" }
    }

    private suspend fun stage(apk: File) {
        context.packageManager.let { check(it.canRequestPackageInstalls()) }
        val installer = context.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        })
        var committed = false
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { input -> input.copyTo(output) }
                    session.fsync(output)
                }
                currentCoroutineContext().ensureActive()
                val intent = Intent(context, UpdateInstallReceiver::class.java).setAction(INSTALL_STATUS)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val receiver = PendingIntent.getBroadcast(context, id, intent, flags)
                session.commit(receiver.intentSender)
                committed = true
            }
        } finally {
            if (!committed) runCatching { installer.abandonSession(id) }
        }
    }

    private fun open(name: String): HttpURLConnection {
        var address = URI.create("$RELEASE_URL/$name")
        repeat(6) {
            if (address.scheme != "https" || address.host !in DOWNLOAD_HOSTS ||
                address.userInfo != null || address.port !in listOf(-1, 443)) {
                throw IOException("Unexpected GitHub download host")
            }
            val connection = (address.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 20000
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Accept-Encoding", "identity")
            }
            var keepConnection = false
            try {
                val status = connection.responseCode
                if (status == HttpURLConnection.HTTP_OK) {
                    keepConnection = true
                    return connection
                }
                val location = connection.getHeaderField("Location")
                if (status !in REDIRECTS || location == null) throw IOException("GitHub returned HTTP $status")
                address = address.resolve(location)
            } finally {
                if (!keepConnection) connection.disconnect()
            }
        }
        throw IOException("Too many GitHub redirects")
    }

    private companion object {
        const val RELEASE_URL = "https://github.com/qwertyyo/ElevatorVision_prototype/releases/download/v2.2"
        const val MAX_APK_SIZE = 150L * 1024 * 1024
        val SHA_256 = Regex("[0-9a-f]{64}")
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        val DOWNLOAD_HOSTS = setOf(
            "github.com", "release-assets.githubusercontent.com",
            "objects.githubusercontent.com", "github-releases.githubusercontent.com"
        )
    }
}

private const val INSTALL_STATUS = "com.example.elevatorvision.UPDATE_INSTALL_STATUS"

internal data class InstallOutcome(val status: Int, val confirmation: Intent?)

internal val updateInstallOutcome = MutableStateFlow<InstallOutcome?>(null)

class UpdateInstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirmation = if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) null
        else if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        Log.i("AppUpdate", "Package installer status: $status")
        updateInstallOutcome.value = InstallOutcome(status, confirmation)
    }
}
