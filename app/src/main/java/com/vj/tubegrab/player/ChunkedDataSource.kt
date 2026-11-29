package com.vj.tubegrab.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * Reads an HTTP stream in fixed-size range requests (e.g. 10 MB at a time), the way yt-dlp does.
 * YouTube slows down or rejects one big open-ended request, so the player asks piece by piece.
 */
@OptIn(UnstableApi::class)
class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunk: Long,
) : DataSource {

    private var spec: DataSpec? = null
    private var pos = 0L                    // absolute position of the next byte to read
    private var end = C.LENGTH_UNSET.toLong()   // absolute end (exclusive) the player asked for
    private var total = C.LENGTH_UNSET.toLong() // full file size, from Content-Range
    private var chunkLeft = 0L
    private var chunkRead = 0L
    private var opened = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        pos = dataSpec.position
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) pos + dataSpec.length else C.LENGTH_UNSET.toLong()
        openChunk()
        val stop = stop()
        return if (stop != C.LENGTH_UNSET.toLong()) stop - dataSpec.position else C.LENGTH_UNSET.toLong()
    }

    private fun stop(): Long = if (end != C.LENGTH_UNSET.toLong()) end else total

    /** Opens the next piece; false when there's nothing left. */
    private fun openChunk(): Boolean {
        val s = spec ?: return false
        var len = chunk
        val stop = stop()
        if (stop != C.LENGTH_UNSET.toLong()) {
            if (pos >= stop) return false
            len = minOf(len, stop - pos)
        }
        if (opened) {
            upstream.close()
            opened = false
        }
        val got = try {
            upstream.open(s.subrange(pos - s.position, len))
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            // 416 = asked past the end of a file whose size we didn't know: that's the end
            if (e.responseCode == 416 && total == C.LENGTH_UNSET.toLong() && pos > s.position) return false
            throw e
        }
        opened = true
        chunkLeft = if (got != C.LENGTH_UNSET.toLong()) got else len
        chunkRead = 0
        if (total == C.LENGTH_UNSET.toLong()) total = totalFrom(upstream.responseHeaders)
        return true
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (chunkLeft <= 0L && !openChunk()) return C.RESULT_END_OF_INPUT
        val n = upstream.read(buffer, offset, minOf(length.toLong(), chunkLeft).toInt())
        if (n == C.RESULT_END_OF_INPUT) {
            // Server sent less than asked. Move on to the next piece if there's more to get.
            val stop = stop()
            if (chunkRead > 0 && stop != C.LENGTH_UNSET.toLong() && pos < stop) {
                chunkLeft = 0
                return read(buffer, offset, length)
            }
            return C.RESULT_END_OF_INPUT
        }
        pos += n
        chunkLeft -= n
        chunkRead += n
        return n
    }

    override fun getUri(): Uri? = upstream.uri ?: spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        spec = null
        chunkLeft = 0
        if (opened) {
            opened = false
            upstream.close()
        }
    }

    private fun totalFrom(headers: Map<String, List<String>>): Long {
        val value = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return C.LENGTH_UNSET.toLong()
        // "bytes 0-10485759/123456789"
        return value.substringAfter('/', "").trim().toLongOrNull() ?: C.LENGTH_UNSET.toLong()
    }

    class Factory(private val upstream: DataSource.Factory, private val chunk: Long) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedDataSource(upstream.createDataSource(), chunk)
    }
}
