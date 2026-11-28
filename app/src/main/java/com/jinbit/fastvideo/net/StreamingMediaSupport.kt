package com.jinbit.fastvideo.net

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory

/**
 * Media3 DataSource + HlsExtractorFactory that seamlessly handles:
 * 1. Full anti-hotlink headers (Referer, Origin, Cookie, User-Agent)
 * 2. HLS segments disguised with image extensions (.jpeg/.jpg/.png/.webp/.gif/.ico)
 * 3. Fake image header bytes prepended ahead of MPEG-TS 0x47 sync bytes
 */
@OptIn(UnstableApi::class)
object StreamingMediaSupport {

    private val DISGUISED_IMAGE_EXT = Regex("\\.(jpe?g|png|gif|bmp|webp|ico)(\\?.*)?$", RegexOption.IGNORE_CASE)

    fun buildDataSourceFactory(headers: Map<String, String>): DataSource.Factory {
        val okFactory = OkHttpDataSource.Factory(HttpClients.shared)
            .setUserAgent(headers["User-Agent"] ?: HttpClients.DEFAULT_UA)
            .setDefaultRequestProperties(headers.filterValues { it.isNotBlank() })

        return DataSource.Factory {
            TsSanitizingDataSource(okFactory.createDataSource())
        }
    }

    fun buildHlsExtractorFactory(): HlsExtractorFactory {
        val flags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
        val delegate = DefaultHlsExtractorFactory(flags, true)

        return object : HlsExtractorFactory {
            override fun createExtractor(
                uri: Uri,
                format: Format,
                muxedCaptionFormats: MutableList<Format>?,
                timestampAdjuster: TimestampAdjuster,
                responseHeaders: MutableMap<String, MutableList<String>>,
                sniffingExtractorInput: ExtractorInput,
                playerId: PlayerId
            ): HlsMediaChunkExtractor {
                val urlStr = uri.toString()
                val effectiveUri: Uri
                val effectiveHeaders: MutableMap<String, MutableList<String>>
                if (DISGUISED_IMAGE_EXT.containsMatchIn(urlStr)) {
                    effectiveUri = Uri.parse("$urlStr.ts")
                    effectiveHeaders = HashMap(responseHeaders)
                    effectiveHeaders["Content-Type"] = mutableListOf("video/mp2t")
                    effectiveHeaders.remove("content-type")
                } else {
                    effectiveUri = uri
                    effectiveHeaders = responseHeaders
                }
                return delegate.createExtractor(
                    effectiveUri,
                    format,
                    muxedCaptionFormats,
                    timestampAdjuster,
                    effectiveHeaders,
                    sniffingExtractorInput,
                    playerId
                )
            }
        }
    }

    private class TsSanitizingDataSource(
        private val upstream: DataSource
    ) : DataSource {
        private var peekBuffer: ByteArray? = null
        private var peekPos = 0
        private var peekLimit = 0

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            peekBuffer = null
            peekPos = 0
            peekLimit = 0
            val len = upstream.open(dataSpec)
            val path = dataSpec.uri.path.orEmpty().lowercase()
            val shouldInspect = dataSpec.position == 0L &&
                !path.endsWith(".m3u8") &&
                !path.endsWith(".mpd") &&
                !path.endsWith(".key") &&
                !path.endsWith(".mp4") &&
                !path.endsWith(".m4s") &&
                !path.endsWith(".m4a") &&
                !path.endsWith(".m4v") &&
                !path.endsWith(".cmfv") &&
                !path.endsWith(".cmfa") &&
                !path.endsWith(".aac") &&
                !path.endsWith(".mp3")

            if (shouldInspect) {
                val buf = ByteArray(8192)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val r = upstream.read(buf, totalRead, buf.size - totalRead)
                    if (r == C.RESULT_END_OF_INPUT || r <= 0) break
                    totalRead += r
                    if (totalRead >= 188 * 4) break
                }
                if (totalRead > 0) {
                    val skip = MpegTsSanitizer.findTsStartOffset(buf, totalRead)
                    peekBuffer = buf
                    peekPos = skip
                    peekLimit = totalRead
                    if (len != C.LENGTH_UNSET.toLong() && skip > 0) {
                        return (len - skip).coerceAtLeast(0L)
                    }
                }
            }
            return len
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val pb = peekBuffer
            if (pb != null && peekPos < peekLimit) {
                val avail = minOf(length, peekLimit - peekPos)
                System.arraycopy(pb, peekPos, buffer, offset, avail)
                peekPos += avail
                if (peekPos >= peekLimit) {
                    peekBuffer = null
                }
                return avail
            }
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = upstream.responseHeaders

        override fun close() {
            peekBuffer = null
            upstream.close()
        }
    }
}
