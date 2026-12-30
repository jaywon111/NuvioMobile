package com.nuvio.app.features.downloads

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

internal val downloadHttpClient = OkHttpClient.Builder()
    .connectTimeout(60, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()

internal class DownloadHttpException(val statusCode: Int) : IOException("Download failed: HTTP $statusCode")

internal suspend fun transferAndroidDownload(
    item: DownloadItem,
    directory: File,
    validator: String?,
    client: OkHttpClient = downloadHttpClient,
    onHeaders: (totalBytes: Long?, validator: String?) -> Unit,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): File = coroutineScope {
    val activeCall = AtomicReference<Call?>()
    val transfer = async(Dispatchers.IO) {
        try {
            require(File(item.fileName).name == item.fileName && item.fileName.isNotBlank())
            if (item.sourceUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
                return@async transferHlsDownload(item, directory, client, activeCall, onHeaders, onProgress)
            }
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create downloads directory" }
            val partial = File(directory, "${item.fileName}.part")
            var offset = partial.takeIf(File::isFile)?.length() ?: 0L
            var restarted = false

            while (true) {
                ensureActive()
                val request = Request.Builder().url(item.sourceUrl).apply {
                    item.sourceHeaders.forEach { (key, value) ->
                        if (!key.equals("Range", true) && !key.equals("If-Range", true) &&
                            !key.equals("Accept-Encoding", true)) header(key, value)
                    }
                    header("Accept-Encoding", "identity")
                    if (offset > 0L) {
                        header("Range", "bytes=$offset-")
                        validator?.let { header("If-Range", it) }
                    }
                }.build()
                val call = client.newCall(request)
                activeCall.set(call)
                ensureActive()
                call.execute().use { response ->
                    if (response.code == 416 && offset > 0L && !restarted) {
                        offset = 0L
                        restarted = true
                        return@use
                    }
                    if (!response.isSuccessful) throw DownloadHttpException(response.code)
                    val range = response.header("Content-Range")?.let(::parseDownloadContentRange)
                    val resumed = response.code == 206
                    if (resumed && (range == null || range.first != offset)) {
                        throw IOException("Server returned an invalid download range")
                    }
                    val startingBytes = if (resumed) offset else 0L
                    val body = response.body ?: throw IOException("Download response is empty")
                    val contentLength = body.contentLength().takeIf { it >= 0L }
                    val totalBytes = range?.second ?: contentLength?.let { startingBytes + it }
                    val responseValidator = response.header("ETag")?.takeUnless { it.startsWith("W/") }
                        ?: response.header("Last-Modified")
                    onHeaders(totalBytes, responseValidator)
                    var downloaded = startingBytes
                    onProgress(downloaded, totalBytes)
                    body.byteStream().use { input ->
                        FileOutputStream(partial, resumed && offset > 0L).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                val size = input.read(buffer)
                                if (size == -1) break
                                output.write(buffer, 0, size)
                                downloaded += size
                                onProgress(downloaded, totalBytes)
                            }
                            output.fd.sync()
                        }
                    }
                    ensureActive()
                    if (totalBytes != null && downloaded != totalBytes) {
                        throw IOException("Download ended before all bytes were received")
                    }
                    return@async partial
                }
            }
            @Suppress("UNREACHABLE_CODE")
            partial
        } catch (error: Exception) {
            // Closing a cancelled HTTP call throws IOException from its blocking read.
            ensureActive()
            throw error
        }
    }
    try {
        transfer.await()
    } finally {
        activeCall.get()?.cancel()
    }
}

