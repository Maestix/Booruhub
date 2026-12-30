package app.booruhub

import androidx.core.net.toUri

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** A release on GitHub with an APK attached. */
data class Release(val version: String, val apk: String, val size: Long, val notes: String, val page: String)

/** How the app treats a new release: fetch it, only say so, or not look. */
enum class UpdateMode(val key: String, val title: String) {
    Download("download", "Скачивать"),
    Notify("notify", "Только сообщать"),
    Off("off", "Не проверять");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Notify
    }
}

/**
 * Updates from the project's GitHub releases. Android installs only through
 * its own installer, with the person's tap; what this does is find the
 * release, fetch its APK, and make sure it is ours before offering it: the
 * same signing key as the app installed, and a newer version.
 */
object Updates {
    private const val REPO = "https://github.com/Maestix/Booruhub"
    private const val LATEST = "https://api.github.com/repos/Maestix/Booruhub/releases/latest"

    /**
     * The newest release, when it is newer than this build; null when this one
     * is current. GitHub's API lets an address ask 60 times an hour, which a
     * shared one (a VPN, a carrier) runs out of: then the release page's own
     * redirect names the version, and the APK is found by its usual name.
     */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        try {
            fromApi()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            fromPage() ?: throw e
        }
    }

    private fun fromPage(): Release? {
        val plain = Net.client.newBuilder().followRedirects(false).build()
        val tag = plain.newCall(Request.Builder().url("$REPO/releases/latest").build()).execute().use { resp ->
            resp.header("Location")?.substringAfterLast("/tag/", "")?.takeIf { it.isNotEmpty() }
        } ?: return null
        val version = tag.removePrefix("v")
        if (!newer(version, BuildConfig.VERSION_NAME)) return null
        return Release(version, "$REPO/releases/download/$tag/booruhub-$version.apk", size = 0, notes = "", page = "$REPO/releases/tag/$tag")
    }

    private fun fromApi(): Release? {
        val req = Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build()
        return Net.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiError("GitHub ответил ${resp.code}")
            val o = JSONObject(resp.body!!.string())
            val version = o.optString("tag_name").removePrefix("v")
            if (!newer(version, BuildConfig.VERSION_NAME)) return@use null
            val assets = o.optJSONArray("assets") ?: return@use null
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") } ?: return@use null
            Release(
                version = version,
                apk = apk.optString("browser_download_url"),
                size = apk.optLong("size"),
                notes = o.optString("body").substringBefore("\n---").trim(),
                page = o.optString("html_url"),
            )
        }
    }

    /** "0.5.10" is newer than "0.5.9": numbers compared one by one. */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    fun file(ctx: Context, r: Release) = File(File(ctx.cacheDir, "update"), "booruhub-${r.version}.apk")

    /** Fetches the release's APK (once: a finished file is kept) and checks it. */
    suspend fun download(ctx: Context, r: Release, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val out = file(ctx, r)
        if (out.exists() && (r.size <= 0 || out.length() == r.size) && check(ctx, out) == null) return@withContext out
        out.parentFile?.listFiles()?.forEach { it.delete() }
        out.parentFile?.mkdirs()
        val part = File(out.path + ".part")
        Net.client.newCall(Request.Builder().url(r.apk).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiError("GitHub ответил ${resp.code}")
            val body = resp.body!!
            val total = body.contentLength().takeIf { it > 0 } ?: r.size
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) progress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        check(ctx, part)?.let { part.delete(); throw ApiError(it) }
        if (!part.renameTo(out)) throw ApiError("Не удалось сохранить обновление")
        out
    }

    /** Why the APK must not be installed, or null when it is ours and newer. */
    private fun check(ctx: Context, apk: File): String? {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val theirs = pm.getPackageArchiveInfo(apk.path, flags) ?: return "Файл обновления повреждён"
        if (theirs.packageName != ctx.packageName) return "Это не BooruHub"
        val ours = pm.getPackageInfo(ctx.packageName, flags)
        if (theirs.longVersionCode <= ours.longVersionCode) return "В файле не более новая версия"
        if (signers(theirs) != signers(ours)) return "Обновление подписано чужим ключом — не устанавливаю"
        return null
    }

    private fun signers(p: PackageInfo): Set<String> {
        val info = p.signingInfo ?: return emptySet()
        val certs = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        return certs.orEmpty().map { c ->
            MessageDigest.getInstance("SHA-256").digest(c.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /** Whether Android lets this app hand APKs to the installer. */
    fun mayInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Android's own screen where the person allows this app to install. */
    fun askPermission(ctx: Context) {
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${ctx.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }
    }

    /** Opens Android's installer on the checked APK. */
    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}

/** The newest release as the app sees it. */
sealed interface UpdateState {
    val release: Release? get() = null

    data object Checking : UpdateState
    data class Found(override val release: Release) : UpdateState
    data class Downloading(override val release: Release, val progress: Float) : UpdateState
    data class Ready(override val release: Release, val file: java.io.File) : UpdateState
    data class Failed(override val release: Release, val error: String) : UpdateState
}
