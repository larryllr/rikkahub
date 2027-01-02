package me.rerere.rikkahub.data.kuan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.asRequestBody

private const val MAX_INLINE_IMAGE_UPLOAD_BYTES = 2_621_440L // 2.5 MiB
private const val MAX_NORMALIZED_IMAGE_EDGE = 2048
private const val UPLOAD_CONCURRENCY = 4

private val IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "tif", "tiff",
)

/**
 * Validates raw magic bytes against formats supported by the KuanAPI upstream image decoder.
 * Returns null for HEIC/HEIF/WebP/AVIF/BMP or unknown headers so callers transcode before upload.
 */
internal fun detectSupportedImageMime(header: ByteArray, length: Int): String? {
    if (length >= 3 &&
        header[0] == 0xFF.toByte() &&
        header[1] == 0xD8.toByte() &&
        header[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    if (length >= 8 &&
        header[0] == 0x89.toByte() &&
        header[1] == 0x50.toByte() &&
        header[2] == 0x4E.toByte() &&
        header[3] == 0x47.toByte() &&
        header[4] == 0x0D.toByte() &&
        header[5] == 0x0A.toByte() &&
        header[6] == 0x1A.toByte() &&
        header[7] == 0x0A.toByte()
    ) {
        return "image/png"
    }
    if (length >= 6 &&
        header[0] == 'G'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == '8'.code.toByte() &&
        (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
        header[5] == 'a'.code.toByte()
    ) {
        return "image/gif"
    }
    return null
}

private fun replaceExtension(name: String, extension: String): String {
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    return "${base.take(230)}.$extension"
}

internal class KuanAssets(
    private val context: Context,
    private val session: KuanSession,
    private val api: KuanApi,
    private val files: FilesManager,
) {
    private val cacheLock = Mutex()
    private val keyLocksLock = Mutex()
    private val keyLocks = HashMap<List<Any>, Mutex>()
    private val uploads = LinkedHashMap<List<Any>, Pair<Long, String>>()
    private val assetPattern = Regex("asset-[a-f0-9]{32}")
    private val maxBytes = 96L * 1024 * 1024

    suspend fun attach(scope: String, messages: List<UIMessage>): List<UIMessage> = withContext(Dispatchers.IO) {
        val semaphore = Semaphore(UPLOAD_CONCURRENCY)
        coroutineScope {
            messages.map { message ->
                async {
                    val parts = message.parts.map { part ->
                        async {
                            when (part) {
                                is UIMessagePart.Document -> semaphore.withPermit {
                                    part.copy(url = upload(scope, part.url, part.fileName, part.mime, isImagePart = false))
                                }
                                is UIMessagePart.Image -> semaphore.withPermit {
                                    val url = if (part.url.startsWith("file:")) {
                                        upload(scope, part.url, null, null, isImagePart = true)
                                    } else if (part.url.startsWith("$KUAN_ORIGIN/")) {
                                        part.url
                                    } else {
                                        throw KuanProtocolError("Save this image to the device and attach the original")
                                    }
                                    part.copy(url = url)
                                }
                                else -> part
                            }
                        }
                    }.awaitAll()
                    message.copy(parts = parts)
                }
            }.awaitAll()
        }
    }

    private suspend fun keyLockFor(cacheKey: List<Any>): Mutex = keyLocksLock.withLock {
        keyLocks.getOrPut(cacheKey) { Mutex() }
    }

    private fun readHeader(file: File): Pair<ByteArray, Int> {
        val buffer = ByteArray(12)
        val count = file.inputStream().use { it.read(buffer) }.coerceAtLeast(0)
        return buffer to count
    }

    private fun decodeDownscaledBitmap(file: File): Bitmap? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > MAX_NORMALIZED_IMAGE_EDGE) {
                        val scale = MAX_NORMALIZED_IMAGE_EDGE.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            maxOf(1, (w * scale).toInt()),
                            maxOf(1, (h * scale).toInt()),
                        )
                    }
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > MAX_NORMALIZED_IMAGE_EDGE) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }
        }.getOrNull()
    }

    private data class PreparedUpload(
        val file: File,
        val name: String,
        val mime: String,
        val tempFile: File?,
    )

    private fun prepareUpload(file: File, finalName: String, finalMime: String, isImagePart: Boolean): PreparedUpload {
        val ext = finalName.substringAfterLast('.', "").lowercase()
        val looksLikeImage = isImagePart || finalMime.startsWith("image/") || ext in IMAGE_EXTENSIONS
        if (!looksLikeImage) {
            return PreparedUpload(file, finalName, finalMime, null)
        }
        val (header, count) = readHeader(file)
        val detectedMime = detectSupportedImageMime(header, count)
        val needsTranscode = detectedMime == null || file.length() > MAX_INLINE_IMAGE_UPLOAD_BYTES
        if (!needsTranscode) {
            val realExt = when (detectedMime) {
                "image/png" -> "png"
                "image/gif" -> "gif"
                else -> "jpg"
            }
            val safeName = if (ext == realExt || (realExt == "jpg" && ext == "jpeg")) finalName else replaceExtension(finalName, realExt)
            return PreparedUpload(file, safeName, detectedMime, null)
        }
        val bitmap = decodeDownscaledBitmap(file)
            ?: if (detectedMime != null) {
                // Already a supported format; fall back to original if bitmap decode fails
                return PreparedUpload(file, finalName, detectedMime, null)
            } else {
                throw KuanProtocolError("Unsupported image format; please convert this image to JPEG or PNG")
            }
        val usePng = bitmap.hasAlpha() && bitmap.width * bitmap.height <= 1_500_000
        val temp = File.createTempFile("kuan-img-", if (usePng) ".png" else ".jpg", context.cacheDir)
        try {
            temp.outputStream().use { out ->
                val fmt = if (usePng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val quality = if (usePng) 100 else 88
                if (!bitmap.compress(fmt, quality, out)) {
                    throw KuanProtocolError("Failed to encode image for upload")
                }
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        } finally {
            bitmap.recycle()
        }
        if (detectedMime != null && temp.length() >= file.length()) {
            temp.delete()
            return PreparedUpload(file, finalName, detectedMime, null)
        }
        val newMime = if (usePng) "image/png" else "image/jpeg"
        val newName = replaceExtension(finalName, if (usePng) "png" else "jpg")
        return PreparedUpload(temp, newName, newMime, temp)
    }

    private suspend fun upload(
        scope: String,
        value: String,
        name: String?,
        mime: String?,
        isImagePart: Boolean,
    ): String {
        val uri = Uri.parse(value)
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty()) throw KuanProtocolError("Attachment original is unavailable")
        val file = File(uri.path ?: throw KuanProtocolError("Attachment original is unavailable")).canonicalFile
        val permitted = listOf(FileFolders.UPLOAD, FileFolders.TOOL_OUTPUTS, FileFolders.MEDIA_CREATION).any {
            file.toPath().startsWith(context.filesDir.resolve(it).canonicalFile.toPath())
        }
        if (!permitted || !file.isFile) throw KuanProtocolError("Attachment original is missing from this conversation")
        if (file.length() !in 1..maxBytes) throw KuanProtocolError("An attachment is empty or exceeds 96 MiB")
        val relative = file.relativeTo(context.filesDir.canonicalFile).invariantSeparatorsPath
        val record = files.getByRelativePath(relative)
        val finalName = (name ?: record?.displayName ?: file.name).take(240)
        val finalMime = mime?.takeIf { '*' !in it } ?: record?.mimeType ?: "application/octet-stream"
        val cacheKey = listOf(scope, relative, file.lastModified(), file.length(), finalName, finalMime, isImagePart)
        return keyLockFor(cacheKey).withLock {
            val now = System.currentTimeMillis()
            cacheLock.withLock {
                uploads[cacheKey]?.takeIf { it.first > now }?.let { return@withLock it.second }
            }
            val prepared = prepareUpload(file, finalName, finalMime, isImagePart)
            try {
                val uploadFile = prepared.file
                val canonicalMime = prepared.mime.toMediaTypeOrNull() ?: "application/octet-stream".toMediaTypeOrNull()
                val hash = MessageDigest.getInstance("SHA-256")
                uploadFile.inputStream().use { input ->
                    val bytes = ByteArray(65536)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        hash.update(bytes, 0, count)
                    }
                }
                val expected = hash.digest().joinToString("") { "%02x".format(it) }
                // The asset endpoint authenticates before reading or storing the upload.
                val uploaded = session.authorized(scope, replaySafe = true) { access ->
                    api.exchange(api.request(
                        "$KUAN_API/kuan/chat-assets",
                        "POST",
                        access,
                        uploadFile.asRequestBody(canonicalMime),
                        mapOf("X-Kuan-Filename" to URLEncoder.encode(prepared.name, "UTF-8").replace("+", "%20")),
                    )).asObject()
                }
                val id = uploaded.string("id")?.takeIf(assetPattern::matches)
                    ?: throw KuanProtocolError("Attachment receipt has no valid identifier")
                if (uploaded.string("sha256") != expected || uploaded.long("size") != uploadFile.length()) {
                    throw KuanProtocolError("The server did not receive the complete original attachment")
                }
                "kuan-asset://$id".also { ref ->
                    cacheLock.withLock {
                        uploads[cacheKey] = (now + 3600_000) to ref
                        while (uploads.size > 512) uploads.remove(uploads.keys.first())
                    }
                }
            } finally {
                prepared.tempFile?.delete()
            }
        }
    }
}
