package me.rerere.rikkahub.data.kuan

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.DownloadState
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.utils.UpdateDownload
import me.rerere.rikkahub.utils.UpdateInfo
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KuanUpdateContractTest {
    @Test
    fun downloadedBytesWithWrongDigestNeverReachTheInstaller() = runBlocking {
        withTimeout(20_000) {
            runFixture("not a package".encodeToByteArray(), "0".repeat(64), BuildConfig.VERSION_CODE.toLong() + 1) {
                    checker, context, intents, entry, downloads ->
                withContext(Dispatchers.Main) { checker.downloadUpdate(context, entry) }
                checker.updates.first { it == DownloadState.Failed }
                assertEquals(1, downloads.get())
                assertTrue(intents.isEmpty())
                assertTrue(File(context.cacheDir, "verified-updates").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test
    fun verifiedApkCanResumeAfterInstallPermissionAndPostsProgressInTheAppChannel() = runBlocking {
        withTimeout(30_000) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val apk = runCatching { instrumentation.context.assets.open("kuan-update-qa.apk").use { it.readBytes() } }.getOrNull()
            val phase = InstrumentationRegistry.getArguments().getString("installer_phase")
            assumeNotNull(apk, phase)
            val bytes = checkNotNull(apk)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(instrumentation.targetContext.packageName.endsWith(".debug"))
            check(phase == "prepare" || phase == "resume")
            runFixture(bytes, hash, 25000, installPhase = phase) { checker, context, intents, entry, downloads ->
                if (phase == "prepare") {
                    assertFalse(context.packageManager.canRequestPackageInstalls())
                    withContext(Dispatchers.Main) { checker.downloadUpdate(context, entry) }
                    checker.updates.first { it == DownloadState.Ready || it == DownloadState.PermissionNeeded || it == DownloadState.Failed }
                    assertTrue(checker.updates.value != DownloadState.Failed)
                    withContext(Dispatchers.Main) { checker.installReady() }
                    while (intents.isEmpty()) delay(20)
                    assertEquals(DownloadState.PermissionNeeded, checker.updates.value)
                    assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intents.last().action)

                    if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                        val notifications = context.getSystemService(NotificationManager::class.java).activeNotifications
                        assertTrue(notifications.any {
                            it.notification.channelId == "kuan_app_updates" &&
                                it.notification.extras.getCharSequence("android.title") == context.getString(R.string.kuan_update_ready)
                        })
                    }
                    assertEquals(1, downloads.get())
                } else {
                    assertTrue(context.packageManager.canRequestPackageInstalls())
                    withContext(Dispatchers.Main) { checker.resumeInstall() }
                    while (intents.isEmpty()) delay(20)
                    assertEquals(DownloadState.Ready, checker.updates.value)
                    assertEquals(Intent.ACTION_VIEW, intents.last().action)
                    assertEquals("content", intents.last().data?.scheme)
                    assertTrue(intents.last().flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    assertEquals(0, downloads.get())
                }
            }
        }
    }

    private suspend fun runFixture(
        bytes: ByteArray,
        hash: String,
        versionCode: Long,
        installPhase: String? = null,
        block: suspend (UpdateChecker, Context, List<Intent>, UpdateDownload, AtomicInteger) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = if (installPhase == null) {
            File.createTempFile("update-contract-", ".tmp", target.cacheDir).also { check(it.delete() && it.mkdirs()) }
        } else File(target.cacheDir, "update-contract-permission").apply { check(isDirectory || mkdirs()) }
        val intents = CopyOnWriteArrayList<Intent>()
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext() = this
            override fun getCacheDir() = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("$name-${directory.name}", mode)
            override fun startActivity(intent: Intent) { intents += Intent(intent) }
        }
        val manifest = "https://fixture.invalid/latest.json".toHttpUrl()
        val download = UpdateDownload(
            name = "fixture.apk", url = "https://fixture.invalid/fixture.apk", bytes = bytes.size.toLong(),
            sha256 = hash, abi = "universal",
        )
        val release = UpdateInfo("25.0.0", downloads = listOf(download), packageName = target.packageName, versionCode = versionCode)
        val downloads = AtomicInteger()
        val client = KuanApi.privateClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url == manifest) {
                assertEquals("no-cache", request.header("Cache-Control")?.substringBefore(','))
                KuanJson.encodeToString(release).encodeToByteArray()
            } else {
                assertEquals(download.url, request.url.toString())
                downloads.incrementAndGet()
                bytes
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        val scope = AppScope()
        try {
            val checker = UpdateChecker(scope, context, manifest, client)
            if (installPhase != "resume") {
                checker.refresh()
                checker.updateState.first { it is UiState.Success }
            }
            block(checker, context, intents, download, downloads)
        } finally {
            scope.cancel()
            if (installPhase != "prepare") directory.deleteRecursively()
        }
    }
}
