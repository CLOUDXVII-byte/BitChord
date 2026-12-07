package com.music.bitchord.data.drive

import android.media.MediaDataSource
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.music.bitchord.data.Http
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Reads a Drive track for ExoPlayer as authenticated HTTP byte ranges.
 *
 * The player opens `drive://<fileId>?size=<bytes>`, and this turns each open
 * into one `GET .../files/<id>?alt=media` with a `Range` header and the
 * current OAuth token. Drive honours ranges, so seeking is one request at the
 * requested offset and offline caching sees the same stable URI on every
 * play — see [DriveLibraryConfig.streamUri].
 *
 * Close-and-reopen per the [DataSource] contract: no cursor is shared between
 * opens, and two opens of one track cannot tread on each other.
 */
@UnstableApi
class DriveDataSource(
    private val tokenProvider: () -> String,
) : BaseDataSource(/* isNetwork = */ true) {

    private var response: Response? = null
    private var source: BufferedSource? = null
    private var openedUri: Uri? = null
    private var position = 0L
    private var bytesRemaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        val fileId = DriveLibraryConfig.fileIdOf(dataSpec.uri.toString())
            ?: throw IOException("Not a Drive track: ${dataSpec.uri}")
        val declaredSize = dataSpec.uri.getQueryParameter("size")?.toLongOrNull() ?: 0L
        val start = dataSpec.position.coerceAtLeast(0)
        val (opened, total) = openRange(fileId, start, dataSpec.length, declaredSize)
        val end = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() && total > 0 ->
                (start + dataSpec.length).coerceAtMost(total)
            total > 0 -> total
            else -> C.LENGTH_UNSET.toLong()
        }
        position = start
        bytesRemaining = if (end >= 0) (end - start).coerceAtLeast(0L) else C.LENGTH_UNSET.toLong()
        response = opened
        source = opened.body?.source()
        openedUri = dataSpec.uri
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val src = source ?: return C.RESULT_END_OF_INPUT
        val capped = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        val read = src.read(buffer, offset, capped)
        if (read == -1) return C.RESULT_END_OF_INPUT
        position += read
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = openedUri

    override fun close() {
        openedUri = null
        runCatching { source?.close() }
        runCatching { response?.close() }
        source = null
        response = null
        transferEnded()
    }

    private fun openRange(
        fileId: String,
        start: Long,
        length: Long,
        declaredSize: Long,
    ): Pair<Response, Long> {
        var attempt = 0
        while (true) {
            val endExclusive = when {
                length != C.LENGTH_UNSET.toLong() -> start + length
                declaredSize > 0 -> declaredSize
                else -> -1L
            }
            val range = if (endExclusive > start) "bytes=$start-${endExclusive - 1}" else "bytes=$start-"
            val token = tokenProvider()
            val request = Request.Builder()
                .url(DriveLibraryConfig.mediaUrl(fileId))
                .header("Authorization", "Bearer $token")
                .header("Range", range)
                .get()
                .build()
            val opened = DriveHttp.client.newCall(request).execute()
            if (opened.code == 401 && attempt == 0) {
                opened.close()
                DriveLibrary.invalidateToken()
                attempt++
                continue
            }
            if (opened.code != 200 && opened.code != 206) {
                val code = opened.code
                opened.close()
                throw IOException("Google Drive refused the stream (HTTP $code)")
            }
            val total = totalBytes(opened, declaredSize)
            // A server that ignores Range answers 200 with the whole file.
            // Everything before the requested offset still has to go.
            if (opened.code == 200 && start > 0) {
                val src = opened.body?.source()
                if (src != null) {
                    try {
                        src.skip(start)
                    } catch (e: EOFException) {
                        opened.close()
                        throw IOException("Google Drive returned a truncated body", e)
                    }
                }
            }
            return opened to total
        }
    }

    private fun totalBytes(response: Response, declaredSize: Long): Long {
        if (declaredSize > 0) return declaredSize
        response.header("Content-Range")
            ?.substringAfterLast('/', "")
            ?.trim()
            ?.toLongOrNull()
            ?.let { if (it > 0) return it }
        val contentLength = response.body?.contentLength() ?: -1L
        return if (contentLength > 0 && response.code == 200) contentLength else -1L
    }

    /** Routes `drive://` to [DriveDataSource] and everything else to [downstream]. */
    @UnstableApi
    class RoutingFactory(private val downstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = RoutingDataSource(downstream.createDataSource())

        private class RoutingDataSource(private val inner: DataSource) : DataSource {
            private val drive = DriveDataSource { DriveLibrary.tokenBlocking() }
            private var active: DataSource = inner

            override fun addTransferListener(transferListener: TransferListener) {
                inner.addTransferListener(transferListener)
                drive.addTransferListener(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                active = if (dataSpec.uri.scheme == DriveLibraryConfig.SCHEME) drive else inner
                return active.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                active.read(buffer, offset, length)

            override fun getUri(): Uri? = active.uri

            override fun close() = active.close()
        }
    }
}

/** One shared client for both ranged readers, with a metadata-read timeout. */
internal object DriveHttp {
    val client: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * A random-access view of one Drive file for `MediaMetadataRetriever`.
 *
 * Tags sit at the front of most containers, but MP4 walks the end of the file
 * and FLAC's picture block can sit anywhere in the metadata chain. Reads are
 * therefore ranged, and a small block cache keeps the retriever's many tiny
 * reads from becoming one request each.
 */
class DriveMediaDataSource(
    private val fileId: String,
    private val sizeBytes: Long,
    private val tokenProvider: () -> String,
) : MediaDataSource() {

    private var cachedStart = -1L
    private var cached = ByteArray(0)

    override fun getSize(): Long = sizeBytes

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= sizeBytes) return -1
        if (size <= 0) return 0
        val wanted = minOf(size.toLong(), sizeBytes - position).toInt()
        val bytes = read(position, wanted)
        if (bytes.isEmpty()) return -1
        System.arraycopy(bytes, 0, buffer, offset, bytes.size)
        return bytes.size
    }

    override fun close() {
        cached = ByteArray(0)
        cachedStart = -1L
    }

    private fun read(offset: Long, length: Int): ByteArray {
        synchronized(this) {
            val blockStart = (offset / BLOCK_BYTES) * BLOCK_BYTES
            val blockEnd = minOf(sizeBytes, blockStart + BLOCK_BYTES)
            if (offset + length > blockEnd) return fetch(offset, length)
            if (cachedStart != blockStart || cached.size < (blockEnd - blockStart)) {
                cached = fetch(blockStart, (blockEnd - blockStart).toInt())
                cachedStart = blockStart
            }
            val from = (offset - blockStart).toInt()
            val to = minOf(from + length, cached.size)
            if (from >= cached.size) return ByteArray(0)
            return cached.copyOfRange(from, to)
        }
    }

    private fun fetch(offset: Long, length: Int): ByteArray {
        var attempt = 0
        while (true) {
            val token = tokenProvider()
            val request = Request.Builder()
                .url(DriveLibraryConfig.mediaUrl(fileId))
                .header("Authorization", "Bearer $token")
                .header("Range", "bytes=$offset-${offset + length - 1}")
                .get()
                .build()
            val response = DriveHttp.client.newCall(request).execute()
            if (response.code == 401 && attempt == 0) {
                response.close()
                DriveLibrary.invalidateToken()
                attempt++
                continue
            }
            response.use {
                if (it.code != 200 && it.code != 206) {
                    throw IOException("Google Drive refused a range read (HTTP ${it.code})")
                }
                val body = it.body ?: return ByteArray(0)
                val out = ByteArray(length)
                var read = 0
                body.byteStream().use { input ->
                    if (it.code == 200 && offset > 0) {
                        var toSkip = offset
                        while (toSkip > 0) {
                            val skipped = input.skip(toSkip)
                            if (skipped <= 0) break
                            toSkip -= skipped
                        }
                    }
                    while (read < length) {
                        val got = input.read(out, read, length - read)
                        if (got < 0) break
                        read += got
                    }
                }
                return if (read == length) out else out.copyOf(read)
            }
        }
    }

    private companion object {
        /** Large enough for a FLAC picture header and an MP4 box header. */
        const val BLOCK_BYTES = 256L * 1024L
    }
}
