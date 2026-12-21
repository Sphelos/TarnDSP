package me.timschneeberger.rootlessjamesdsp.flavor

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Result
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.storage.Cache
import me.timschneeberger.rootlessjamesdsp.view.ProgressDialog
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Self-contained GitHub Releases auto-updater for rootless builds.
 *
 * Points at [BuildConfig.GITHUB_UPDATE_REPO] ("owner/repo"). When blank,
 * passive startup checks stay silent and manual checks explain how to link it.
 */
class UpdateManager(val context: Context) {

    data class GitHubRelease(
        val tagName: String,
        val versionName: String,
        val versionHashCode: Int,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkDownloadUrl: String?,
        val apkFileName: String?,
        val apkSha256: String? = null,
        val isCritical: Boolean = false,
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    @Volatile
    private var latestRelease: GitHubRelease? = null

    @Volatile
    private var lastFetchedRelease: GitHubRelease? = null

    fun isConfigured(): Boolean = BuildConfig.GITHUB_UPDATE_REPO.isNotBlank()

    fun isCriticalUpdate(): Boolean = latestRelease?.isCritical == true

    fun getUpdateVersionInfo(): Pair<String, Int>? {
        return latestRelease?.let { Pair(it.versionName, it.versionHashCode) }
    }

    suspend fun isUpdateAvailable(): Flow<Result<Boolean>> = flow {
        val repo = BuildConfig.GITHUB_UPDATE_REPO.trim()
        if (repo.isBlank()) {
            latestRelease = null
            emit(Result.Success(false))
            return@flow
        }
        try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "${context.packageName}/${BuildConfig.VERSION_NAME}")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    emit(Result.Error(IOException("GitHub API HTTP ${resp.code}")))
                    return@flow
                }
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                    latestRelease = null
                    emit(Result.Success(false))
                    return@flow
                }

                val tag = json.optString("tag_name", "").trim()
                val title = json.optString("name", "").trim()
                val cleanVersion = tag.removePrefix("v").removePrefix("V").trim()
                val defaultHtmlUrl = "https://github.com/$repo/releases/latest"
                val rawHtmlUrl = json.optString("html_url", defaultHtmlUrl).trim()
                val htmlUrl = if (isAllowedHttpsUrl(rawHtmlUrl)) rawHtmlUrl else defaultHtmlUrl
                val notes = json.optString("body", "").trim()
                val combined = "$title\n$notes"
                val isCritical = combined.contains("[CRITICAL]", ignoreCase = true) ||
                    combined.contains("[SECURITY]", ignoreCase = true)

                val isFieldTest = context.packageName.endsWith(".test") || context.packageName.endsWith(".turbo")
                val supportedAbis = Build.SUPPORTED_ABIS.toList()
                val assets = json.optJSONArray("assets")
                var bestUrl: String? = null
                var bestName: String? = null
                var bestSha256: String? = null
                var bestScore = -1

                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        val url = a.optString("browser_download_url", "").trim()
                        if (!name.endsWith(".apk", ignoreCase = true) || !isAllowedHttpsUrl(url)) continue
                        val rawDigest = a.optString("digest", "").trim()
                        val sha256 = if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
                            rawDigest.substringAfter(":").trim().lowercase(Locale.ROOT)
                                .takeIf { it.matches(SHA256_HEX_RE) }
                        } else {
                            null
                        }
                        val lower = name.lowercase(Locale.ROOT)
                        val matchesFlavor = if (isFieldTest) lower.contains("fieldtest") else !lower.contains("fieldtest")
                        val abiMatch = supportedAbis.any { abi -> lower.contains(abi.lowercase(Locale.ROOT)) }
                        val universal = !lower.contains("arm64") && !lower.contains("armeabi") && !lower.contains("x86")
                        val score = (if (matchesFlavor) 10 else 0) + (if (abiMatch) 5 else if (universal) 2 else 0)
                        if (score > bestScore) {
                            bestScore = score
                            bestUrl = url
                            bestName = name
                            bestSha256 = sha256
                        }
                    }
                }

                val parsed = GitHubRelease(
                    tagName = tag,
                    versionName = cleanVersion,
                    versionHashCode = cleanVersion.hashCode(),
                    releaseNotes = notes,
                    htmlUrl = htmlUrl,
                    apkDownloadUrl = bestUrl,
                    apkFileName = bestName,
                    apkSha256 = bestSha256,
                    isCritical = isCritical,
                )
                lastFetchedRelease = parsed

                val newer = isVersionNewer(cleanVersion, BuildConfig.VERSION_NAME)
                if (newer) {
                    latestRelease = parsed
                    emit(Result.Success(true))
                } else {
                    latestRelease = null
                    emit(Result.Success(false))
                }
            }
        } catch (ex: Exception) {
            Timber.w(ex, "GitHub update check failed")
            emit(Result.Error(ex))
        }
    }.flowOn(Dispatchers.IO)

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun isUiContextAlive(uiContext: Context): Boolean {
        val activity = uiContext.findActivity() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    fun installUpdate(uiContext: Context) {
        val release = latestRelease
        if (release == null) {
            uiContext.toast(uiContext.getString(R.string.self_update_no_updates))
            return
        }
        if (!isUiContextAlive(uiContext)) return

        val notesPreview = formatShortChangelog(release.releaseNotes, release.tagName)

        val builder = MaterialAlertDialogBuilder(uiContext)
            .setTitle(
                if (release.isCritical) {
                    uiContext.getString(R.string.self_update_critical_notice, release.versionName)
                } else {
                    uiContext.getString(R.string.self_update_notice, release.versionName)
                }
            )
            .setMessage(notesPreview)
            .setNeutralButton(R.string.self_update_open_github) { _, _ ->
                openReleaseInBrowser(uiContext, release.htmlUrl)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (!release.apkDownloadUrl.isNullOrBlank()) {
            builder.setPositiveButton(R.string.self_update_download_install) { _, _ ->
                downloadAndLaunchInstaller(uiContext, release)
            }
        } else {
            builder.setPositiveButton(R.string.self_update_open_github) { _, _ ->
                openReleaseInBrowser(uiContext, release.htmlUrl)
            }
        }
        builder.show()
    }

    fun showChangelogDialog(uiContext: Context) {
        if (!isConfigured()) {
            uiContext.toast(uiContext.getString(R.string.self_update_repo_not_configured))
            return
        }
        val cached = lastFetchedRelease
        if (cached != null) {
            presentChangelogDialog(uiContext, cached)
            return
        }
        uiContext.toast(uiContext.getString(R.string.self_update_loading_changelog), false)
        CoroutineScope(Dispatchers.IO).launch {
            var errorMsg: String? = null
            isUpdateAvailable().collect { res ->
                if (res is Result.Error) {
                    errorMsg = res.exception?.localizedMessage
                }
            }
            withContext(Dispatchers.Main) {
                if (!isUiContextAlive(uiContext)) return@withContext
                val rel = lastFetchedRelease
                if (rel != null) {
                    presentChangelogDialog(uiContext, rel)
                } else {
                    uiContext.toast(
                        uiContext.getString(
                            R.string.self_update_check_failed,
                            errorMsg ?: uiContext.getString(R.string.unknown_error)
                        )
                    )
                }
            }
        }
    }

    private fun presentChangelogDialog(uiContext: Context, release: GitHubRelease) {
        if (!isUiContextAlive(uiContext)) return
        val isNewer = isVersionNewer(release.versionName, BuildConfig.VERSION_NAME)
        val statusLine = if (isNewer) {
            "Latest: v${release.versionName} (installed: v${BuildConfig.VERSION_NAME})\n\n"
        } else {
            "Installed: v${BuildConfig.VERSION_NAME} (up to date)\n\n"
        }
        val builder = MaterialAlertDialogBuilder(uiContext)
            .setTitle(uiContext.getString(R.string.self_update_changelog_title, release.tagName))
            .setMessage(statusLine + formatShortChangelog(release.releaseNotes, release.tagName))
            .setNeutralButton(R.string.self_update_open_github) { _, _ ->
                openReleaseInBrowser(uiContext, release.htmlUrl)
            }
            .setNegativeButton(android.R.string.ok, null)

        if (isNewer && !release.apkDownloadUrl.isNullOrBlank()) {
            builder.setPositiveButton(R.string.self_update_download_install) { _, _ ->
                downloadAndLaunchInstaller(uiContext, release)
            }
        }
        builder.show()
    }

    private fun formatShortChangelog(rawNotes: String, tagName: String): String {
        if (rawNotes.isBlank()) {
            return context.getString(R.string.self_update_github_default_notes, tagName)
        }
        // Prefer an explicit dedicated in-app block if provided, otherwise use the top section before "---"
        val dedicated = Regex("(?s)<!--\\s*IN_APP_CHANGELOG_START\\s*-->(.*?)<!--\\s*IN_APP_CHANGELOG_END\\s*-->")
            .find(rawNotes)?.groupValues?.getOrNull(1)?.trim()
        val sourceSection = dedicated ?: rawNotes.substringBefore("\n---").trim()

        val cleanedLines = sourceSection
            .lines()
            .map { it.trim() }
            .filter {
                it.isNotBlank() &&
                    !it.startsWith("#") &&
                    !it.startsWith("---") &&
                    !it.startsWith("<!--")
            }
            .map { line ->
                line
                    .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
                    .replace(Regex("(?<!\\*)\\*([^*]+)\\*(?!\\*)"), "$1")
                    .replace("`", "")
                    .replace(Regex("\\[([^]]+)]\\([^)]+\\)"), "$1")
                    .replace(Regex("^[-*]\\s+"), "• ")
            }
            .take(8)
        val joined = cleanedLines.joinToString("\n").trim()
        if (joined.length <= 900) return joined
        val clipped = joined.take(897)
        val lastBreak = maxOf(clipped.lastIndexOf('\n'), clipped.lastIndexOf(' '))
        return (if (lastBreak > 500) clipped.take(lastBreak) else clipped).trimEnd() + "…"
    }

    private fun downloadAndLaunchInstaller(uiContext: Context, release: GitHubRelease) {
        val downloadUrl = release.apkDownloadUrl ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !uiContext.packageManager.canRequestPackageInstalls()
        ) {
            MaterialAlertDialogBuilder(uiContext)
                .setTitle(R.string.self_update_permission_title)
                .setMessage(R.string.self_update_permission_message)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    try {
                        uiContext.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${uiContext.packageName}")
                            )
                        )
                    } catch (_: Exception) {
                        openReleaseInBrowser(uiContext, release.htmlUrl)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val fileName = (release.apkFileName ?: "update-${release.versionName}.apk")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")

        var job: Job? = null
        val activeCall = AtomicReference<Call?>(null)
        val userCancelled = AtomicBoolean(false)
        val dialog = ProgressDialog(uiContext) {
            userCancelled.set(true)
            activeCall.getAndSet(null)?.cancel()
            job?.cancel()
        }.apply {
            isIndeterminate = true
            title = uiContext.getString(R.string.self_update_state_downloading)
        }

        job = CoroutineScope(Dispatchers.IO).launch {
            val targetFile = Cache.getReleaseFile(context, fileName)
            var installReady = false
            try {
                if (!isAllowedHttpsUrl(downloadUrl)) {
                    throw SecurityException("Blocked untrusted update URL")
                }

                var currentUrl = downloadUrl
                var redirects = 0
                val md = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L

                while (true) {
                    ensureActive()
                    val req = Request.Builder()
                        .url(currentUrl)
                        .header("User-Agent", "${context.packageName}/${BuildConfig.VERSION_NAME}")
                        .build()

                    val call = http.newCall(req)
                    activeCall.set(call)
                    if (!isActive || userCancelled.get()) {
                        call.cancel()
                        throw CancellationException("Download cancelled")
                    }

                    var nextRedirectUrl: String? = null
                    call.execute().use { resp ->
                        if (resp.code in REDIRECT_CODES) {
                            if (redirects >= MAX_REDIRECTS) {
                                throw IOException("Too many redirects while downloading update")
                            }
                            val location = resp.header("Location")?.trim()
                                ?: throw IOException("Redirect missing Location header")
                            val resolved = resp.request.url.resolve(location)?.toString()
                                ?: throw SecurityException("Invalid redirect URL")
                            if (!isAllowedHttpsUrl(resolved)) {
                                throw SecurityException("Blocked untrusted update redirect host")
                            }
                            redirects++
                            nextRedirectUrl = resolved
                            return@use
                        }
                        if (!resp.isSuccessful) throw IOException("Download failed (HTTP ${resp.code})")
                        val body = resp.body ?: throw IOException("Empty download response")
                        val total = body.contentLength()
                        if (total > MAX_APK_BYTES) {
                            throw IOException("Update APK exceeds 150 MB size limit")
                        }
                        body.byteStream().use { input ->
                            FileOutputStream(targetFile).use { output ->
                                val buf = ByteArray(16 * 1024)
                                var lastUiMs = 0L
                                while (true) {
                                    ensureActive()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    downloaded += read
                                    if (downloaded > MAX_APK_BYTES) {
                                        throw IOException("Update APK exceeds 150 MB size limit")
                                    }
                                    md.update(buf, 0, read)
                                    output.write(buf, 0, read)
                                    val now = System.currentTimeMillis()
                                    if (total > 0 && now - lastUiMs >= 100L) {
                                        lastUiMs = now
                                        val totalKb = (total / 1024L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                                        val downloadedKb = (downloaded / 1024L).coerceIn(0L, totalKb.toLong()).toInt()
                                        withContext(Dispatchers.Main) {
                                            if (!isUiContextAlive(uiContext)) return@withContext
                                            dialog.isIndeterminate = false
                                            dialog.unit = "MB"
                                            dialog.divisor = 1024.0
                                            dialog.maxProgress = totalKb
                                            dialog.currentProgress = downloadedKb
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (nextRedirectUrl != null) {
                        currentUrl = nextRedirectUrl!!
                        continue
                    }
                    break
                }
                ensureActive()

                val expectedSha = release.apkSha256
                if (expectedSha != null) {
                    val actualBytes = md.digest()
                    val expectedBytes = hexToBytes(expectedSha)
                    if (expectedBytes == null || !MessageDigest.isEqual(actualBytes, expectedBytes)) {
                        throw SecurityException("Downloaded APK checksum mismatch")
                    }
                }

                @Suppress("DEPRECATION")
                val archiveInfo = context.packageManager.getPackageArchiveInfo(
                    targetFile.path,
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                )
                if (archiveInfo?.packageName != context.packageName) {
                    throw SecurityException("Downloaded APK package mismatch")
                }
                val installedCerts = getInstalledSigningDigests()
                val archiveCerts = extractSigningDigests(archiveInfo.signingInfo)
                if (installedCerts.isEmpty() || archiveCerts.isEmpty() ||
                    archiveCerts.none { cand -> installedCerts.any { MessageDigest.isEqual(it, cand) } }
                ) {
                    throw SecurityException("Downloaded APK signing certificate does not match installed TarnDSP")
                }

                installReady = true
                val apkUri = Cache.getReleaseUri(context, fileName)
                withContext(Dispatchers.Main) {
                    if (isUiContextAlive(uiContext)) {
                        dialog.dismiss()
                    }
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    uiContext.startActivity(installIntent)
                }
            } catch (_: CancellationException) {
                activeCall.getAndSet(null)?.cancel()
                withContext(NonCancellable + Dispatchers.Main) {
                    if (isUiContextAlive(uiContext)) {
                        dialog.dismiss()
                    }
                }
            } catch (ex: Exception) {
                if (userCancelled.get() || !isActive) {
                    Timber.d("APK update download cancelled")
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (isUiContextAlive(uiContext)) {
                            dialog.dismiss()
                        }
                    }
                    return@launch
                }
                Timber.e(ex, "APK update download/install failed")
                withContext(Dispatchers.Main) {
                    if (isUiContextAlive(uiContext)) {
                        dialog.dismiss()
                        uiContext.showAlert(
                            uiContext.getString(R.string.self_update_install_error),
                            ex.localizedMessage ?: uiContext.getString(R.string.unknown_error)
                        )
                    }
                }
            } finally {
                activeCall.set(null)
                if (!installReady) {
                    try { targetFile.delete() } catch (_: Exception) {}
                }
            }
        }
        job.invokeOnCompletion {
            activeCall.getAndSet(null)?.cancel()
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledSigningDigests(): List<ByteArray> {
        val pkgInfo = try {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            )
        } catch (_: Exception) {
            return emptyList()
        }
        return extractSigningDigests(pkgInfo.signingInfo)
    }

    private fun extractSigningDigests(signingInfo: android.content.pm.SigningInfo?): List<ByteArray> {
        if (signingInfo == null) return emptyList()
        val signatures = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptyList()
        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig -> md.digest(sig.toByteArray()) }
    }

    private fun openReleaseInBrowser(uiContext: Context, url: String) {
        if (!isAllowedHttpsUrl(url)) {
            uiContext.toast(uiContext.getString(R.string.self_update_install_error))
            return
        }
        try {
            uiContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            uiContext.toast(url)
        }
    }

    companion object {
        private val ALLOWED_UPDATE_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECTS = 5
        private const val MAX_APK_BYTES = 150L * 1024L * 1024L
        private val SHA256_HEX_RE = Regex("^[0-9a-f]{64}$")

        private fun isAllowedHttpsUrl(rawUrl: String): Boolean {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return false
            return parsed.scheme.equals("https", ignoreCase = true) &&
                parsed.host.lowercase(Locale.ROOT) in ALLOWED_UPDATE_HOSTS
        }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            return try {
                ByteArray(hex.length / 2) { i ->
                    hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            } catch (_: NumberFormatException) {
                null
            }
        }

        /** Numeric semver comparison (handles "1.6.14", "1.7.0", "1.6.15-beta", etc.). */
        fun isVersionNewer(remote: String, local: String): Boolean {
            val rParts = remote.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
            val lParts = local.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
            if (rParts.isEmpty() || lParts.isEmpty()) return false
            val len = maxOf(rParts.size, lParts.size)
            for (i in 0 until len) {
                val r = rParts.getOrElse(i) { 0 }
                val l = lParts.getOrElse(i) { 0 }
                if (r != l) return r > l
            }
            return false
        }
    }
}
