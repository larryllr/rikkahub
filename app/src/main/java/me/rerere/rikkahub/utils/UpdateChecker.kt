package me.rerere.rikkahub.utils

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.common.http.await
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.Settings as AppSettings
import me.rerere.rikkahub.data.kuan.KuanApi
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request

internal const val ACTION_KUAN_UPDATE = "me.rerere.rikkahub.action.KUAN_UPDATE"
private const val UPDATE_CHANNEL = "kuan_app_updates"
private const val UPDATE_NOTIFICATION = 0x4b01
private const val PENDING_UPDATE = "pending"

@Serializable
private data class VerifiedUpdate(
    val version: String,
    val versionCode: Long,
    val download: UpdateDownload,
    val awaitingPermission: Boolean = false,
)

class UpdateChecker internal constructor(
    private val appScope: AppScope,
    context: Context,
    private val manifestUrl: HttpUrl? = BuildConfig.KUAN_UPDATE_MANIFEST.toHttpUrlOrNull(),
    private val client: OkHttpClient = KuanApi.privateClient(),
) {
    private val context = context.applicationContext
    private val saved by lazy { this.context.getSharedPreferences("verified-updates", Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true }
    val configured = !BuildConfig.IS_PLAY_STORE && manifestUrl != null
    private val state = MutableStateFlow<UiState<UpdateInfo>>(UiState.Loading)
    val updateState = state.asStateFlow()
    private val downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val updates = downloadState.asStateFlow()
    private var checking: Job? = null
    private var installing: Job? = null
    private var restoring: Job? = null
    private var openingInstaller: Job? = null
    @Volatile private var lastCheckedAt = 0L
    @Volatile private var notifiedVersion = 0L
    private var ready: VerifiedUpdate? = null

    fun visibleUpdateState(settings: Flow<AppSettings>): StateFlow<UiState<UpdateInfo>> = settings
        .map {
            configured && !it.init &&
                it.displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()
        }
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (enabled) {
                refresh(automatic = true)
                updateState
            } else {
                flowOf(UiState.Loading)
            }
        }
        .stateIn(scope = appScope, started = SharingStarted.Lazily, initialValue = UiState.Loading)

    @Synchronized
    fun refresh(automatic: Boolean = false) {
        if (!configured || checking?.isActive == true) return
        if (automatic && lastCheckedAt != 0L && SystemClock.elapsedRealtime() - lastCheckedAt < 15 * 60_000L) return
        state.value = UiState.Loading
        checking = appScope.launch(Dispatchers.IO) {
            try {
                val url = checkNotNull(manifestUrl)
                val request = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK).build()
                val call = client.newCall(request).apply { timeout().timeout(20, TimeUnit.SECONDS) }
                val release = call.await().use {
                    if (!it.isSuccessful || it.body.source().request(65_537)) throw IOException("Update manifest unavailable")
                    json.decodeFromString<UpdateInfo>(it.body.source().readUtf8())
                }
                if (release.packageName != BuildConfig.APPLICATION_ID || release.versionCode <= 0 ||
                    release.version.isBlank() || release.downloads.any { !it.validFor(url) }
                ) throw IOException("Update manifest does not match this installation")
                lastCheckedAt = SystemClock.elapsedRealtime()
                val compatible = release.copy(
                    downloads = release.downloads.filter { it.abi == "universal" || it.abi in Build.SUPPORTED_ABIS },
                )
                state.value = UiState.Success(compatible)
                if (release.versionCode > BuildConfig.VERSION_CODE.toLong() && compatible.downloads.isNotEmpty() &&
                    release.versionCode != notifiedVersion && downloadState.value == DownloadState.Idle &&
                    notifyUpdate(R.string.kuan_update_available, release.version)
                ) notifiedVersion = release.versionCode
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                state.value = UiState.Error(IOException("Could not verify the update manifest"))
            }
        }
    }

    @Synchronized
    fun downloadUpdate(context: Context, download: UpdateDownload) {
        val release = (state.value as? UiState.Success)?.data ?: return
        val url = manifestUrl ?: return
        if (!configured || installing?.isActive == true || restoring?.isActive == true ||
            openingInstaller?.isActive == true || download !in release.downloads ||
            !download.validFor(url) || release.versionCode <= BuildConfig.VERSION_CODE.toLong()
        ) return
        val ctx = this.context
        downloadState.value = DownloadState.Downloading(0f)
        ready = null
        notifyUpdate(R.string.kuan_update_downloading, release.version, progress = 0)
        installing = appScope.launch(Dispatchers.IO) {
            var staged: File? = null
            try {
                val directory = File(ctx.cacheDir, "verified-updates")
                check(directory.isDirectory || directory.mkdirs())
                val file = File(directory, "${download.sha256}.apk")
                if (!download.matches(file)) {
                    if (file.exists() && !file.delete()) throw IOException("Cannot replace invalid cached update")
                    val temp = File.createTempFile("kuan-", ".part", directory).also { staged = it }
                    downloadToFile(download, release.version, temp)
                    if (!temp.renameTo(file)) throw IOException("Cannot retain verified APK")
                    staged = null
                }
                verifyArchive(ctx, file, release.versionCode)
                val update = VerifiedUpdate(release.version, release.versionCode, download)
                save(update)
                withContext(Dispatchers.Main) {
                    ready = update
                    downloadState.value = DownloadState.Ready
                    notifyUpdate(R.string.kuan_update_ready, release.version)
                    if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        installReady(context)
                    }
                }
            } catch (error: CancellationException) {
                staged?.delete()
                throw error
            } catch (_: Exception) {
                staged?.delete()
                downloadState.value = DownloadState.Failed
                notifyUpdate(R.string.kuan_update_failed, release.version)
            }
        }
    }

    private suspend fun downloadToFile(download: UpdateDownload, version: String, file: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        val expected = download.bytes
        var read = 0L
        var lastNotice = 0L
        val call = client.newCall(Request.Builder().url(download.url).build())
        call.timeout().timeout(5, TimeUnit.MINUTES)
        call.await().use { response ->
            if (!response.isSuccessful) throw IOException("APK download failed")
            val declared = response.body.contentLength()
            if (declared >= 0 && declared != expected) throw IOException("APK size does not match manifest")
            response.body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        read += count
                        if (read > expected) throw IOException("APK exceeds declared size")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val progress = read.toFloat() / expected
                        downloadState.value = DownloadState.Downloading(progress)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotice >= 750L) {
                            lastNotice = now
                            notifyUpdate(R.string.kuan_update_downloading, version, progress = (progress * 100).toInt())
                        }
                    }
                }
            }
        }
        if (read != expected || digest.hex() != download.sha256) throw IOException("APK checksum mismatch")
    }

    fun installReady(activityContext: Context = context.applicationContext) {
        if (openingInstaller?.isActive == true) return
        val update = ready ?: return
        val file = fileFor(update.download)
        if (!file.isFile) {
            downloadState.value = DownloadState.Failed
            return
        }
        val ctx = activityContext.applicationContext
        openingInstaller = appScope.launch {
            try {
                val allowed = ctx.packageManager.canRequestPackageInstalls()
                val next = update.copy(awaitingPermission = !allowed)
                // Changing the install permission can terminate this app process.
                withContext(Dispatchers.IO) { save(next) }
                ready = next
                if (!allowed) {
                    downloadState.value = DownloadState.PermissionNeeded
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                    ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .apply { clipData = ClipData.newRawUri("APK", uri) }
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    downloadState.value = DownloadState.Ready
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                downloadState.value = DownloadState.InstallUnavailable
            }
        }
    }

    fun resumeInstall() {
        if (!configured || installing?.isActive == true || openingInstaller?.isActive == true || restoring?.isActive == true) return
        ready?.let {
            if (it.awaitingPermission && context.packageManager.canRequestPackageInstalls()) installReady()
            return
        }
        restoring = appScope.launch {
            val update = withContext(Dispatchers.IO) { restoreVerified() } ?: return@launch
            ready = update
            val allowed = context.packageManager.canRequestPackageInstalls()
            downloadState.value = if (update.awaitingPermission && !allowed) DownloadState.PermissionNeeded else DownloadState.Ready
            if (update.awaitingPermission && allowed) installReady()
        }
    }

    private fun save(update: VerifiedUpdate) {
        if (!saved.edit().putString(PENDING_UPDATE, json.encodeToString(update)).commit()) throw IOException("Update state was not saved")
    }

    private fun fileFor(download: UpdateDownload) = File(context.cacheDir, "verified-updates/${download.sha256}.apk")

    private fun restoreVerified(): VerifiedUpdate? {
        val encoded = saved.getString(PENDING_UPDATE, null) ?: return null
        return try {
            val update = json.decodeFromString<VerifiedUpdate>(encoded)
            if (update.versionCode <= BuildConfig.VERSION_CODE.toLong()) {
                NotificationManagerCompat.from(context).cancel(UPDATE_NOTIFICATION)
                saved.edit().remove(PENDING_UPDATE).apply()
                return null
            }
            if (!update.download.validFor(checkNotNull(manifestUrl))) throw IOException("Invalid cached update metadata")
            val file = fileFor(update.download)
            if (!update.download.matches(file)) throw IOException("Cached update did not match its checksum")
            verifyArchive(context, file, update.versionCode)
            update
        } catch (_: Exception) {
            saved.edit().remove(PENDING_UPDATE).apply()
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyUpdate(title: Int, version: String, progress: Int? = null): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!NotificationUtil.hasNotificationPermission(context) || !manager.areNotificationsEnabled()) return false
        return runCatching {
            manager.createNotificationChannel(NotificationChannelCompat.Builder(UPDATE_CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.kuan_update)).build())
            val intent = Intent(context, RouteActivity::class.java).setAction(ACTION_KUAN_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(context, UPDATE_NOTIFICATION, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = NotificationCompat.Builder(context, UPDATE_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_rikkahub)
                .setContentTitle(context.getString(title))
                .setContentText(version)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setAutoCancel(progress == null)
                .setOngoing(progress != null)
            progress?.let { notice.setProgress(100, it, false) }
            manager.notify(UPDATE_NOTIFICATION, notice.build())
        }.isSuccess
    }

    @Suppress("DEPRECATION")
    private fun verifyArchive(context: Context, apk: File, expectedCode: Long) {
        val pm = context.packageManager
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flag)
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flag) ?: throw IOException("Invalid APK")
        fun version(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        fun signatures(info: PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners
            else info.signatures)?.toSet().orEmpty()
        if (candidate.packageName != installed.packageName || version(candidate) != expectedCode ||
            version(candidate) <= version(installed) || signatures(installed).isEmpty() ||
            signatures(installed) != signatures(candidate)
        ) throw IOException("APK package or signing certificate does not match")
    }
}

