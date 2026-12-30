package dev.ashigaru

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** The Android APK offered by the latest GitHub release. */
data class ReleaseApk(val versionCode: Long, val versionName: String, val url: String, val size: Long)

/**
 * Reads the release JSON of the public GitHub repo: the rolling release "android-latest" carries
 * exactly one asset named ashigaru-<build number>.apk. Pure, so it is unit tested.
 */
fun parseLatestRelease(json: String): ReleaseApk? {
    return try {
        val root = JSONObject(json)
        val assets = root.optJSONArray("assets") ?: return null
        val name = Regex("""^ashigaru-(\d+)\.apk$""")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val m = name.find(a.optString("name")) ?: continue
            val code = m.groupValues[1].toLongOrNull() ?: continue
            val url = a.optString("browser_download_url")
            if (url.isBlank()) continue
            return ReleaseApk(code, "0.1.$code", url, a.optLong("size", -1))
        }
        null
    } catch (_: Exception) {
        null
    }
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Downloading(val release: ReleaseApk, val received: Long = 0, val total: Long = 0) : UpdateState
    data class Ready(val release: ReleaseApk, val file: File) : UpdateState
    /** Downloaded and kept; Android only needs the user to allow installing unknown apps. */
    data class PermissionNeeded(val release: ReleaseApk, val file: File) : UpdateState
    data class Installing(val release: ReleaseApk) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Automatic updates over the public GitHub release: checks once at start (and on demand), downloads
 * a newer APK into the app's cache, verifies that it has the same signing certificate as the
 * installed app, and hands it to Android's package installer. Android always asks the user once.
 */
object Updater {
    private const val API = "https://api.github.com/repos/VoidDeficit/Ashigaru/releases/latest"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state
    private var app: Context? = null
    private var currentCode = 1L

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        currentCode = try {
            app!!.packageManager.getPackageInfo(app!!.packageName, 0).longVersionCode
        } catch (_: Exception) {
            1L
        }
    }

    /** Looks at the latest release and downloads it when it is newer; already downloaded updates stay ready. */
    fun check(auto: Boolean = false) {
        val ctx = app ?: return
        val before = _state.value
        when (before) {
            is UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Installing -> return
            else -> {}
        }
        _state.value = UpdateState.Checking
        scope.launch {
            try {
                val body = get(API, 10_000, 10_000) ?: run {
                    _state.value = UpdateState.UpToDate // no release yet (404)
                    return@launch
                }
                val rel = parseLatestRelease(body)
                if (rel == null || rel.versionCode <= currentCode) {
                    _state.value = UpdateState.UpToDate
                    return@launch
                }
                val alreadyKnown = when (before) {
                    is UpdateState.Ready -> before.release to before.file
                    is UpdateState.PermissionNeeded -> before.release to before.file
                    else -> null
                }
                if (alreadyKnown != null && alreadyKnown.first.versionCode == rel.versionCode && alreadyKnown.second.exists()) {
                    _state.value = before
                    return@launch
                }
                val target = File(ctx.cacheDir, "update-${rel.versionCode}.apk")
                val tmp = File(ctx.cacheDir, "update-${rel.versionCode}.apk.part")
                // Already downloaded earlier (e.g. before Android asked for the install permission): keep it.
                if (target.exists() && verify(ctx, target)) {
                    _state.value = UpdateState.Ready(rel, target)
                    return@launch
                }
                _state.value = UpdateState.Downloading(rel)
                ctx.cacheDir.listFiles { f -> f.name.startsWith("update-") && f != target && f != tmp }?.forEach { it.delete() }
                download(rel, tmp)
                if (!verify(ctx, tmp)) {
                    tmp.delete()
                    _state.value = UpdateState.Failed("Das geladene Update passt nicht zur installierten App.")
                    return@launch
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                _state.value = UpdateState.Ready(rel, target)
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(e.message ?: "Update-Prüfung fehlgeschlagen.")
            }
        }
    }

    private fun get(url: String, connectMs: Int, readMs: Int): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Ashigaru-Android")
        }
        try {
            val code = conn.responseCode
            if (code == 404) return null
            if (code != 200) throw java.io.IOException("GitHub antwortet mit $code.")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun download(rel: ReleaseApk, tmp: File) {
        val conn = (URL(rel.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Ashigaru-Android")
        }
        try {
            if (conn.responseCode != 200) throw java.io.IOException("Download fehlgeschlagen (${conn.responseCode}).")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: rel.size
            var got = 0L
            var last = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (got - last > 512 * 1024) {
                            last = got
                            _state.value = UpdateState.Downloading(rel, got, total)
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Only an APK with the same signing certificate as the installed app may be offered. */
    private fun verify(ctx: Context, apk: File): Boolean {
        return try {
            val pm = ctx.packageManager
            val archive = pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES) ?: return false
            if (archive.longVersionCode <= currentCode) return false
            val self = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val a = archive.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray() ?: return false
            val b = self.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray() ?: return false
            MessageDigest.isEqual(a, b)
        } catch (_: Exception) {
            false
        }
    }

    /** Tries to hand the downloaded APK to Android; keeps it when the install permission is missing. */
    fun install(ctx: Context) {
        val (release, file) = when (val s = _state.value) {
            is UpdateState.Ready -> s.release to s.file
            is UpdateState.PermissionNeeded -> s.release to s.file
            else -> return
        }
        if (!file.exists()) {
            _state.value = UpdateState.Failed("Die geladene Datei fehlt. Bitte erneut nach einem Update suchen.")
            return
        }
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            // Keep the file and the state: after allowing it in the settings, returning continues the install.
            _state.value = UpdateState.PermissionNeeded(release, file)
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: Exception) {
                try {
                    ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                }
            }
            return
        }
        _state.value = UpdateState.Installing(release)
        scope.launch {
            try {
                val installer = ctx.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setSize(file.length())
                }
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    file.inputStream().use { input ->
                        session.openWrite("base.apk", 0, file.length()).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val callback = Intent(ctx, InstallReceiver::class.java).setAction(InstallReceiver.ACTION)
                    val pending = PendingIntent.getBroadcast(
                        ctx, 1, callback, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    session.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(e.message ?: "Installation konnte nicht gestartet werden.")
            }
        }
    }

    /** Called when the app comes back to the front: continue installing once the permission was granted. */
    fun onResume(ctx: Context) {
        val s = _state.value
        if (s is UpdateState.PermissionNeeded && s.file.exists() && ctx.packageManager.canRequestPackageInstalls()) {
            install(ctx)
        }
    }

    internal fun installed() {
        _state.value = UpdateState.UpToDate
    }

    internal fun installFailed(message: String?) {
        _state.value = UpdateState.Failed(message ?: "Installation abgebrochen.")
    }
}

/** Android reports the outcome of the package installation here. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirm)
                    } catch (_: Exception) {
                        Updater.installFailed("Bestätigung konnte nicht geöffnet werden.")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.installed()
            else -> Updater.installFailed(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Installation abgebrochen (Code $status).")
        }
    }

    companion object {
        const val ACTION = "dev.ashigaru.INSTALL_RESULT"
    }
}