internal fun parseDownloadContentRange(value: String): Pair<Long, Long?>? {
    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(value.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val total = match.groupValues[3].toLongOrNull()
    if (end < start || (total != null && end >= total)) return null
    return start to total
}


// --- Jay Video: HLS (.m3u8) download support ---
// Picks the highest-bandwidth variant, then merges init + media segments
// (AES-128 decrypted when present) into one playable file.

private data class HlsKey(val uri: String?, val ivHex: String?)

private fun hlsFetch(
    url: String,
    item: DownloadItem,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
): ByteArray {
    val request = Request.Builder().url(url).apply {
        item.sourceHeaders.forEach { (key, value) ->
            if (!key.equals("Range", true) && !key.equals("Accept-Encoding", true)) header(key, value)
        }
        header("Accept-Encoding", "identity")
    }.build()
    val call = client.newCall(request)
    activeCall.set(call)
    call.execute().use { response ->
        if (!response.isSuccessful) throw DownloadHttpException(response.code)
        return response.body?.bytes() ?: throw IOException("Empty HLS response")
    }
}

private fun hlsResolve(base: String, ref: String): String =
    URI(base).resolve(ref.trim()).toString()

private fun hlsAttr(line: String, name: String): String? =
    Regex("""$name=(?:"([^"]*)"|([^,]*))""").find(line)?.let {
        it.groupValues[1].ifBlank { it.groupValues[2] }.trim()
    }

private suspend fun transferHlsDownload(
    item: DownloadItem,
    directory: File,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    onHeaders: (totalBytes: Long?, validator: String?) -> Unit,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): File {
    check(directory.isDirectory || directory.mkdirs()) { "Cannot create downloads directory" }
    val partial = File(directory, "${item.fileName}.part")
    if (partial.exists()) partial.delete() // HLS resume restarts cleanly
    onHeaders(null, null)

    var playlistUrl = item.sourceUrl
    var playlist = String(hlsFetch(playlistUrl, item, client, activeCall), Charsets.UTF_8)
    if (playlist.contains("#EXT-X-STREAM-INF")) {
        val lines = playlist.lines().map(String::trim)
        var bestUrl: String? = null
        var bestBandwidth = -1L
        lines.forEachIndexed { index, line ->
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bandwidth = hlsAttr(line, "BANDWIDTH")?.toLongOrNull() ?: 0L
                val uri = lines.drop(index + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (uri != null && bandwidth >= bestBandwidth) {
                    bestBandwidth = bandwidth
                    bestUrl = hlsResolve(playlistUrl, uri)
                }
            }
        }
        playlistUrl = bestUrl ?: throw IOException("HLS master playlist has no variant")
        playlist = String(hlsFetch(playlistUrl, item, client, activeCall), Charsets.UTF_8)
    }
    if (playlist.contains("#EXT-X-BYTERANGE")) {
        throw IOException("HLS byte-range streams are not supported for download")
    }

    var mediaSequence = 0L
    var key: HlsKey? = null
    val keyCache = mutableMapOf<String, ByteArray>()
    var downloaded = 0L
    onProgress(0L, null)

    FileOutputStream(partial).use { output ->
        for (rawLine in playlist.lines()) {
            currentCoroutineContext().ensureActive()
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = hlsAttr(line, "METHOD")?.uppercase()
                    key = if (method == null || method == "NONE") null else {
                        if (method != "AES-128") throw IOException("Unsupported HLS encryption: $method")
                        HlsKey(hlsAttr(line, "URI")?.let { hlsResolve(playlistUrl, it) }, hlsAttr(line, "IV"))
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = hlsAttr(line, "URI") ?: continue
                    val bytes = hlsFetch(hlsResolve(playlistUrl, uri), item, client, activeCall)
                    output.write(bytes); downloaded += bytes.size; onProgress(downloaded, null)
                }
                line.isEmpty() || line.startsWith("#") -> Unit
                else -> {
                    var bytes = hlsFetch(hlsResolve(playlistUrl, line), item, client, activeCall)
                    val activeKey = key
                    val keyUri = activeKey?.uri
                    if (activeKey != null && keyUri != null) {
                        val keyBytes = keyCache.getOrPut(keyUri) {
                            hlsFetch(keyUri, item, client, activeCall)
                        }
                        val iv = activeKey.ivHex?.removePrefix("0x")?.removePrefix("0X")
                            ?.let { hex ->
                                ByteArray(16).also { ivBytes ->
                                    val padded = hex.padStart(32, '0')
                                    for (i in 0 until 16) {
                                        ivBytes[i] = padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                                    }
                                }
                            } ?: ByteArray(16).also { ivBytes ->
                                var seq = mediaSequence
                                for (i in 15 downTo 0) { ivBytes[i] = (seq and 0xFF).toByte(); seq = seq shr 8 }
                            }
                        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
                        bytes = cipher.doFinal(bytes)
                    }
                    output.write(bytes); downloaded += bytes.size; onProgress(downloaded, null)
                    mediaSequence++
                }
            }
        }
        output.fd.sync()
    }
    if (downloaded == 0L) throw IOException("HLS playlist had no segments")
    return partial
}