sealed interface DownloadState {
    data object Idle : DownloadState
    data object PermissionNeeded : DownloadState
    data class Downloading(val progress: Float) : DownloadState
    data object Ready : DownloadState
    data object InstallUnavailable : DownloadState
    data object Failed : DownloadState
}

@Serializable
data class UpdateDownload(
    val name: String,
    val url: String,
    val size: String = "",
    val bytes: Long = 0,
    val sha256: String = "",
    val abi: String = "universal",
) {
    internal fun matches(file: File): Boolean {
        if (!file.isFile || file.length() != bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.hex() == sha256
    }

    internal fun validFor(manifest: HttpUrl): Boolean {
        val apk = url.toHttpUrlOrNull() ?: return false
        return apk.isHttps && apk.host == manifest.host && apk.port == manifest.port &&
            apk.username.isEmpty() && apk.password.isEmpty() && apk.fragment == null &&
            apk.encodedPath.endsWith(".apk") && name.endsWith(".apk") &&
            sha256.matches(Regex("[a-f0-9]{64}")) && bytes in 1L..180_000_000L &&
            abi in setOf("universal", "arm64-v8a", "x86_64")
    }
}

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

@Serializable
data class UpdateInfo(
    val version: String,
    val publishedAt: String = "",
    val changelog: String = "",
    val downloads: List<UpdateDownload>,
    val packageName: String = "",
    val versionCode: Long = 0,
)

/**
 * 版本号值类，封装版本号字符串并提供比较功能
 *
 * 支持完整的 SemVer 规范：MAJOR.MINOR.PATCH[-prerelease][+build]
 * - 预发布版本优先级低于正式版：1.0.0-alpha < 1.0.0
 * - 预发布标识符按段逐个比较：数字按数值比较，字符串按字典序比较
 * - 预发布标识符优先级：alpha < beta < rc（通过字典序自然满足）
 * - build metadata（+号后面的部分）不影响优先级比较
 */
@JvmInline
value class Version(val value: String) : Comparable<Version> {

    private fun parse(): ParsedVersion {
        // 去掉 build metadata（+号后面的部分）
        val withoutBuild = value.split("+").first()
        // 分离主版本号和预发布标识符
        val hyphenIndex = withoutBuild.indexOf('-')
        val (coreStr, prereleaseStr) = if (hyphenIndex >= 0) {
            withoutBuild.substring(0, hyphenIndex) to withoutBuild.substring(hyphenIndex + 1)
        } else {
            withoutBuild to null
        }
        val core = coreStr.split(".").map { it.toIntOrNull() ?: 0 }
        val prerelease = prereleaseStr?.split(".")
        return ParsedVersion(core, prerelease)
    }

    override fun compareTo(other: Version): Int {
        val a = this.parse()
        val b = other.parse()

        // 先比较主版本号
        val maxLen = maxOf(a.core.size, b.core.size)
        for (i in 0 until maxLen) {
            val ap = if (i < a.core.size) a.core[i] else 0
            val bp = if (i < b.core.size) b.core[i] else 0
            if (ap != bp) return ap.compareTo(bp)
        }

        // 主版本号相同时比较预发布标识符
        // 有预发布标识符的版本优先级低于没有的：1.0.0-alpha < 1.0.0
        return when {
            a.prerelease == null && b.prerelease == null -> 0
            a.prerelease != null && b.prerelease == null -> -1
            a.prerelease == null && b.prerelease != null -> 1
            else -> comparePrerelease(a.prerelease!!, b.prerelease!!)
        }
    }

    companion object {
        fun compare(version1: String, version2: String): Int {
            return Version(version1).compareTo(Version(version2))
        }

        private fun comparePrerelease(a: List<String>, b: List<String>): Int {
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                // 字段少的优先级更低：1.0.0-alpha < 1.0.0-alpha.1
                if (i >= a.size) return -1
                if (i >= b.size) return 1

                val aNum = a[i].toIntOrNull()
                val bNum = b[i].toIntOrNull()

                val cmp = when {
                    // 都是字：按数值比较
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    // 数字优先级低于字符串
                    aNum != null -> -1
                    bNum != null -> 1
                    // 都是字符串：按字典序比较
                    else -> a[i].compareTo(b[i])
                }
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}

private data class ParsedVersion(
    val core: List<Int>,
    val prerelease: List<String>?,
)

// 扩展操作符函数，使比较更直观
operator fun String.compareTo(other: Version): Int = Version(this).compareTo(other)
operator fun Version.compareTo(other: String): Int = this.compareTo(Version(other))
