package com.jinbit.fastvideo.download

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.net.MpegTsSanitizer
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * True breakpoint-resumable HLS & HTTP downloader with:
 * - Two-phase segment persistence: 100% of fetched `.ts` segments stay on disk until final MP4 mux succeeds
 *   (any pause / HTTP 403 / network drop / app restart resumes from the exact breakpoint without restarting from 0%).
 * - Shared task-level 403/429/503 cooldown barrier (5s -> 15s -> 30s) + single-worker probe + steady 1~2 thread post-heal mode
 *   (never overwrites global thread preference for subsequent tasks).
 * - Automatic 1x-disk progressive cleanup during muxing when free storage is tight.
 */
@OptIn(UnstableApi::class, ExperimentalCoroutinesApi::class)
object HlsMuxDownloader {

    private val aesCbcCipher = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    }

    private val CCTV_LEGACY_URL_REGEX = Regex("https?://[^/]+/asp/(?:h5e|enc|enc2)/hls/(.+)")
    private val ATTR_TYPE_AUDIO_REGEX = Regex("TYPE=\"?AUDIO\"?", RegexOption.IGNORE_CASE)
    private val ATTR_URI_REGEX = Regex("URI=\"([^\"]+)\"")
    private val ATTR_GROUP_ID_REGEX = Regex("GROUP-ID=\"([^\"]+)\"")
    private val DIGITS_4_7_REGEX = Regex("(\\d{4,7})")
    private val SLASH_DIGITS_4_7_REGEX = Regex("/(\\d{4,7})/")
    private val ATTR_BANDWIDTH_REGEX = Regex("BANDWIDTH=(\\d+)")
    private val ATTR_RESOLUTION_H_REGEX = Regex("RESOLUTION=\\d+x(\\d+)")
    private val ATTR_AUDIO_REGEX = Regex("AUDIO=\"([^\"]+)\"")
    private val ATTR_METHOD_REGEX = Regex("METHOD=([^,]+)")
    private val ATTR_IV_HEX_REGEX = Regex("IV=0[xX]([0-9a-fA-F]+)")

    private val segmentHttpClient by lazy {
        HttpClients.shared.newBuilder()
            .callTimeout(35, TimeUnit.SECONDS)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private const val PACK_SIZE = 64
    private const val PACK_MAGIC = 0x46565031 // "FVP1"
    private const val PACK_TRAILER_XOR = 0x46565031454E4421L

    private data class PackEntry(
        val segIdx: Int,
        val offset: Long,
        val length: Int
    )

    private data class PackMeta(
        val startSegIdx: Int,
        val entries: List<PackEntry>,
        val totalPayloadBytes: Long
    )

    private data class ValidatedSegmentBytes(
        val rawBytes: ByteArray,
        val offset: Int,
        val length: Int
    )

    private enum class MuxOutcome {
        OK,
        CORRUPT_OR_EMPTY,
        INIT_MUXER_FAILED
    }

    private fun packFileOf(workDir: File, prefix: String, packIdx: Int): File =
        File(workDir, String.format("%s_pack_%04d.pack", prefix, packIdx))

    private fun packTmpFileOf(workDir: File, prefix: String, packIdx: Int): File =
        File(workDir, String.format("%s_pack_%04d.pack.tmp", prefix, packIdx))

    private fun readValidPackMeta(packFile: File, expectedStartIdx: Int, expectedCount: Int): PackMeta? {
        val headerBytes = 16L + expectedCount * 12L
        if (!packFile.exists() || packFile.length() < headerBytes + 8L) return null
        return try {
            RandomAccessFile(packFile, "r").use { raf ->
                val fileLen = raf.length()
                val magic = raf.readInt()
                val startIdx = raf.readInt()
                val count = raf.readInt()
                raf.readInt() // reserved flags
                if (magic != PACK_MAGIC || startIdx != expectedStartIdx || count != expectedCount) {
                    return null
                }
                val tableBytes = ByteArray(count * 12)
                raf.readFully(tableBytes)
                val bb = ByteBuffer.wrap(tableBytes)
                val entries = ArrayList<PackEntry>(count)
                var expectedOffset = headerBytes
                var payloadSum = 0L
                for (k in 0 until count) {
                    val off = bb.long
                    val len = bb.int
                    if (off != expectedOffset || len <= 0) return null
                    entries.add(PackEntry(startIdx + k, off, len))
                    expectedOffset += len.toLong()
                    payloadSum += len.toLong()
                }
                if (fileLen != headerBytes + payloadSum + 8L) return null
                raf.seek(fileLen - 8L)
                val trailer = raf.readLong()
                if (trailer != (payloadSum xor PACK_TRAILER_XOR)) return null
                PackMeta(startIdx, entries, payloadSum)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Crash-safe atomic compaction of [expectedCount] consecutive segment files (`startIdx .. startIdx + expectedCount - 1`)
     * into a single indexed volume (`<prefix>_pack_XXXX.pack`):
     * 1. Writes header + contiguous payload + integrity trailer into `.pack.tmp` and fsyncs descriptor;
     * 2. Atomically renames `.pack.tmp` -> `.pack` and verifies header+trailer;
     * 3. Only AFTER verification deletes the 64 scattered segment & `.done` files (0 data loss on kill/power-off).
     */
    private fun compactBucketIntoPack(
        workDir: File,
        prefix: String,
        segExt: String,
        packIdx: Int,
        totalSegs: Int,
        bucketState: AtomicIntegerArray
    ): Boolean {
        if (!bucketState.compareAndSet(packIdx, 0, 1)) {
            return bucketState.get(packIdx) == 2
        }
        val startIdx = packIdx * PACK_SIZE
        val endIdx = minOf(totalSegs, startIdx + PACK_SIZE)
        val count = endIdx - startIdx
        if (count <= 0) {
            bucketState.set(packIdx, 2)
            return true
        }
        val packFile = packFileOf(workDir, prefix, packIdx)
        val tmpPack = packTmpFileOf(workDir, prefix, packIdx)

        try {
            if (readValidPackMeta(packFile, startIdx, count) != null) {
                deleteScatteredBucketFiles(workDir, prefix, segExt, startIdx, endIdx)
                bucketState.set(packIdx, 2)
                return true
            }

            val segFiles = Array(count) { k ->
                File(workDir, String.format("%s_%05d.%s", prefix, startIdx + k, segExt))
            }
            val lengths = IntArray(count)
            val offsets = LongArray(count)
            val headerBytes = 16L + count * 12L
            var runningOffset = headerBytes
            for (k in 0 until count) {
                val sf = segFiles[k]
                val len = if (sf.exists()) sf.length() else 0L
                if (len <= 0L || len > Int.MAX_VALUE) {
                    bucketState.set(packIdx, 0)
                    return false
                }
                offsets[k] = runningOffset
                lengths[k] = len.toInt()
                runningOffset += len
            }
            val totalPayload = runningOffset - headerBytes

            tmpPack.delete()
            FileOutputStream(tmpPack).use { fos ->
                val dos = DataOutputStream(BufferedOutputStream(fos, 256 * 1024))
                dos.writeInt(PACK_MAGIC)
                dos.writeInt(startIdx)
                dos.writeInt(count)
                dos.writeInt(0)
                for (k in 0 until count) {
                    dos.writeLong(offsets[k])
                    dos.writeInt(lengths[k])
                }
                val copyBuf = ByteArray(128 * 1024)
                for (k in 0 until count) {
                    var copied = 0
                    FileInputStream(segFiles[k]).use { ins ->
                        while (true) {
                            val r = ins.read(copyBuf)
                            if (r < 0) break
                            if (r > 0) {
                                dos.write(copyBuf, 0, r)
                                copied += r
                            }
                        }
                    }
                    if (copied != lengths[k]) {
                        throw IllegalStateException("合卷长度校验不匹配 ($copied != ${lengths[k]})")
                    }
                }
                dos.writeLong(totalPayload xor PACK_TRAILER_XOR)
                dos.flush()
            }

            packFile.delete()
            if (!tmpPack.renameTo(packFile)) {
                tmpPack.copyTo(packFile, overwrite = true)
                tmpPack.delete()
            }

            if (readValidPackMeta(packFile, startIdx, count) == null) {
                packFile.delete()
                bucketState.set(packIdx, 0)
                return false
            }

            deleteScatteredBucketFiles(workDir, prefix, segExt, startIdx, endIdx)
            bucketState.set(packIdx, 2)
            return true
        } catch (_: Throwable) {
            tmpPack.delete()
            if (bucketState.get(packIdx) == 1) {
                bucketState.set(packIdx, 0)
            }
            return false
        }
    }

    private fun deleteScatteredBucketFiles(workDir: File, prefix: String, segExt: String, startIdx: Int, endIdx: Int) {
        for (i in startIdx until endIdx) {
            File(workDir, String.format("%s_%05d.%s", prefix, i, segExt)).delete()
            File(workDir, String.format("%s_%05d.done", prefix, i)).delete()
            File(workDir, String.format("%s_%05d.tmp", prefix, i)).delete()
        }
    }

    private suspend fun fetchValidatedSegmentPayload(
        spec: HlsSegmentSpec,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        isFmp4: Boolean,
        isAudioOnly: Boolean,
        allowRateLimitThrow: Boolean
    ): ValidatedSegmentBytes {
        val retryDelays = longArrayOf(700L, 1500L)
        var lastErr: Throwable? = null
        for (attempt in 0..retryDelays.size) {
            try {
                var bytes = fetchBytesWithRetry(spec.url, headers, allowRateLimitThrow = allowRateLimitThrow)
                if (spec.keyUri != null) {
                    val key = keyCache.getOrPut(spec.keyUri) {
                        fetchBytesWithRetry(spec.keyUri, headers, allowRateLimitThrow = allowRateLimitThrow)
                    }
                    bytes = decryptAes128(bytes, key, spec.keyIv, spec.mediaSequence)
                }
                val off = if (isFmp4) 0 else MpegTsSanitizer.findTsStartOffset(bytes)
                val len = bytes.size - off
                when (MpegTsSanitizer.inspectSegmentPayload(bytes, off, isFmp4 = isFmp4, isAudioOnly = isAudioOnly)) {
                    MpegTsSanitizer.PayloadVerdict.VALID -> {
                        return ValidatedSegmentBytes(bytes, off, len)
                    }
                    MpegTsSanitizer.PayloadVerdict.FAKE_TEXT_OR_WAF -> {
                        throw HttpStatusException(403, 5_000L, "分片返回防盗链伪装页 (#${spec.index})")
                    }
                    MpegTsSanitizer.PayloadVerdict.CORRUPT_BINARY -> {
                        throw IllegalStateException("分片包头校验未通过 (#${spec.index}, ${bytes.size}B)")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rle: HttpStatusException) {
                if (allowRateLimitThrow && (rle.code == 403 || rle.code == 429 || rle.code == 503)) {
                    throw rle
                }
                lastErr = rle
                if (attempt < retryDelays.size) delay(retryDelays[attempt])
            } catch (t: Throwable) {
                lastErr = t
                if (attempt < retryDelays.size) delay(retryDelays[attempt])
            }
        }
        throw lastErr ?: IllegalStateException("分片 #${spec.index} 下载校验失败")
    }

    private data class HlsSegmentSpec(
        val index: Int,
        val url: String,
        val durationUs: Long,
        val discontinuity: Boolean,
        val keyUri: String?,
        val keyIv: ByteArray?,
        val mediaSequence: Long
    )

    private class ReadySegment(
        val rawBytes: ByteArray,
        val offset: Int,
        val byteLen: Int,
        val firstVideoPtsUs: Long?,
        val firstAudioPtsUs: Long?,
        val spec: HlsSegmentSpec
    )

    private class VirtualSegmentsDataSource(private val segs: List<ReadySegment>) : MediaDataSource() {
        private val starts = LongArray(segs.size)
        private val totalSize: Long

        init {
            var acc = 0L
            for (i in segs.indices) {
                starts[i] = acc
                acc += segs[i].byteLen.toLong()
            }
            totalSize = acc
        }

        override fun getSize(): Long = totalSize

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0L || position >= totalSize) return -1
            if (size <= 0) return 0
            val maxAvail = minOf(size.toLong(), totalSize - position).toInt()
            var idx = Arrays.binarySearch(starts, position)
            if (idx < 0) idx = -idx - 2
            if (idx < 0) return -1
            var curPos = position
            var dstOff = offset
            var remain = maxAvail
            while (remain > 0 && idx < segs.size) {
                val seg = segs[idx]
                val segRel = (curPos - starts[idx]).toInt()
                val take = minOf(remain, seg.byteLen - segRel)
                if (take <= 0) break
                System.arraycopy(seg.rawBytes, seg.offset + segRel, buffer, dstOff, take)
                curPos += take
                dstOff += take
                remain -= take
                idx++
            }
            val totalRead = maxAvail - remain
            return if (totalRead <= 0) -1 else totalRead
        }

        override fun close() {}
    }

    interface ProgressCallback {
        fun onProgress(
            completedSegs: Int,
            totalSegs: Int,
            downloadedBytes: Long,
            totalBytes: Long,
            networkDeltaBytes: Long,
            statusHint: String = "",
            isMuxing: Boolean = false
        )
    }

    private class SegmentWorkQueue(missingIndices: Collection<Int>, private val doneSignal: CompletableDeferred<Unit>) {
        private val pending = TreeSet(missingIndices)
        private var inFlight = 0

        @Synchronized
        fun claimNext(): Int? {
            val first = pending.firstOrNull() ?: return null
            pending.remove(first)
            inFlight++
            return first
        }

        @Synchronized
        fun requeue(idx: Int) {
            pending.add(idx)
            if (inFlight > 0) inFlight--
        }

        @Synchronized
        fun markCompleted() {
            if (inFlight > 0) inFlight--
            if (pending.isEmpty() && inFlight == 0) {
                doneSignal.complete(Unit)
            }
        }
    }

    /**
     * Coordinates rate-limit cooldowns across all workers of a single download task so 24 threads
     * never stampede the CDN simultaneously after an HTTP 403/429, probes with 1 thread, and stays
     * at a safe 1~2 thread ceiling for the rest of this task after healing.
     */
    private class RateLimitCoordinator(
        private val userConcurrencyProvider: () -> Int,
        private val onCooldownHint: (String) -> Unit
    ) {
        private val lock = Any()
        private var epoch = 0
        private var cooldownUntilMs = 0L
        private var failedRounds = 0
        private var healedOnce = false
        private var cleanPostHealSegs = 0
        private val taskCap = AtomicInteger(32)

        private val roundWaitMs = longArrayOf(5_000L, 15_000L, 30_000L)

        fun effectiveConcurrency(totalSegs: Int): Int {
            val userLimit = userConcurrencyProvider().coerceIn(1, 32)
            return minOf(userLimit, taskCap.get()).coerceIn(1, 32).coerceAtMost(totalSegs.coerceAtLeast(1))
        }

        suspend fun awaitTurnAndGetEpoch(): Int {
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                val (until, curEpoch, round) = synchronized(lock) {
                    Triple(cooldownUntilMs, epoch, failedRounds)
                }
                val remain = until - now
                if (remain <= 0L) {
                    return curEpoch
                }
                val sec = ((remain + 999L) / 1000L).coerceAtLeast(1L)
                onCooldownHint(tr("触发风控，${sec}秒后自动 1 线程探路续传 (第${round}/3轮)...", "Rate limited, retrying in ${sec}s (${round}/3)..."))
                delay(minOf(500L, remain))
            }
        }

        /**
         * Returns true if the caller should re-queue the segment and continue (cooldown scheduled or already active);
         * returns false when all 3 cooldown rounds have failed consecutively.
         */
        fun onRateLimited(requestEpoch: Int, retryAfterMs: Long?): Boolean {
            synchronized(lock) {
                if (requestEpoch < epoch) {
                    // Another worker from the same pre-cooldown burst already scheduled this cooldown round!
                    return failedRounds <= roundWaitMs.size
                }
                epoch++
                healedOnce = true
                cleanPostHealSegs = 0
                // Drop to 1 probe thread immediately during recovery
                taskCap.set(1)
                failedRounds++
                if (failedRounds > roundWaitMs.size) {
                    onCooldownHint("")
                    return false
                }
                val baseWait = roundWaitMs[failedRounds - 1]
                val waitMs = maxOf(baseWait, retryAfterMs ?: 0L)
                cooldownUntilMs = SystemClock.elapsedRealtime() + waitMs
                val sec = (waitMs / 1000L).coerceAtLeast(1L)
                onCooldownHint(tr("触发风控，${sec}秒后自动 1 线程探路续传 (第${failedRounds}/3轮)...", "Rate limited, retrying in ${sec}s (${failedRounds}/3)..."))
                return true
            }
        }

        fun onSegmentSuccess() {
            var clearHint = false
            synchronized(lock) {
                if (failedRounds > 0) {
                    failedRounds = 0
                    clearHint = true
                }
                if (healedOnce) {
                    cleanPostHealSegs++
                    // After 6 clean single-thread segments, allow at most 2 steady threads for the rest of this task
                    if (cleanPostHealSegs >= 6 && taskCap.get() < 2) {
                        taskCap.set(minOf(2, userConcurrencyProvider().coerceIn(1, 32)))
                    }
                }
            }
            if (clearHint) {
                onCooldownHint(if (healedOnce) tr("已自愈恢复 · 稳妥低并发续传中", "Recovered · resuming at low concurrency") else "")
            }
        }
    }

    fun taskCacheDir(context: Context, taskId: String): File {
        return File(context.cacheDir, "hls_work_$taskId")
    }

    suspend fun execute(
        context: Context,
        task: DownloadTask,
        concurrency: Int,
        concurrencyProvider: () -> Int = { concurrency },
        streamDirectMux: Boolean = DownloadRepository.isStreamDirectMuxEnabled(),
        autoRateLimitHeal: Boolean = DownloadRepository.isAutoRateLimitHealEnabled(),
        callback: ProgressCallback
    ): File = withContext(Dispatchers.IO) {
        if (task.isHls || task.sourceUrl.lowercase().contains(".m3u8")) {
            val headers = task.headers
            var videoPlaylistUrl = sanitizeLegacySourceUrl(task.sourceUrl)
            var videoPlaylistText = fetchStringWithRetry(videoPlaylistUrl, headers)
            var inferredAudioUrl: String? = null

            if (videoPlaylistText.contains("#EXT-X-STREAM-INF")) {
                val (bestV, bestA) = pickBestVariantAndAudioUrl(videoPlaylistUrl, videoPlaylistText)
                videoPlaylistUrl = sanitizeLegacySourceUrl(bestV)
                inferredAudioUrl = bestA
                videoPlaylistText = fetchStringWithRetry(videoPlaylistUrl, headers)
            }

            val effectiveAudioUrl = task.audioUrl?.takeIf { it.isNotBlank() } ?: inferredAudioUrl
            val (videoInitUrl, videoSegments) = parseMediaPlaylist(videoPlaylistUrl, videoPlaylistText)
            if (videoSegments.isEmpty()) {
                throw IllegalStateException("未在 M3U8 中解析到有效视频分片")
            }

            if (!effectiveAudioUrl.isNullOrBlank() || videoInitUrl != null) {
                downloadDemuxedOrFmp4Hls(
                    context = context,
                    task = task,
                    videoInitUrl = videoInitUrl,
                    videoSegments = videoSegments,
                    audioPlaylistUrl = effectiveAudioUrl,
                    concurrencyProvider = concurrencyProvider,
                    streamDirectMux = streamDirectMux,
                    autoRateLimitHeal = autoRateLimitHeal,
                    callback = callback
                )
            } else if (streamDirectMux) {
                downloadHlsStreamDirectMp4(context, task, concurrencyProvider, autoRateLimitHeal, callback)
            } else {
                downloadHlsSlidingWindowMp4(context, task, concurrency, concurrencyProvider, autoRateLimitHeal, callback)
            }
        } else {
            downloadDirectFile(context, task, autoRateLimitHeal, callback)
        }
    }

    /**
     * Handles modern CMAF / fMP4 (`#EXT-X-MAP:URI="init.mp4"` + `.m4s`) streams AND demuxed
     * HLS streams with separate `#EXT-X-MEDIA:TYPE=AUDIO` tracks (such as X/Twitter, Vimeo, Reddit),
     * merging video + separate audio losslessly into one standard `.mp4` with full A/V sync.
     */
    private suspend fun downloadDemuxedOrFmp4Hls(
        context: Context,
        task: DownloadTask,
        videoInitUrl: String?,
        videoSegments: List<HlsSegmentSpec>,
        audioPlaylistUrl: String?,
        concurrencyProvider: () -> Int,
        streamDirectMux: Boolean,
        autoRateLimitHeal: Boolean,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        var audioInitUrl: String? = null
        var audioSegments: List<HlsSegmentSpec> = emptyList()
        if (!audioPlaylistUrl.isNullOrBlank()) {
            runCatching {
                val cleanAudioUrl = sanitizeLegacySourceUrl(audioPlaylistUrl)
                val audioText = fetchStringWithRetry(cleanAudioUrl, headers)
                val parsed = parseMediaPlaylist(cleanAudioUrl, audioText)
                audioInitUrl = parsed.first
                audioSegments = parsed.second
            }
        }

        val totalVideoSegs = videoSegments.size
        val totalAudioSegs = audioSegments.size
        val totalSegs = totalVideoSegs + totalAudioSegs

        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val staleSiblingTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
        partMp4.delete()

        val videoRawExt = if (videoInitUrl != null) "mp4" else "ts"
        val audioRawExt = if (audioInitUrl != null) "m4a" else "aac"
        val videoRawFile = File(workDir, "video_raw.$videoRawExt")
        val videoRawDone = File(workDir, "video_raw.done")
        val audioRawFile = if (totalAudioSegs > 0) File(workDir, "audio_raw.$audioRawExt") else null
        val audioRawDone = File(workDir, "audio_raw.done")

        val completedSegs = AtomicInteger(0)
        val downloadedBytes = AtomicLong(0L)
        val activeHint = AtomicReference("")

        fun emitProgress(netDelta: Long, isMuxing: Boolean = false) {
            val done = completedSegs.get()
            val dl = downloadedBytes.get()
            val estTotal = when {
                done >= totalSegs && totalSegs > 0 -> dl
                done >= 4 && totalSegs > 0 -> (dl * totalSegs) / done.coerceAtLeast(1)
                else -> task.totalBytes
            }
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), isMuxing)
        }

        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitProgress(0L, isMuxing = false)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        suspend fun fetchTrackToContinuousContainer(
            prefix: String,
            initUrl: String?,
            segs: List<HlsSegmentSpec>,
            outContainer: File
        ) {
            if (segs.isEmpty()) return
            val isFmp4 = initUrl != null
            val initBytes = if (initUrl != null) {
                fetchBytesWithRetry(initUrl, headers, allowRateLimitThrow = false)
            } else null

            if (streamDirectMux) {
                // Bounded sliding-window stream write directly into continuous container (minimal disk footprint!)
                outContainer.delete()
                val sem = Semaphore(48)
                val trackDone = CompletableDeferred<Unit>()
                val waiters = arrayOfNulls<CompletableDeferred<ByteArray>>(segs.size).also { arr ->
                    for (i in segs.indices) arr[i] = CompletableDeferred()
                }
                val queue = SegmentWorkQueue(segs.indices.toList(), trackDone)

                val poolSize = 32.coerceAtMost(segs.size)
                val workers = (0 until poolSize).map { workerId ->
                    async(Dispatchers.IO) {
                        while (!trackDone.isCompleted) {
                            ensureActive()
                            if (workerId >= coordinator.effectiveConcurrency(segs.size)) {
                                withTimeoutOrNull(250L) { trackDone.await() }
                                continue
                            }
                            val reqEpoch = coordinator.awaitTurnAndGetEpoch()
                            if (workerId >= coordinator.effectiveConcurrency(segs.size)) continue

                            sem.acquire()
                            val idx = queue.claimNext()
                            if (idx == null) {
                                sem.release()
                                withTimeoutOrNull(200L) { trackDone.await() }
                                continue
                            }
                            try {
                                val spec = segs[idx]
                                val validated = fetchValidatedSegmentPayload(
                                    spec = spec,
                                    headers = headers,
                                    keyCache = keyCache,
                                    isFmp4 = isFmp4,
                                    isAudioOnly = (prefix == "aseg"),
                                    allowRateLimitThrow = true
                                )
                                val payload = if (validated.offset == 0 && validated.length == validated.rawBytes.size) {
                                    validated.rawBytes
                                } else {
                                    validated.rawBytes.copyOfRange(validated.offset, validated.offset + validated.length)
                                }
                                coordinator.onSegmentSuccess()
                                downloadedBytes.addAndGet(payload.size.toLong())
                                queue.markCompleted()
                                emitProgress(payload.size.toLong(), isMuxing = false)
                                waiters[idx]?.complete(payload)
                            } catch (ce: CancellationException) {
                                sem.release()
                                queue.requeue(idx)
                                throw ce
                            } catch (rle: HttpStatusException) {
                                sem.release()
                                queue.requeue(idx)
                                if (autoRateLimitHeal &&
                                    (rle.code == 403 || rle.code == 429 || rle.code == 503) &&
                                    coordinator.onRateLimited(reqEpoch, rle.retryAfterMs)
                                ) {
                                    continue
                                }
                                waiters[idx]?.completeExceptionally(rle)
                                throw rle
                            } catch (t: Throwable) {
                                sem.release()
                                queue.requeue(idx)
                                waiters[idx]?.completeExceptionally(t)
                                throw t
                            }
                        }
                    }
                }

                val writer = async(Dispatchers.IO) {
                    BufferedOutputStream(FileOutputStream(outContainer), 256 * 1024).use { bos ->
                        if (initBytes != null) {
                            bos.write(initBytes)
                        }
                        for (idx in segs.indices) {
                            ensureActive()
                            val chunk = waiters[idx]!!.await()
                            waiters[idx] = null
                            bos.write(chunk)
                            sem.release()
                            completedSegs.incrementAndGet()
                            emitProgress(0L, isMuxing = false)
                        }
                        bos.flush()
                    }
                }
                workers.awaitAll()
                writer.await()
            } else {
                // 64-segment indexed pack resumable mode: <2% file count + crash-safe atomic compaction + progressive release
                val packCount = (segs.size + PACK_SIZE - 1) / PACK_SIZE
                val bucketReady = AtomicIntegerArray(packCount)
                val bucketState = AtomicIntegerArray(packCount) // 0=open, 1=compacting, 2=packed
                val missing = ArrayList<Int>(segs.size)

                workDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith("${prefix}_") && f.name.endsWith(".tmp")) f.delete()
                }

                for (p in 0 until packCount) {
                    val pStart = p * PACK_SIZE
                    val pEnd = minOf(segs.size, pStart + PACK_SIZE)
                    val pExpected = pEnd - pStart
                    val packFile = packFileOf(workDir, prefix, p)
                    val meta = readValidPackMeta(packFile, pStart, pExpected)
                    if (meta != null) {
                        bucketReady.set(p, pExpected)
                        bucketState.set(p, 2)
                        deleteScatteredBucketFiles(workDir, prefix, "bin", pStart, pEnd)
                        completedSegs.addAndGet(pExpected)
                        downloadedBytes.addAndGet(meta.totalPayloadBytes)
                    } else {
                        packFile.delete()
                        var readyInBucket = 0
                        for (i in pStart until pEnd) {
                            val segFile = File(workDir, String.format("%s_%05d.bin", prefix, i))
                            val len = if (segFile.exists()) segFile.length() else 0L
                            if (len > 0L) {
                                readyInBucket++
                                completedSegs.incrementAndGet()
                                downloadedBytes.addAndGet(len)
                            } else {
                                missing.add(i)
                            }
                        }
                        bucketReady.set(p, readyInBucket)
                        if (readyInBucket == pExpected) {
                            compactBucketIntoPack(workDir, prefix, "bin", p, segs.size, bucketState)
                        }
                    }
                }
                emitProgress(0L, isMuxing = false)

                val trackDone = CompletableDeferred<Unit>()
                if (missing.isEmpty()) trackDone.complete(Unit)
                val queue = SegmentWorkQueue(missing, trackDone)
                if (missing.isNotEmpty()) {
                    val poolSize = 32.coerceAtMost(segs.size)
                    val workers = (0 until poolSize).map { workerId ->
                        async(Dispatchers.IO) {
                            while (!trackDone.isCompleted) {
                                ensureActive()
                                if (workerId >= coordinator.effectiveConcurrency(segs.size)) {
                                    withTimeoutOrNull(250L) { trackDone.await() }
                                    continue
                                }
                                val reqEpoch = coordinator.awaitTurnAndGetEpoch()
                                if (workerId >= coordinator.effectiveConcurrency(segs.size)) continue
                                val idx = queue.claimNext()
                                if (idx == null) {
                                    withTimeoutOrNull(200L) { trackDone.await() }
                                    continue
                                }
                                try {
                                    val spec = segs[idx]
                                    val segFile = File(workDir, String.format("%s_%05d.bin", prefix, idx))
                                    val tmpFile = File(workDir, String.format("%s_%05d.tmp", prefix, idx))
                                    val validated = fetchValidatedSegmentPayload(
                                        spec = spec,
                                        headers = headers,
                                        keyCache = keyCache,
                                        isFmp4 = isFmp4,
                                        isAudioOnly = (prefix == "aseg"),
                                        allowRateLimitThrow = true
                                    )
                                    val len = validated.length
                                    FileOutputStream(tmpFile).use { it.write(validated.rawBytes, validated.offset, len) }
                                    segFile.delete()
                                    if (!tmpFile.renameTo(segFile)) {
                                        tmpFile.copyTo(segFile, overwrite = true)
                                        tmpFile.delete()
                                    }
                                    val p = idx / PACK_SIZE
                                    val pExpected = minOf(segs.size, (p + 1) * PACK_SIZE) - p * PACK_SIZE
                                    if (bucketReady.incrementAndGet(p) == pExpected) {
                                        withContext(NonCancellable) {
                                            compactBucketIntoPack(workDir, prefix, "bin", p, segs.size, bucketState)
                                        }
                                    }
                                    coordinator.onSegmentSuccess()
                                    completedSegs.incrementAndGet()
                                    downloadedBytes.addAndGet(len.toLong())
                                    queue.markCompleted()
                                    emitProgress(len.toLong(), isMuxing = false)
                                } catch (ce: CancellationException) {
                                    queue.requeue(idx)
                                    throw ce
                                } catch (rle: HttpStatusException) {
                                    queue.requeue(idx)
                                    if (autoRateLimitHeal &&
                                        (rle.code == 403 || rle.code == 429 || rle.code == 503) &&
                                        coordinator.onRateLimited(reqEpoch, rle.retryAfterMs)
                                    ) {
                                        continue
                                    }
                                    throw rle
                                } catch (t: Throwable) {
                                    queue.requeue(idx)
                                    throw t
                                }
                            }
                        }
                    }
                    workers.awaitAll()
                }

                outContainer.delete()
                BufferedOutputStream(FileOutputStream(outContainer), 256 * 1024).use { bos ->
                    if (initBytes != null) {
                        bos.write(initBytes)
                    }
                    val copyBuf = ByteArray(128 * 1024)
                    for (p in 0 until packCount) {
                        ensureActive()
                        val pStart = p * PACK_SIZE
                        val pEnd = minOf(segs.size, pStart + PACK_SIZE)
                        val pExpected = pEnd - pStart
                        if (bucketState.get(p) != 2) {
                            compactBucketIntoPack(workDir, prefix, "bin", p, segs.size, bucketState)
                        }
                        val packFile = packFileOf(workDir, prefix, p)
                        val meta = readValidPackMeta(packFile, pStart, pExpected)
                        if (meta != null) {
                            RandomAccessFile(packFile, "r").use { raf ->
                                raf.seek(meta.entries.first().offset)
                                var rem = meta.totalPayloadBytes
                                while (rem > 0L) {
                                    val r = raf.read(copyBuf, 0, minOf(copyBuf.size.toLong(), rem).toInt())
                                    if (r <= 0) break
                                    bos.write(copyBuf, 0, r)
                                    rem -= r.toLong()
                                }
                            }
                            packFile.delete()
                        } else {
                            for (i in pStart until pEnd) {
                                val segFile = File(workDir, String.format("%s_%05d.bin", prefix, i))
                                segFile.inputStream().use { it.copyTo(bos, 128 * 1024) }
                                segFile.delete()
                                File(workDir, String.format("%s_%05d.done", prefix, i)).delete()
                            }
                        }
                    }
                    bos.flush()
                }
            }
        }

        var completedCleanly = false
        try {
            emitProgress(0L, isMuxing = false)
            if (videoRawDone.exists() && videoRawFile.exists() && videoRawFile.length() > 0L) {
                completedSegs.addAndGet(totalVideoSegs)
                downloadedBytes.addAndGet(videoRawFile.length())
                emitProgress(0L, isMuxing = false)
            } else {
                videoRawDone.delete()
                fetchTrackToContinuousContainer("vseg", videoInitUrl, videoSegments, videoRawFile)
                videoRawDone.writeText("1")
            }

            if (audioRawFile != null && totalAudioSegs > 0) {
                if (audioRawDone.exists() && audioRawFile.exists() && audioRawFile.length() > 0L) {
                    completedSegs.addAndGet(totalAudioSegs)
                    downloadedBytes.addAndGet(audioRawFile.length())
                    emitProgress(0L, isMuxing = false)
                } else {
                    audioRawDone.delete()
                    activeHint.set(tr("正在同步独立音频流...", "Syncing separate audio track..."))
                    emitProgress(0L, isMuxing = false)
                    fetchTrackToContinuousContainer("aseg", audioInitUrl, audioSegments, audioRawFile)
                    audioRawDone.writeText("1")
                }
            }

            activeHint.set(tr("正在无损混流封装音视频 MP4...", "Remuxing audio & video into MP4..."))
            emitProgress(0L, isMuxing = true)

            remuxTracksToStandardMp4(
                videoFile = videoRawFile,
                videoIsFmp4 = (videoInitUrl != null),
                audioFile = audioRawFile,
                outputMp4 = partMp4
            )

            finalTarget.delete()
            if (!partMp4.renameTo(finalTarget)) {
                partMp4.copyTo(finalTarget, overwrite = true)
                partMp4.delete()
            }
            if (staleSiblingTs.exists() && finalTarget.extension.equals("mp4", ignoreCase = true)) {
                staleSiblingTs.delete()
            }
            scanMedia(context, finalTarget)
            completedCleanly = true
            finalTarget
        } catch (ce: CancellationException) {
            partMp4.delete()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    private data class ProbedMedia3Track(
        val trackId: Int,
        val format: Format,
        val minPtsUs: Long
    )

    private object NoOpTrackOutput : TrackOutput {
        private val scratch = ByteArray(16 * 1024)
        override fun format(format: Format) {}
        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            val toRead = minOf(length, scratch.size)
            val r = input.read(scratch, 0, toRead)
            if (r == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            return r
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }
        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {}
    }

    private class BufferedRafDataReader(
        private val raf: RandomAccessFile,
        bufSize: Int = 256 * 1024
    ) : DataReader {
        private val buf = ByteArray(bufSize)
        private var bufStartOffset = 0L
        private var bufPos = 0
        private var bufLen = 0
        private var logicalPos = 0L
        private var rafPos = -1L

        fun seek(newPos: Long) {
            val bufEnd = bufStartOffset + bufLen
            if (bufLen > 0 && newPos >= bufStartOffset && newPos <= bufEnd) {
                bufPos = (newPos - bufStartOffset).toInt()
                logicalPos = newPos
            } else {
                bufPos = 0
                bufLen = 0
                logicalPos = newPos
            }
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length <= 0) return 0
            if (bufPos >= bufLen) {
                if (length >= buf.size) {
                    if (rafPos != logicalPos) {
                        raf.seek(logicalPos)
                    }
                    val direct = raf.read(target, offset, length)
                    if (direct <= 0) return C.RESULT_END_OF_INPUT
                    logicalPos += direct
                    rafPos = logicalPos
                    return direct
                }
                if (rafPos != logicalPos) {
                    raf.seek(logicalPos)
                }
                val filled = raf.read(buf, 0, buf.size)
                if (filled <= 0) return C.RESULT_END_OF_INPUT
                bufStartOffset = logicalPos
                bufPos = 0
                bufLen = filled
                rafPos = logicalPos + filled
            }
            val toCopy = minOf(length, bufLen - bufPos)
            System.arraycopy(buf, bufPos, target, offset, toCopy)
            bufPos += toCopy
            logicalPos += toCopy
            return toCopy
        }
    }

    private data class TrackMuxSpec(
        val sourceTrackId: Int,
        val muxTrackIndex: Int,
        val minPtsUs: Long,
        val forceMonotonicPts: Boolean
    )

    private class MuxingTrackOutput(
        private val muxer: MediaMuxer,
        private val muxTrackIndex: Int,
        private val minPtsUs: Long,
        private val forceMonotonicPts: Boolean
    ) : TrackOutput {
        private var pending = ByteArray(512 * 1024)
        private var pendingBuf = ByteBuffer.wrap(pending)
        private var pendingLen = 0
        private val bufferInfo = MediaCodec.BufferInfo()
        private var lastPtsUs = -1L
        var writtenSamples = 0
            private set

        private fun ensureCapacity(extra: Int) {
            val needed = pendingLen + extra
            if (needed <= pending.size) return
            var newCap = pending.size * 2
            while (newCap < needed) newCap *= 2
            pending = pending.copyOf(newCap)
            pendingBuf = ByteBuffer.wrap(pending)
        }

        override fun format(format: Format) {}

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            ensureCapacity(length)
            val r = input.read(pending, pendingLen, length)
            if (r == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            pendingLen += r
            return r
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            ensureCapacity(length)
            data.readBytes(pending, pendingLen, length)
            pendingLen += length
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {
            if (size <= 0) {
                pendingLen = offset.coerceIn(0, pendingLen)
                return
            }
            val sampleStart = (pendingLen - size - offset).coerceAtLeast(0)
            val safeSize = size.coerceAtMost(pendingLen - sampleStart)
            if (safeSize > 0) {
                var ptsUs = if (timeUs != C.TIME_UNSET && timeUs >= 0L) {
                    (timeUs - minPtsUs).coerceAtLeast(0L)
                } else {
                    (lastPtsUs + 33_333L).coerceAtLeast(0L)
                }
                if (forceMonotonicPts && ptsUs <= lastPtsUs) {
                    ptsUs = lastPtsUs + 1000L
                }
                if (ptsUs > lastPtsUs) {
                    lastPtsUs = ptsUs
                }
                val muxFlags = if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                pendingBuf.clear()
                bufferInfo.set(sampleStart, safeSize, ptsUs, muxFlags)
                muxer.writeSampleData(muxTrackIndex, pendingBuf, bufferInfo)
                writtenSamples++
            }

            if (offset > 0 && pendingLen >= offset) {
                System.arraycopy(pending, pendingLen - offset, pending, 0, offset)
                pendingLen = offset
            } else {
                pendingLen = 0
            }
        }
    }

    private fun openSniffedMedia3Extractor(
        reader: BufferedRafDataReader,
        fileLen: Long
    ): Pair<Extractor, DefaultExtractorInput> {
        reader.seek(0L)
        val input = DefaultExtractorInput(reader, 0L, fileLen)
        val candidates = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .createExtractors()
        for (ext in candidates) {
            input.resetPeekPosition()
            val ok = try {
                ext.sniff(input)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                input.resetPeekPosition()
                return ext to input
            } else {
                try { ext.release() } catch (_: Throwable) {}
            }
        }
        throw IllegalStateException("未识别的流媒体容器格式 ($fileLen bytes)")
    }

    private fun probeMedia3AllTracks(file: File, maxSamplesPerTrack: Int = 24): List<ProbedMedia3Track> {
        if (!file.exists() || file.length() <= 0L) return emptyList()
        var extractor: Extractor? = null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                val reader = BufferedRafDataReader(raf)
                val (ext, initialInput) = openSniffedMedia3Extractor(reader, fileLen)
                extractor = ext

                val formats = LinkedHashMap<Int, Format>()
                val sampleTimesByTrack = HashMap<Int, MutableList<Long>>()
                var tracksEnded = false

                ext.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        return object : TrackOutput {
                            private val scratch = ByteArray(32 * 1024)
                            override fun format(format: Format) {
                                formats[id] = format
                            }
                            override fun sampleData(
                                input: DataReader,
                                length: Int,
                                allowEndOfInput: Boolean,
                                sampleDataPart: Int
                            ): Int {
                                val r = input.read(scratch, 0, minOf(length, scratch.size))
                                if (r == C.RESULT_END_OF_INPUT) {
                                    if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                                    throw EOFException()
                                }
                                return r
                            }
                            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                                data.skipBytes(length)
                            }
                            override fun sampleMetadata(
                                timeUs: Long,
                                flags: Int,
                                size: Int,
                                offset: Int,
                                cryptoData: TrackOutput.CryptoData?
                            ) {
                                if (timeUs != C.TIME_UNSET && timeUs >= 0L) {
                                    sampleTimesByTrack.getOrPut(id) { ArrayList() }.add(timeUs)
                                }
                            }
                        }
                    }
                    override fun endTracks() {
                        tracksEnded = true
                    }
                    override fun seekMap(seekMap: SeekMap) {}
                })

                var curInput = initialInput
                val posHolder = PositionHolder()
                var steps = 0
                while (steps < 600) {
                    val res = ext.read(curInput, posHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        reader.seek(posHolder.position)
                        curInput = DefaultExtractorInput(reader, posHolder.position, fileLen)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                    if (tracksEnded && formats.isNotEmpty()) {
                        val allCollected = formats.keys.all { tid ->
                            val mime = formats[tid]?.sampleMimeType.orEmpty()
                            (!mime.startsWith("video/") && !mime.startsWith("audio/")) ||
                                (sampleTimesByTrack[tid]?.size ?: 0) >= maxSamplesPerTrack
                        }
                        if (allCollected) break
                    }
                    steps++
                }

                formats.entries.map { (tid, fmt) ->
                    val minPts = sampleTimesByTrack[tid]?.minOrNull()?.coerceAtLeast(0L) ?: 0L
                    ProbedMedia3Track(tid, fmt, minPts)
                }
            }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun buildMuxerMediaFormat(format: Format, isVideo: Boolean): MediaFormat {
        val mime = format.sampleMimeType ?: throw IllegalStateException("缺失轨道编码格式")
        return if (isVideo) {
            val w = if (format.width > 0) format.width else 1280
            val h = if (format.height > 0) format.height else 720
            MediaFormat.createVideoFormat(mime, w, h).apply {
                val fps = if (format.frameRate > 0f) format.frameRate.toInt().coerceIn(1, 240) else 30
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (format.bitrate > 0) setInteger(MediaFormat.KEY_BIT_RATE, format.bitrate)
                if (format.rotationDegrees > 0) setInteger(MediaFormat.KEY_ROTATION, format.rotationDegrees)
                format.initializationData.forEachIndexed { idx, raw ->
                    if (raw.isNotEmpty()) {
                        val hasStartCode = raw.size >= 4 && raw[0] == 0.toByte() && raw[1] == 0.toByte() &&
                            (raw[2] == 1.toByte() || (raw[2] == 0.toByte() && raw[3] == 1.toByte()))
                        val csd = if (!hasStartCode && (mime == MediaFormat.MIMETYPE_VIDEO_AVC || mime == MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                            prependStartCode(raw)
                        } else {
                            raw
                        }
                        setByteBuffer("csd-$idx", ByteBuffer.wrap(csd))
                    }
                }
            }
        } else {
            val sr = if (format.sampleRate > 0) format.sampleRate else 44100
            val ch = if (format.channelCount > 0) format.channelCount else 2
            MediaFormat.createAudioFormat(mime, sr, ch).apply {
                if (format.bitrate > 0) setInteger(MediaFormat.KEY_BIT_RATE, format.bitrate)
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
                format.initializationData.forEachIndexed { idx, raw ->
                    if (raw.isNotEmpty()) {
                        setByteBuffer("csd-$idx", ByteBuffer.wrap(raw))
                    }
                }
            }
        }
    }

    private fun copyMedia3TracksToMuxer(
        sourceFile: File,
        specs: List<TrackMuxSpec>,
        muxer: MediaMuxer
    ): Map<Int, Int> {
        if (specs.isEmpty()) return emptyMap()
        var extractor: Extractor? = null
        return try {
            RandomAccessFile(sourceFile, "r").use { raf ->
                val fileLen = raf.length()
                val reader = BufferedRafDataReader(raf)
                val (ext, initialInput) = openSniffedMedia3Extractor(reader, fileLen)
                extractor = ext
                val outputsByTrackId = HashMap<Int, MuxingTrackOutput>(specs.size)
                for (spec in specs) {
                    outputsByTrackId[spec.sourceTrackId] = MuxingTrackOutput(
                        muxer = muxer,
                        muxTrackIndex = spec.muxTrackIndex,
                        minPtsUs = spec.minPtsUs,
                        forceMonotonicPts = spec.forceMonotonicPts
                    )
                }

                ext.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        return outputsByTrackId[id] ?: NoOpTrackOutput
                    }
                    override fun endTracks() {}
                    override fun seekMap(seekMap: SeekMap) {}
                })

                var curInput = initialInput
                val posHolder = PositionHolder()
                while (true) {
                    val res = ext.read(curInput, posHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        reader.seek(posHolder.position)
                        curInput = DefaultExtractorInput(reader, posHolder.position, fileLen)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                }
                outputsByTrackId.mapValues { it.value.writtenSamples }
            }
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    /**
     * In-process Media3 Extractor -> MediaMuxer lossless remuxer.
     * Completely bypasses Android OS `MediaExtractor` (`libmp4extractor.so`), avoiding native
     * `MPEG4Source::fragmentedRead` SIGABRT crashes on Twitter/X GPAC CMAF (`iso6`/`cmf2`) streams!
     */
    private fun remuxTracksToStandardMp4(
        videoFile: File,
        videoIsFmp4: Boolean,
        audioFile: File?,
        outputMp4: File
    ) {
        val videoContainerTracks = probeMedia3AllTracks(videoFile)
        val videoProbed = videoContainerTracks.firstOrNull { it.format.sampleMimeType?.startsWith("video/") == true }
            ?: throw IllegalStateException("视频轨道解析失败 (${videoFile.length()}B)")

        val externalAudioProbed = if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
            probeMedia3AllTracks(audioFile).firstOrNull { it.format.sampleMimeType?.startsWith("audio/") == true }
        } else null

        val audioSourceFile: File?
        val audioProbed: ProbedMedia3Track?
        if (externalAudioProbed != null && audioFile != null) {
            audioSourceFile = audioFile
            audioProbed = externalAudioProbed
        } else {
            val embedded = videoContainerTracks.firstOrNull { it.format.sampleMimeType?.startsWith("audio/") == true }
            audioSourceFile = if (embedded != null) videoFile else null
            audioProbed = embedded
        }

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val m = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val muxV = m.addTrack(buildMuxerMediaFormat(videoProbed.format, isVideo = true))
            val muxA = if (audioProbed != null) {
                runCatching { m.addTrack(buildMuxerMediaFormat(audioProbed.format, isVideo = false)) }.getOrDefault(-1)
            } else -1

            m.start()
            muxerStarted = true

            val sameContainerAudio = muxA >= 0 && audioProbed != null && audioSourceFile == videoFile
            val primarySpecs = buildList {
                add(TrackMuxSpec(videoProbed.trackId, muxV, videoProbed.minPtsUs, !videoIsFmp4))
                if (sameContainerAudio && audioProbed != null) {
                    add(TrackMuxSpec(audioProbed.trackId, muxA, audioProbed.minPtsUs, true))
                }
            }
            val primaryWritten = copyMedia3TracksToMuxer(videoFile, primarySpecs, m)
            if ((primaryWritten[videoProbed.trackId] ?: 0) <= 0) {
                throw IllegalStateException("未读取到有效视频帧")
            }

            if (!sameContainerAudio && muxA >= 0 && audioProbed != null && audioSourceFile != null) {
                copyMedia3TracksToMuxer(
                    sourceFile = audioSourceFile,
                    specs = listOf(TrackMuxSpec(audioProbed.trackId, muxA, audioProbed.minPtsUs, true)),
                    muxer = m
                )
            }

            m.stop()
            muxerStarted = false
            m.release()
            muxer = null
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun sanitizeLegacySourceUrl(rawUrl: String): String {
        // Automatically heal any previously queued CCTV h5e / enc / enc2 URL!
        val cctvMatch = CCTV_LEGACY_URL_REGEX.find(rawUrl)
        if (cctvMatch != null) {
            return "https://newcntv.qcloudcdn.com/asp/hls/${cctvMatch.groupValues[1].substringBefore('?')}"
        }
        return rawUrl
    }

    private suspend fun downloadHlsSlidingWindowMp4(
        context: Context,
        task: DownloadTask,
        concurrency: Int,
        concurrencyProvider: () -> Int,
        autoRateLimitHeal: Boolean,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        var playlistUrl = sanitizeLegacySourceUrl(task.sourceUrl)
        var playlistText = fetchStringWithRetry(playlistUrl, headers)

        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            playlistUrl = sanitizeLegacySourceUrl(pickBestVariantUrl(playlistUrl, playlistText))
            playlistText = fetchStringWithRetry(playlistUrl, headers)
        }

        val (initMapUrl, segments) = parseMediaPlaylist(playlistUrl, playlistText)
        if (segments.isEmpty()) {
            throw IllegalStateException("未在 M3U8 中解析到有效视频分片")
        }

        val totalSegs = segments.size
        val packCount = (totalSegs + PACK_SIZE - 1) / PACK_SIZE
        val bucketReady = AtomicIntegerArray(packCount)
        val bucketState = AtomicIntegerArray(packCount) // 0=open, 1=compacting, 2=packed

        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()
        workDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) f.delete()
        }

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val fallbackTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts.part")
        partMp4.delete()
        fallbackTs.delete()

        // Fast O(packCount) resume scan over 64-segment indexed packs + fallback scan for active/legacy buckets
        val missingIndices = ArrayList<Int>(totalSegs)
        var initialCachedSegs = 0
        var initialCachedBytes = 0L
        for (p in 0 until packCount) {
            val pStart = p * PACK_SIZE
            val pEnd = minOf(totalSegs, pStart + PACK_SIZE)
            val pExpected = pEnd - pStart
            val packFile = packFileOf(workDir, "seg", p)
            val meta = readValidPackMeta(packFile, pStart, pExpected)
            if (meta != null) {
                bucketReady.set(p, pExpected)
                bucketState.set(p, 2)
                deleteScatteredBucketFiles(workDir, "seg", "ts", pStart, pEnd)
                initialCachedSegs += pExpected
                initialCachedBytes += meta.totalPayloadBytes
            } else {
                packFile.delete()
                var readyInBucket = 0
                for (i in pStart until pEnd) {
                    val segFile = File(workDir, String.format("seg_%05d.ts", i))
                    val len = if (segFile.exists()) segFile.length() else 0L
                    if (len > 0L) {
                        readyInBucket++
                        initialCachedSegs++
                        initialCachedBytes += len
                    } else {
                        missingIndices.add(i)
                    }
                }
                bucketReady.set(p, readyInBucket)
                if (readyInBucket == pExpected) {
                    compactBucketIntoPack(workDir, "seg", "ts", p, totalSegs, bucketState)
                }
            }
        }

        val completedSegs = AtomicInteger(initialCachedSegs)
        val downloadedBytes = AtomicLong(initialCachedBytes)
        val activeHint = AtomicReference("")

        fun emitProgress(netDelta: Long, isMuxing: Boolean = false) {
            val done = completedSegs.get()
            val dl = downloadedBytes.get()
            val estTotal = when {
                done >= totalSegs -> dl
                done >= 3 -> (dl * totalSegs) / done.coerceAtLeast(1)
                else -> task.totalBytes
            }
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), isMuxing)
        }

        emitProgress(0L, isMuxing = false)

        val allDownloaded = CompletableDeferred<Unit>()
        if (missingIndices.isEmpty()) {
            allDownloaded.complete(Unit)
        }
        val workQueue = SegmentWorkQueue(missingIndices, allDownloaded)
        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitProgress(0L, isMuxing = false)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        var completedCleanly = false
        try {
            val initMapBytes: ByteArray? = if (initMapUrl != null) {
                fetchBytesWithRetry(initMapUrl, headers, allowRateLimitThrow = false)
            } else null

            if (missingIndices.isNotEmpty()) {
                val maxPoolWorkers = 32.coerceAtMost(totalSegs)
                val workers = (0 until maxPoolWorkers).map { workerId ->
                    async(Dispatchers.IO) {
                        while (!allDownloaded.isCompleted) {
                            ensureActive()
                            val activeLimit = coordinator.effectiveConcurrency(totalSegs)
                            if (workerId >= activeLimit) {
                                withTimeoutOrNull(250L) { allDownloaded.await() }
                                continue
                            }

                            val reqEpoch = coordinator.awaitTurnAndGetEpoch()
                            if (workerId >= coordinator.effectiveConcurrency(totalSegs)) {
                                continue
                            }

                            val idx = workQueue.claimNext()
                            if (idx == null) {
                                withTimeoutOrNull(200L) { allDownloaded.await() }
                                continue
                            }

                            try {
                                val spec = segments[idx]
                                val segFile = File(workDir, String.format("seg_%05d.ts", idx))
                                val tmpSegFile = File(workDir, String.format("seg_%05d.tmp", idx))

                                val validated = fetchValidatedSegmentPayload(
                                    spec = spec,
                                    headers = headers,
                                    keyCache = keyCache,
                                    isFmp4 = (initMapBytes != null),
                                    isAudioOnly = false,
                                    allowRateLimitThrow = true
                                )

                                val writtenLen: Int
                                if (initMapBytes != null) {
                                    FileOutputStream(tmpSegFile).use { fos ->
                                        fos.write(initMapBytes)
                                        fos.write(validated.rawBytes, validated.offset, validated.length)
                                    }
                                    writtenLen = validated.length
                                } else {
                                    writtenLen = validated.length
                                    FileOutputStream(tmpSegFile).use { fos ->
                                        fos.write(validated.rawBytes, validated.offset, writtenLen)
                                    }
                                }
                                segFile.delete()
                                if (!tmpSegFile.renameTo(segFile)) {
                                    tmpSegFile.copyTo(segFile, overwrite = true)
                                    tmpSegFile.delete()
                                }

                                val p = idx / PACK_SIZE
                                val pExpected = minOf(totalSegs, (p + 1) * PACK_SIZE) - p * PACK_SIZE
                                if (bucketReady.incrementAndGet(p) == pExpected) {
                                    withContext(NonCancellable) {
                                        compactBucketIntoPack(workDir, "seg", "ts", p, totalSegs, bucketState)
                                    }
                                }

                                coordinator.onSegmentSuccess()
                                completedSegs.incrementAndGet()
                                downloadedBytes.addAndGet(writtenLen.toLong())
                                workQueue.markCompleted()
                                emitProgress(writtenLen.toLong(), isMuxing = false)
                            } catch (ce: CancellationException) {
                                workQueue.requeue(idx)
                                throw ce
                            } catch (rle: HttpStatusException) {
                                workQueue.requeue(idx)
                                if (autoRateLimitHeal &&
                                    (rle.code == 403 || rle.code == 429 || rle.code == 503) &&
                                    coordinator.onRateLimited(reqEpoch, rle.retryAfterMs)
                                ) {
                                    // Requeued cleanly; worker 0 will probe after shared cooldown while workers 1..N sleep!
                                    continue
                                }
                                throw rle
                            } catch (t: Throwable) {
                                workQueue.requeue(idx)
                                throw t
                            }
                        }
                    }
                }
                workers.awaitAll()
            }

            // Phase 2: All 64-segment packs are ready! Mux pack-by-pack with whole-pack fast path,
            // per-segment offset fallback + single-segment network rescue, and progressive pack deletion.
            activeHint.set(tr("分卷已全部就绪，正在按卷高速合成 MP4...", "Muxing packed segments into MP4..."))
            emitProgress(0L, isMuxing = true)

            val resultFile = withContext(Dispatchers.IO) {
                var muxer: MediaMuxer? = null
                var muxerStarted = false
                var muxVideoTrack = -1
                var muxAudioTrack = -1
                var useFallbackTs = false
                var fallbackOut: BufferedOutputStream? = null

                var originPtsUs: Long? = null
                var discontinuityOffsetUs = 0L
                var prevSegEndUs = 0L
                var lastWrittenVideoPtsUs = -1L
                var lastWrittenAudioPtsUs = -1L
                val sampleBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                val ptsScratch = ByteArray(128 * 1024)
                val copyBuf = ByteArray(128 * 1024)

                fun readPtsFromRaf(raf: RandomAccessFile, offset: Long, length: Int): MpegTsSanitizer.SegmentFirstPts {
                    if (initMapBytes != null) return MpegTsSanitizer.SegmentFirstPts(null, null)
                    val toRead = minOf(length, ptsScratch.size)
                    if (toRead <= 0) return MpegTsSanitizer.SegmentFirstPts(null, null)
                    raf.seek(offset)
                    var total = 0
                    while (total < toRead) {
                        val r = raf.read(ptsScratch, total, toRead - total)
                        if (r <= 0) break
                        total += r
                    }
                    return MpegTsSanitizer.extractFirstPtsUs(ptsScratch, 0, total)
                }

                suspend fun rescueAndMuxSingleSegment(
                    segIdx: Int,
                    isFirstOverall: Boolean,
                    skipV: Long,
                    skipA: Long
                ): MuxOutcome {
                    val spec = segments[segIdx]
                    activeHint.set(tr("分片 #$segIdx 损坏，正在定点重拉补救...", "Repairing segment #$segIdx..."))
                    emitProgress(0L, isMuxing = true)
                    val rescueFile = File(workDir, "rescue_$segIdx.ts")
                    return try {
                        val validated = fetchValidatedSegmentPayload(
                            spec = spec,
                            headers = headers,
                            keyCache = keyCache,
                            isFmp4 = (initMapBytes != null),
                            isAudioOnly = false,
                            allowRateLimitThrow = false
                        )
                        FileOutputStream(rescueFile).use { fos ->
                            if (initMapBytes != null) fos.write(initMapBytes)
                            fos.write(validated.rawBytes, validated.offset, validated.length)
                        }
                        val ptsInfo = if (initMapBytes != null) {
                            MpegTsSanitizer.SegmentFirstPts(null, null)
                        } else {
                            MpegTsSanitizer.extractFirstPtsUs(
                                validated.rawBytes,
                                validated.offset,
                                validated.offset + validated.length
                            )
                        }
                        muxDataSourceRange(
                            file = rescueFile,
                            fd = null,
                            fdOffset = 0L,
                            fdLength = 0L,
                            firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                            firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                            expectedDurationUs = spec.durationUs,
                            forceDiscontinuity = spec.discontinuity,
                            isFirstSegment = isFirstOverall,
                            skipUpToVideoPtsUs = skipV,
                            skipUpToAudioPtsUs = skipA,
                            partMp4 = partMp4,
                            getMuxer = { muxer },
                            setMuxer = { m, vTrack, aTrack ->
                                muxer = m
                                muxVideoTrack = vTrack
                                muxAudioTrack = aTrack
                                muxerStarted = true
                            },
                            muxVideoTrack = { muxVideoTrack },
                            muxAudioTrack = { muxAudioTrack },
                            sampleBuf = sampleBuf,
                            bufferInfo = bufferInfo,
                            getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                            setTimeline = { orig, disc, endUs ->
                                originPtsUs = orig
                                discontinuityOffsetUs = disc
                                prevSegEndUs = endUs
                            },
                            getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                            setLastPts = { vPts, aPts ->
                                lastWrittenVideoPtsUs = vPts
                                lastWrittenAudioPtsUs = aPts
                            }
                        )
                    } catch (_: Throwable) {
                        MuxOutcome.CORRUPT_OR_EMPTY
                    } finally {
                        rescueFile.delete()
                    }
                }

                try {
                    for (p in 0 until packCount) {
                        ensureActive()
                        val pStart = p * PACK_SIZE
                        val pEnd = minOf(totalSegs, pStart + PACK_SIZE)
                        val pExpected = pEnd - pStart
                        if (bucketState.get(p) != 2) {
                            compactBucketIntoPack(workDir, "seg", "ts", p, totalSegs, bucketState)
                        }
                        val packFile = packFileOf(workDir, "seg", p)
                        val meta = readValidPackMeta(packFile, pStart, pExpected)

                        if (meta != null) {
                            RandomAccessFile(packFile, "r").use { raf ->
                                if (!useFallbackTs) {
                                    var packHandledCleanly = false
                                    var skipVideoUpTo = -1L
                                    var skipAudioUpTo = -1L

                                    val hasDiscInPack = (pStart until pEnd).any { segments[it].discontinuity }
                                    val packDurationUs = (pStart until pEnd).sumOf { segments[it].durationUs }

                                    if (!hasDiscInPack && initMapBytes == null && meta.entries.size > 1) {
                                        val firstPts = readPtsFromRaf(raf, meta.entries.first().offset, meta.entries.first().length)
                                        val lastPts = readPtsFromRaf(raf, meta.entries.last().offset, meta.entries.last().length)
                                        val fv = firstPts.firstVideoPtsUs
                                        val lv = lastPts.firstVideoPtsUs
                                        val timelineContinuous = if (fv != null && lv != null && lv >= fv) {
                                            if (originPtsUs == null) {
                                                true
                                            } else {
                                                val rel0 = fv - originPtsUs!! + discontinuityOffsetUs
                                                rel0 >= prevSegEndUs - 5_000_000L && rel0 <= prevSegEndUs + 60_000_000L
                                            }
                                        } else false

                                        if (timelineContinuous) {
                                            val beforeOriginPts = originPtsUs
                                            val beforeDiscOffset = discontinuityOffsetUs
                                            val beforeEndUs = prevSegEndUs
                                            val fastOutcome = muxDataSourceRange(
                                                file = null,
                                                fd = raf.fd,
                                                fdOffset = meta.entries.first().offset,
                                                fdLength = meta.totalPayloadBytes,
                                                firstVideoPtsUs = firstPts.firstVideoPtsUs,
                                                firstAudioPtsUs = firstPts.firstAudioPtsUs,
                                                expectedDurationUs = packDurationUs,
                                                forceDiscontinuity = false,
                                                isFirstSegment = (p == 0),
                                                skipUpToVideoPtsUs = -1L,
                                                skipUpToAudioPtsUs = -1L,
                                                partMp4 = partMp4,
                                                getMuxer = { muxer },
                                                setMuxer = { m, vTrack, aTrack ->
                                                    muxer = m
                                                    muxVideoTrack = vTrack
                                                    muxAudioTrack = aTrack
                                                    muxerStarted = true
                                                },
                                                muxVideoTrack = { muxVideoTrack },
                                                muxAudioTrack = { muxAudioTrack },
                                                sampleBuf = sampleBuf,
                                                bufferInfo = bufferInfo,
                                                getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                                                setTimeline = { orig, disc, endUs ->
                                                    originPtsUs = orig
                                                    discontinuityOffsetUs = disc
                                                    prevSegEndUs = endUs
                                                },
                                                getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                                                setLastPts = { vPts, aPts ->
                                                    lastWrittenVideoPtsUs = vPts
                                                    lastWrittenAudioPtsUs = aPts
                                                }
                                            )
                                            val minExpectedGainUs = minOf(packDurationUs * 6L / 10L, (packDurationUs - 3_000_000L).coerceAtLeast(0L))
                                            if (fastOutcome == MuxOutcome.OK && (prevSegEndUs - beforeEndUs) >= minExpectedGainUs) {
                                                packHandledCleanly = true
                                            } else {
                                                skipVideoUpTo = lastWrittenVideoPtsUs
                                                skipAudioUpTo = lastWrittenAudioPtsUs
                                                originPtsUs = beforeOriginPts
                                                discontinuityOffsetUs = beforeDiscOffset
                                                prevSegEndUs = beforeEndUs
                                            }
                                        }
                                    }

                                    if (!packHandledCleanly) {
                                        for (entry in meta.entries) {
                                            ensureActive()
                                            val idx = entry.segIdx
                                            val spec = segments[idx]
                                            val ptsInfo = readPtsFromRaf(raf, entry.offset, entry.length)
                                            var outcome = muxDataSourceRange(
                                                file = null,
                                                fd = raf.fd,
                                                fdOffset = entry.offset,
                                                fdLength = entry.length.toLong(),
                                                firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                                                firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                                                expectedDurationUs = spec.durationUs,
                                                forceDiscontinuity = spec.discontinuity,
                                                isFirstSegment = (idx == 0 && !muxerStarted),
                                                skipUpToVideoPtsUs = skipVideoUpTo,
                                                skipUpToAudioPtsUs = skipAudioUpTo,
                                                partMp4 = partMp4,
                                                getMuxer = { muxer },
                                                setMuxer = { m, vTrack, aTrack ->
                                                    muxer = m
                                                    muxVideoTrack = vTrack
                                                    muxAudioTrack = aTrack
                                                    muxerStarted = true
                                                },
                                                muxVideoTrack = { muxVideoTrack },
                                                muxAudioTrack = { muxAudioTrack },
                                                sampleBuf = sampleBuf,
                                                bufferInfo = bufferInfo,
                                                getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                                                setTimeline = { orig, disc, endUs ->
                                                    originPtsUs = orig
                                                    discontinuityOffsetUs = disc
                                                    prevSegEndUs = endUs
                                                },
                                                getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                                                setLastPts = { vPts, aPts ->
                                                    lastWrittenVideoPtsUs = vPts
                                                    lastWrittenAudioPtsUs = aPts
                                                }
                                            )

                                            if (outcome == MuxOutcome.CORRUPT_OR_EMPTY || (outcome == MuxOutcome.INIT_MUXER_FAILED && idx == 0)) {
                                                outcome = rescueAndMuxSingleSegment(idx, idx == 0 && !muxerStarted, skipVideoUpTo, skipAudioUpTo)
                                            }

                                            if (outcome == MuxOutcome.INIT_MUXER_FAILED && idx == 0) {
                                                useFallbackTs = true
                                                try { muxer?.release() } catch (_: Exception) {}
                                                muxer = null
                                                muxerStarted = false
                                                partMp4.delete()
                                                fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                                break
                                            } else if (outcome == MuxOutcome.CORRUPT_OR_EMPTY) {
                                                // Stage-3 fallback: origin server slice itself is empty/broken; bridge timeline smoothly
                                                prevSegEndUs += spec.durationUs
                                            }
                                        }
                                    }
                                }

                                if (useFallbackTs) {
                                    raf.seek(meta.entries.first().offset)
                                    var rem = meta.totalPayloadBytes
                                    while (rem > 0L) {
                                        val r = raf.read(copyBuf, 0, minOf(copyBuf.size.toLong(), rem).toInt())
                                        if (r <= 0) break
                                        fallbackOut!!.write(copyBuf, 0, r)
                                        rem -= r.toLong()
                                    }
                                }
                            }
                            // Progressive volume release ("逐卷释放封装"): free this 64-segment pack immediately!
                            packFile.delete()
                        } else {
                            // Fallback if a bucket remained as individual files (e.g. tight space prevented temp pack)
                            for (idx in pStart until pEnd) {
                                ensureActive()
                                val spec = segments[idx]
                                val segFile = File(workDir, String.format("seg_%05d.ts", idx))
                                if (!segFile.exists() || segFile.length() <= 0L) {
                                    File(workDir, String.format("seg_%05d.done", idx)).delete()
                                    val rescued = rescueAndMuxSingleSegment(idx, idx == 0 && !muxerStarted, -1L, -1L)
                                    if (rescued == MuxOutcome.CORRUPT_OR_EMPTY && idx > 0) {
                                        prevSegEndUs += spec.durationUs
                                        continue
                                    } else if (rescued != MuxOutcome.OK) {
                                        throw IllegalStateException("分片 #$idx 缓存缺失，请点继续补齐")
                                    }
                                    continue
                                }

                                if (!useFallbackTs) {
                                    val ptsInfo = if (initMapBytes != null) {
                                        MpegTsSanitizer.SegmentFirstPts(null, null)
                                    } else {
                                        var readTotal = 0
                                        segFile.inputStream().use { ins ->
                                            while (readTotal < ptsScratch.size) {
                                                val r = ins.read(ptsScratch, readTotal, ptsScratch.size - readTotal)
                                                if (r <= 0) break
                                                readTotal += r
                                            }
                                        }
                                        MpegTsSanitizer.extractFirstPtsUs(ptsScratch, 0, readTotal)
                                    }
                                    var outcome = muxDataSourceRange(
                                        file = segFile,
                                        fd = null,
                                        fdOffset = 0L,
                                        fdLength = 0L,
                                        firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                                        firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                                        expectedDurationUs = spec.durationUs,
                                        forceDiscontinuity = spec.discontinuity,
                                        isFirstSegment = (idx == 0 && !muxerStarted),
                                        skipUpToVideoPtsUs = -1L,
                                        skipUpToAudioPtsUs = -1L,
                                        partMp4 = partMp4,
                                        getMuxer = { muxer },
                                        setMuxer = { m, vTrack, aTrack ->
                                            muxer = m
                                            muxVideoTrack = vTrack
                                            muxAudioTrack = aTrack
                                            muxerStarted = true
                                        },
                                        muxVideoTrack = { muxVideoTrack },
                                        muxAudioTrack = { muxAudioTrack },
                                        sampleBuf = sampleBuf,
                                        bufferInfo = bufferInfo,
                                        getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                                        setTimeline = { orig, disc, endUs ->
                                            originPtsUs = orig
                                            discontinuityOffsetUs = disc
                                            prevSegEndUs = endUs
                                        },
                                        getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                                        setLastPts = { vPts, aPts ->
                                            lastWrittenVideoPtsUs = vPts
                                            lastWrittenAudioPtsUs = aPts
                                        }
                                    )
                                    if (outcome != MuxOutcome.OK) {
                                        outcome = rescueAndMuxSingleSegment(idx, idx == 0 && !muxerStarted, -1L, -1L)
                                    }
                                    if (outcome == MuxOutcome.INIT_MUXER_FAILED && idx == 0) {
                                        useFallbackTs = true
                                        try { muxer?.release() } catch (_: Exception) {}
                                        muxer = null
                                        muxerStarted = false
                                        partMp4.delete()
                                        fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                    } else if (outcome == MuxOutcome.CORRUPT_OR_EMPTY) {
                                        prevSegEndUs += spec.durationUs
                                    }
                                }
                                if (useFallbackTs) {
                                    segFile.inputStream().use { input ->
                                        input.copyTo(fallbackOut!!, 128 * 1024)
                                    }
                                }
                                segFile.delete()
                                File(workDir, String.format("seg_%05d.done", idx)).delete()
                            }
                        }

                        val muxPct = ((pEnd) * 100) / totalSegs
                        activeHint.set(tr("正在按卷高速封装 MP4 ($muxPct%)...", "Muxing MP4 ($muxPct%)..."))
                        emitProgress(0L, isMuxing = true)
                    }

                    val out = if (useFallbackTs) {
                        fallbackOut?.flush()
                        fallbackOut?.close()
                        fallbackOut = null
                        val finalTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
                        finalTs.delete()
                        fallbackTs.renameTo(finalTs)
                        scanMedia(context, finalTs)
                        finalTs
                    } else {
                        if (muxerStarted) {
                            muxer?.stop()
                        }
                        muxer?.release()
                        muxer = null
                        finalTarget.delete()
                        if (!partMp4.renameTo(finalTarget)) {
                            partMp4.copyTo(finalTarget, overwrite = true)
                            partMp4.delete()
                        }
                        scanMedia(context, finalTarget)
                        finalTarget
                    }
                    completedCleanly = true
                    out
                } catch (t: Throwable) {
                    try { fallbackOut?.close() } catch (_: Exception) {}
                    try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
                    try { muxer?.release() } catch (_: Exception) {}
                    throw t
                }
            }
            resultFile
        } catch (ce: CancellationException) {
            partMp4.delete()
            fallbackTs.delete()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            fallbackTs.delete()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    /**
     * Stream-Direct Mux Mode ("流式直写封装"):
     * Bounded sliding-window fetch + simultaneous MediaMuxer write + immediate `.ts` segment deletion.
     * Finishes `.mp4` the exact second the last segment downloads with zero temporary disk bloat.
     */
    private suspend fun downloadHlsStreamDirectMp4(
        context: Context,
        task: DownloadTask,
        concurrencyProvider: () -> Int,
        autoRateLimitHeal: Boolean,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        var playlistUrl = sanitizeLegacySourceUrl(task.sourceUrl)
        var playlistText = fetchStringWithRetry(playlistUrl, headers)

        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            playlistUrl = sanitizeLegacySourceUrl(pickBestVariantUrl(playlistUrl, playlistText))
            playlistText = fetchStringWithRetry(playlistUrl, headers)
        }

        val (initMapUrl, segments) = parseMediaPlaylist(playlistUrl, playlistText)
        if (segments.isEmpty()) {
            throw IllegalStateException("未在 M3U8 中解析到有效视频分片")
        }

        val totalSegs = segments.size
        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val fallbackTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts.part")
        partMp4.delete()
        fallbackTs.delete()

        val windowSemaphore = Semaphore(48)
        val allDownloaded = CompletableDeferred<Unit>()
        val readyWaiters = arrayOfNulls<CompletableDeferred<ReadySegment>>(totalSegs).also { arr ->
            for (i in 0 until totalSegs) arr[i] = CompletableDeferred()
        }
        val workQueue = SegmentWorkQueue((0 until totalSegs).toList(), allDownloaded)
        val activeHint = AtomicReference("")
        val downloadedBytes = AtomicLong(0L)
        val muxedCount = AtomicInteger(0)

        fun emitStreamProgress(netDelta: Long) {
            val done = muxedCount.get()
            val dl = downloadedBytes.get()
            val estTotal = if (done >= 3) (dl * totalSegs) / done.coerceAtLeast(1) else task.totalBytes
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), false)
        }

        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitStreamProgress(0L)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        var completedCleanly = false
        try {
            val initMapBytes: ByteArray? = if (initMapUrl != null) {
                fetchBytesWithRetry(initMapUrl, headers, allowRateLimitThrow = false)
            } else null

            val maxPoolWorkers = 32.coerceAtMost(totalSegs)
            val workers = (0 until maxPoolWorkers).map { workerId ->
                async(Dispatchers.IO) {
                    while (!allDownloaded.isCompleted) {
                        ensureActive()
                        if (workerId >= coordinator.effectiveConcurrency(totalSegs)) {
                            withTimeoutOrNull(250L) { allDownloaded.await() }
                            continue
                        }
                        val reqEpoch = coordinator.awaitTurnAndGetEpoch()
                        if (workerId >= coordinator.effectiveConcurrency(totalSegs)) continue

                        windowSemaphore.acquire()
                        val idx = workQueue.claimNext()
                        if (idx == null) {
                            windowSemaphore.release()
                            withTimeoutOrNull(200L) { allDownloaded.await() }
                            continue
                        }

                        try {
                            val spec = segments[idx]
                            val validated = fetchValidatedSegmentPayload(
                                spec = spec,
                                headers = headers,
                                keyCache = keyCache,
                                isFmp4 = (initMapBytes != null),
                                isAudioOnly = false,
                                allowRateLimitThrow = true
                            )

                            val payloadBytes: ByteArray
                            val payloadOffset: Int
                            val payloadLen: Int
                            val ptsInfo: MpegTsSanitizer.SegmentFirstPts
                            val netLen = validated.length
                            if (initMapBytes != null) {
                                val combined = ByteArray(initMapBytes.size + validated.length)
                                System.arraycopy(initMapBytes, 0, combined, 0, initMapBytes.size)
                                System.arraycopy(validated.rawBytes, validated.offset, combined, initMapBytes.size, validated.length)
                                payloadBytes = combined
                                payloadOffset = 0
                                payloadLen = combined.size
                                ptsInfo = MpegTsSanitizer.SegmentFirstPts(null, null)
                            } else {
                                payloadBytes = validated.rawBytes
                                payloadOffset = validated.offset
                                payloadLen = validated.length
                                ptsInfo = MpegTsSanitizer.extractFirstPtsUs(
                                    validated.rawBytes,
                                    validated.offset,
                                    validated.offset + validated.length
                                )
                            }

                            coordinator.onSegmentSuccess()
                            downloadedBytes.addAndGet(netLen.toLong())
                            workQueue.markCompleted()
                            emitStreamProgress(netLen.toLong())

                            readyWaiters[idx]?.complete(
                                ReadySegment(
                                    rawBytes = payloadBytes,
                                    offset = payloadOffset,
                                    byteLen = payloadLen,
                                    firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                                    firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                                    spec = spec
                                )
                            )
                        } catch (ce: CancellationException) {
                            windowSemaphore.release()
                            workQueue.requeue(idx)
                            throw ce
                        } catch (rle: HttpStatusException) {
                            windowSemaphore.release()
                            workQueue.requeue(idx)
                            if (autoRateLimitHeal &&
                                (rle.code == 403 || rle.code == 429 || rle.code == 503) &&
                                coordinator.onRateLimited(reqEpoch, rle.retryAfterMs)
                            ) {
                                continue
                            }
                            readyWaiters[idx]?.completeExceptionally(rle)
                            throw rle
                        } catch (t: Throwable) {
                            windowSemaphore.release()
                            workQueue.requeue(idx)
                            readyWaiters[idx]?.completeExceptionally(t)
                            throw t
                        }
                    }
                }
            }

            val muxJob = async(Dispatchers.IO) {
                var muxer: MediaMuxer? = null
                var muxerStarted = false
                var muxVideoTrack = -1
                var muxAudioTrack = -1
                var useFallbackTs = false
                var fallbackOut: BufferedOutputStream? = null

                var originPtsUs: Long? = null
                var discontinuityOffsetUs = 0L
                var prevSegEndUs = 0L
                var lastWrittenVideoPtsUs = -1L
                var lastWrittenAudioPtsUs = -1L
                val sampleBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                val batch = ArrayList<ReadySegment>(64)

                try {
                    var idx = 0
                    while (idx < totalSegs) {
                        ensureActive()
                        batch.clear()
                        val firstSeg = readyWaiters[idx]!!.await()
                        readyWaiters[idx] = null
                        batch.add(firstSeg)

                        // Ensure initial muxer probe sees >= 2 segments even on ultra-short (0.5s) TS slices so AAC csd-0 is never missed!
                        if (idx == 0 && totalSegs > 1 && readyWaiters[1]?.isCompleted == false) {
                            withTimeoutOrNull(150L) { readyWaiters[1]?.await() }
                        }

                        // Coalesce already-downloaded consecutive TS segments to amortize MediaExtractor IPC by up to 48x!
                        val batchFirstFv = firstSeg.firstVideoPtsUs
                        if (!useFallbackTs && initMapBytes == null && !firstSeg.spec.discontinuity && batchFirstFv != null) {
                            val timelineContinuousWithPrev = if (originPtsUs == null) {
                                true
                            } else {
                                val rel0 = batchFirstFv - originPtsUs!! + discontinuityOffsetUs
                                rel0 >= prevSegEndUs - 5_000_000L && rel0 <= prevSegEndUs + 60_000_000L
                            }
                            if (timelineContinuousWithPrev) {
                                var prevFv: Long = batchFirstFv
                                var look = idx + 1
                                while (look < totalSegs && batch.size < 48) {
                                    val def = readyWaiters[look] ?: break
                                    if (!def.isCompleted) break
                                    val cand = try {
                                        def.getCompleted()
                                    } catch (_: Throwable) {
                                        break
                                    }
                                    val nextFv = cand.firstVideoPtsUs
                                    if (cand.spec.discontinuity || nextFv == null || nextFv < prevFv || (nextFv - prevFv) > 30_000_000L) {
                                        break
                                    }
                                    readyWaiters[look] = null
                                    batch.add(cand)
                                    prevFv = nextFv
                                    look++
                                }
                            }
                        }

                        val batchStartIdx = idx
                        val batchCount = batch.size
                        try {
                            if (!useFallbackTs) {
                                var handledCleanly = false
                                var skipVideoUpTo = -1L
                                var skipAudioUpTo = -1L

                                if (batchCount > 1) {
                                    val batchDurationUs = batch.sumOf { it.spec.durationUs }
                                    val beforeOriginPts = originPtsUs
                                    val beforeDiscOffset = discontinuityOffsetUs
                                    val beforeEndUs = prevSegEndUs
                                    val fastOutcome = muxDataSourceRange(
                                        file = null,
                                        fd = null,
                                        fdOffset = 0L,
                                        fdLength = 0L,
                                        dataSource = VirtualSegmentsDataSource(batch),
                                        firstVideoPtsUs = firstSeg.firstVideoPtsUs,
                                        firstAudioPtsUs = firstSeg.firstAudioPtsUs,
                                        expectedDurationUs = batchDurationUs,
                                        forceDiscontinuity = false,
                                        isFirstSegment = (batchStartIdx == 0 && !muxerStarted),
                                        skipUpToVideoPtsUs = -1L,
                                        skipUpToAudioPtsUs = -1L,
                                        partMp4 = partMp4,
                                        getMuxer = { muxer },
                                        setMuxer = { m, vTrack, aTrack ->
                                            muxer = m
                                            muxVideoTrack = vTrack
                                            muxAudioTrack = aTrack
                                            muxerStarted = true
                                        },
                                        muxVideoTrack = { muxVideoTrack },
                                        muxAudioTrack = { muxAudioTrack },
                                        sampleBuf = sampleBuf,
                                        bufferInfo = bufferInfo,
                                        getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                                        setTimeline = { orig, disc, endUs ->
                                            originPtsUs = orig
                                            discontinuityOffsetUs = disc
                                            prevSegEndUs = endUs
                                        },
                                        getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                                        setLastPts = { vPts, aPts ->
                                            lastWrittenVideoPtsUs = vPts
                                            lastWrittenAudioPtsUs = aPts
                                        }
                                    )
                                    val minExpectedGainUs = minOf(batchDurationUs * 6L / 10L, (batchDurationUs - 3_000_000L).coerceAtLeast(0L))
                                    if (fastOutcome == MuxOutcome.OK && (prevSegEndUs - beforeEndUs) >= minExpectedGainUs) {
                                        handledCleanly = true
                                    } else {
                                        skipVideoUpTo = lastWrittenVideoPtsUs
                                        skipAudioUpTo = lastWrittenAudioPtsUs
                                        originPtsUs = beforeOriginPts
                                        discontinuityOffsetUs = beforeDiscOffset
                                        prevSegEndUs = beforeEndUs
                                    }
                                }

                                if (!handledCleanly) {
                                    for (bPos in 0 until batchCount) {
                                        val s = batch[bPos]
                                        val curSegIdx = batchStartIdx + bPos
                                        val outcome = muxDataSourceRange(
                                            file = null,
                                            fd = null,
                                            fdOffset = 0L,
                                            fdLength = 0L,
                                            dataSource = VirtualSegmentsDataSource(listOf(s)),
                                            firstVideoPtsUs = s.firstVideoPtsUs,
                                            firstAudioPtsUs = s.firstAudioPtsUs,
                                            expectedDurationUs = s.spec.durationUs,
                                            forceDiscontinuity = s.spec.discontinuity,
                                            isFirstSegment = (curSegIdx == 0 && !muxerStarted),
                                            skipUpToVideoPtsUs = skipVideoUpTo,
                                            skipUpToAudioPtsUs = skipAudioUpTo,
                                            partMp4 = partMp4,
                                            getMuxer = { muxer },
                                            setMuxer = { m, vTrack, aTrack ->
                                                muxer = m
                                                muxVideoTrack = vTrack
                                                muxAudioTrack = aTrack
                                                muxerStarted = true
                                            },
                                            muxVideoTrack = { muxVideoTrack },
                                            muxAudioTrack = { muxAudioTrack },
                                            sampleBuf = sampleBuf,
                                            bufferInfo = bufferInfo,
                                            getTimeline = { Triple(originPtsUs, discontinuityOffsetUs, prevSegEndUs) },
                                            setTimeline = { orig, disc, endUs ->
                                                originPtsUs = orig
                                                discontinuityOffsetUs = disc
                                                prevSegEndUs = endUs
                                            },
                                            getLastPts = { lastWrittenVideoPtsUs to lastWrittenAudioPtsUs },
                                            setLastPts = { vPts, aPts ->
                                                lastWrittenVideoPtsUs = vPts
                                                lastWrittenAudioPtsUs = aPts
                                            }
                                        )
                                        if (outcome == MuxOutcome.INIT_MUXER_FAILED && curSegIdx == 0) {
                                            useFallbackTs = true
                                            try { muxer?.release() } catch (_: Exception) {}
                                            muxer = null
                                            muxerStarted = false
                                            partMp4.delete()
                                            fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                            break
                                        } else if (outcome == MuxOutcome.CORRUPT_OR_EMPTY) {
                                            prevSegEndUs += s.spec.durationUs
                                        }
                                    }
                                }
                            }
                            if (useFallbackTs) {
                                for (s in batch) {
                                    fallbackOut!!.write(s.rawBytes, s.offset, s.byteLen)
                                }
                            }
                        } finally {
                            batch.clear()
                            repeat(batchCount) { windowSemaphore.release() }
                        }
                        idx += batchCount
                        muxedCount.addAndGet(batchCount)
                        emitStreamProgress(0L)
                    }

                    val out = if (useFallbackTs) {
                        fallbackOut?.flush()
                        fallbackOut?.close()
                        fallbackOut = null
                        val finalTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
                        finalTs.delete()
                        fallbackTs.renameTo(finalTs)
                        scanMedia(context, finalTs)
                        finalTs
                    } else {
                        if (muxerStarted) muxer?.stop()
                        muxer?.release()
                        muxer = null
                        finalTarget.delete()
                        if (!partMp4.renameTo(finalTarget)) {
                            partMp4.copyTo(finalTarget, overwrite = true)
                            partMp4.delete()
                        }
                        scanMedia(context, finalTarget)
                        finalTarget
                    }
                    completedCleanly = true
                    out
                } catch (t: Throwable) {
                    try { fallbackOut?.close() } catch (_: Exception) {}
                    try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
                    try { muxer?.release() } catch (_: Exception) {}
                    throw t
                }
            }

            workers.awaitAll()
            muxJob.await()
        } catch (ce: CancellationException) {
            partMp4.delete()
            fallbackTs.delete()
            workDir.deleteRecursively()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            fallbackTs.delete()
            workDir.deleteRecursively()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    private fun muxDataSourceRange(
        file: File?,
        fd: FileDescriptor?,
        fdOffset: Long,
        fdLength: Long,
        dataSource: MediaDataSource? = null,
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?,
        expectedDurationUs: Long,
        forceDiscontinuity: Boolean,
        isFirstSegment: Boolean,
        skipUpToVideoPtsUs: Long,
        skipUpToAudioPtsUs: Long,
        partMp4: File,
        getMuxer: () -> MediaMuxer?,
        setMuxer: (MediaMuxer, Int, Int) -> Unit,
        muxVideoTrack: () -> Int,
        muxAudioTrack: () -> Int,
        sampleBuf: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
        getTimeline: () -> Triple<Long?, Long, Long>,
        setTimeline: (Long?, Long, Long) -> Unit,
        getLastPts: () -> Pair<Long, Long>,
        setLastPts: (Long, Long) -> Unit
    ): MuxOutcome {
        val extractor = MediaExtractor()
        var (originPts, discOffset, prevEndUs) = getTimeline()
        var (lastVPts, lastAPts) = getLastPts()
        var segMaxEndUs = prevEndUs
        try {
            when {
                dataSource != null -> extractor.setDataSource(dataSource)
                fd != null -> extractor.setDataSource(fd, fdOffset, fdLength)
                file != null -> extractor.setDataSource(file.absolutePath)
                else -> return MuxOutcome.CORRUPT_OR_EMPTY
            }

            var extVideoTrack = -1
            var extAudioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && extVideoTrack == -1) {
                    extVideoTrack = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && extAudioTrack == -1) {
                    extAudioTrack = i
                    audioFormat = fmt
                }
            }

            if (extVideoTrack == -1 && extAudioTrack == -1) {
                return if (isFirstSegment) MuxOutcome.INIT_MUXER_FAILED else MuxOutcome.CORRUPT_OR_EMPTY
            }

            var muxer = getMuxer()
            var didInitMuxer = false
            if (muxer == null) {
                if (videoFormat == null) return MuxOutcome.INIT_MUXER_FAILED
                populateMissingVideoCsd(extractor, extVideoTrack, videoFormat, sampleBuf)
                val m = MediaMuxer(partMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val mv = m.addTrack(videoFormat)
                val ma = if (audioFormat != null) {
                    try { m.addTrack(audioFormat) } catch (_: Exception) { -1 }
                } else -1
                m.start()
                setMuxer(m, mv, ma)
                muxer = m
                didInitMuxer = true
            }

            val mvTrack = muxVideoTrack()
            val maTrack = muxAudioTrack()

            val rawFirstPts = firstVideoPtsUs ?: firstAudioPtsUs
            val segBaseUs: Long
            if (rawFirstPts != null) {
                if (originPts == null) {
                    originPts = rawFirstPts
                }
                var rel = rawFirstPts - originPts + discOffset
                if (forceDiscontinuity || rel < prevEndUs - 5_000_000L || rel > prevEndUs + 60_000_000L) {
                    discOffset = prevEndUs - (rawFirstPts - originPts)
                    rel = prevEndUs
                }
                segBaseUs = rel.coerceAtLeast(0L)
            } else {
                segBaseUs = prevEndUs
            }

            val videoBaseUs = if (firstVideoPtsUs != null && rawFirstPts != null) {
                segBaseUs + (firstVideoPtsUs - rawFirstPts).coerceIn(-500_000L, 500_000L)
            } else segBaseUs
            val audioBaseUs = if (firstAudioPtsUs != null && rawFirstPts != null) {
                segBaseUs + (firstAudioPtsUs - rawFirstPts).coerceIn(-500_000L, 500_000L)
            } else segBaseUs

            var decodedSampleCount = 0
            val wantVideo = extVideoTrack >= 0 && mvTrack >= 0
            val wantAudio = extAudioTrack >= 0 && maTrack >= 0
            if (wantVideo) extractor.selectTrack(extVideoTrack)
            if (wantAudio) extractor.selectTrack(extAudioTrack)
            if (didInitMuxer) {
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var extFirstVideoSampleUs: Long? = null
            var extFirstAudioSampleUs: Long? = null
            while (wantVideo || wantAudio) {
                val trackIdx = extractor.sampleTrackIndex
                if (trackIdx < 0) break
                sampleBuf.clear()
                val size = extractor.readSampleData(sampleBuf, 0)
                if (size < 0) break
                val rawSampleUs = extractor.sampleTime.coerceAtLeast(0L)
                val flags = mapExtractorFlags(extractor.sampleFlags)
                if (trackIdx == extVideoTrack && wantVideo) {
                    decodedSampleCount++
                    if (extFirstVideoSampleUs == null) extFirstVideoSampleUs = rawSampleUs
                    var ptsUs = videoBaseUs + (rawSampleUs - extFirstVideoSampleUs)
                    if (skipUpToVideoPtsUs >= 0L && ptsUs <= skipUpToVideoPtsUs + 5_000L) {
                        if (ptsUs > segMaxEndUs) segMaxEndUs = ptsUs
                        extractor.advance()
                        continue
                    }
                    if (ptsUs <= lastVPts) ptsUs = lastVPts + 1000L
                    if (ptsUs > segMaxEndUs) segMaxEndUs = ptsUs
                    bufferInfo.set(0, size, ptsUs, flags)
                    muxer.writeSampleData(mvTrack, sampleBuf, bufferInfo)
                    lastVPts = ptsUs
                } else if (trackIdx == extAudioTrack && wantAudio) {
                    decodedSampleCount++
                    if (extFirstAudioSampleUs == null) extFirstAudioSampleUs = rawSampleUs
                    var ptsUs = audioBaseUs + (rawSampleUs - extFirstAudioSampleUs)
                    if (skipUpToAudioPtsUs >= 0L && ptsUs <= skipUpToAudioPtsUs + 5_000L) {
                        if (ptsUs > segMaxEndUs) segMaxEndUs = ptsUs
                        extractor.advance()
                        continue
                    }
                    if (ptsUs <= lastAPts) ptsUs = lastAPts + 1000L
                    if (ptsUs > segMaxEndUs) segMaxEndUs = ptsUs
                    bufferInfo.set(0, size, ptsUs, flags)
                    muxer.writeSampleData(maTrack, sampleBuf, bufferInfo)
                    lastAPts = ptsUs
                }
                extractor.advance()
            }
            if (wantVideo) extractor.unselectTrack(extVideoTrack)
            if (wantAudio) extractor.unselectTrack(extAudioTrack)

            if (decodedSampleCount <= 0) {
                return if (isFirstSegment && getMuxer() == null) MuxOutcome.INIT_MUXER_FAILED else MuxOutcome.CORRUPT_OR_EMPTY
            }

            val nextEndUs = maxOf(segMaxEndUs + 33_333L, segBaseUs + expectedDurationUs)
            setTimeline(originPts, discOffset, nextEndUs)
            setLastPts(lastVPts, lastAPts)
            return MuxOutcome.OK
        } catch (_: Throwable) {
            setLastPts(lastVPts, lastAPts)
            if (originPts != null) {
                setTimeline(originPts, discOffset, maxOf(prevEndUs, segMaxEndUs))
            }
            if (isFirstSegment && getMuxer() == null) return MuxOutcome.INIT_MUXER_FAILED
            return MuxOutcome.CORRUPT_OR_EMPTY
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Android's MPEG2TSExtractor often omits csd-0 (SPS) / csd-1 (PPS) from MediaFormat on .ts segments,
     * causing MPEG4Writer to fail inside stop() with -1007 ("Missing codec specific data").
     * Scans Annex-B NAL units from the first segment's video samples to populate csd-0 and csd-1 cleanly.
     */
    private fun populateMissingVideoCsd(
        extractor: MediaExtractor,
        videoTrackIndex: Int,
        videoFormat: MediaFormat,
        scratchBuf: ByteBuffer
    ) {
        if (videoTrackIndex < 0) return
        val mime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
        val hasValidAvcCsd = (videoFormat.getByteBuffer("csd-0")?.remaining() ?: 0) >= 4 &&
            (videoFormat.getByteBuffer("csd-1")?.remaining() ?: 0) >= 4
        if (mime == MediaFormat.MIMETYPE_VIDEO_AVC && hasValidAvcCsd) {
            return
        }
        if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && (videoFormat.getByteBuffer("csd-0")?.remaining() ?: 0) >= 8) {
            return
        }

        extractor.selectTrack(videoTrackIndex)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val hevcCsd = ArrayList<ByteArray>()

        try {
            var scanned = 0
            while (scanned < 120) {
                scratchBuf.clear()
                val sz = extractor.readSampleData(scratchBuf, 0)
                if (sz <= 0) break
                val arr = ByteArray(sz)
                scratchBuf.get(arr)
                val nals = splitAnnexBNals(arr)
                for (nal in nals) {
                    if (nal.isEmpty()) continue
                    if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                        when (nal[0].toInt() and 0x1F) {
                            7 -> if (sps == null) sps = prependStartCode(nal)
                            8 -> if (pps == null) pps = prependStartCode(nal)
                        }
                    } else if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                        val nalType = (nal[0].toInt() ushr 1) and 0x3F
                        if (nalType in 32..34) {
                            hevcCsd.add(prependStartCode(nal))
                        }
                    }
                }
                if (mime == MediaFormat.MIMETYPE_VIDEO_AVC && sps != null && pps != null) break
                if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && hevcCsd.size >= 3) break
                extractor.advance()
                scanned++
            }
            if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                sps?.let { videoFormat.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                pps?.let { videoFormat.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
            } else if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && hevcCsd.isNotEmpty()) {
                val total = hevcCsd.sumOf { it.size }
                val combined = ByteBuffer.allocate(total)
                hevcCsd.forEach { combined.put(it) }
                combined.flip()
                videoFormat.setByteBuffer("csd-0", combined)
            }
        } finally {
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            extractor.unselectTrack(videoTrackIndex)
        }
    }

    private fun prependStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(4 + nal.size)
        out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return out
    }

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var i = 0
        val n = data.size
        var nalStart = -1
        while (i < n - 3) {
            val is4 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val is3 = !is4 && data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (is4 || is3) {
                if (nalStart >= 0 && i > nalStart) {
                    result.add(data.copyOfRange(nalStart, i))
                }
                val step = if (is4) 4 else 3
                nalStart = i + step
                i += step
            } else {
                i++
            }
        }
        if (nalStart in 0 until n) {
            result.add(data.copyOfRange(nalStart, n))
        }
        return result
    }

    private fun mapExtractorFlags(sampleFlags: Int): Int {
        return if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
    }

    private suspend fun downloadDirectFile(
        context: Context,
        task: DownloadTask,
        autoRateLimitHeal: Boolean,
        callback: ProgressCallback
    ): File = withContext(Dispatchers.IO) {
        val target = File(task.targetPath)
        target.parentFile?.mkdirs()
        val part = File("${target.absolutePath}.part")
        val cooldownWaits = longArrayOf(5_000L, 15_000L, 30_000L)
        var round = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val existing = if (part.exists()) part.length() else 0L
            try {
                val reqBuilder = Request.Builder().url(task.sourceUrl).get()
                HttpClients.applyHeaders(reqBuilder, task.headers, task.sourceUrl)
                if (existing > 0L) {
                    reqBuilder.header("Range", "bytes=$existing-")
                }

                HttpClients.shared.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        val retryMs = retrySec?.coerceIn(1L, 30L)?.times(1000L)
                        throw HttpStatusException(resp.code, retryMs, "HTTP ${resp.code}")
                    }
                    val append = resp.code == 206 && existing > 0L
                    val contentLen = resp.body?.contentLength() ?: -1L
                    val total = if (contentLen > 0L) {
                        if (append) existing + contentLen else contentLen
                    } else task.totalBytes

                    var written = if (append) existing else 0L
                    val body = resp.body ?: throw IllegalStateException("空响应体")
                    FileOutputStream(part, append).use { fos ->
                        val buf = ByteArray(128 * 1024)
                        val ins = body.byteStream()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val r = ins.read(buf)
                            if (r < 0) break
                            fos.write(buf, 0, r)
                            written += r
                            round = 0
                            callback.onProgress(0, 0, written, total, r.toLong(), "")
                        }
                        fos.flush()
                    }
                }
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val isRateLimit = t is HttpStatusException && (t.code == 403 || t.code == 429 || t.code == 503)
                if (autoRateLimitHeal && round < cooldownWaits.size && (isRateLimit || existing > 0L)) {
                    val baseWait = cooldownWaits[round]
                    val waitMs = if (t is HttpStatusException && t.retryAfterMs != null) {
                        maxOf(baseWait, t.retryAfterMs)
                    } else baseWait
                    round++
                    var remain = waitMs
                    while (remain > 0L) {
                        currentCoroutineContext().ensureActive()
                        val sec = ((remain + 999L) / 1000L).coerceAtLeast(1L)
                        callback.onProgress(0, 0, existing, task.totalBytes, 0L, tr("连接受限，${sec}秒后断点续传 (${round}/3)...", "Throttled, resuming in ${sec}s (${round}/3)..."))
                        val step = minOf(500L, remain)
                        delay(step)
                        remain -= step
                    }
                    continue
                }
                throw t
            }
        }
        target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        scanMedia(context, target)
        target
    }

    private fun pickBestVariantUrl(masterUrl: String, text: String): String =
        pickBestVariantAndAudioUrl(masterUrl, text).first

    private fun pickBestVariantAndAudioUrl(masterUrl: String, text: String): Pair<String, String?> {
        val lines = text.lines().map { it.trim() }
        val audioByGroup = HashMap<String, Pair<String, Long>>()
        var bestOverallAudio: Pair<String, Long>? = null

        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = line.removePrefix("#EXT-X-MEDIA:")
            if (!ATTR_TYPE_AUDIO_REGEX.containsMatchIn(attrs)) continue
            val uriAttr = ATTR_URI_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
            if (uriAttr.isBlank()) continue
            val groupId = ATTR_GROUP_ID_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
            val resolved = HlsSniffer.resolveUrl(masterUrl, uriAttr)
            val bwHint = DIGITS_4_7_REGEX.find(groupId)?.groupValues?.get(1)?.toLongOrNull()
                ?: SLASH_DIGITS_4_7_REGEX.find(uriAttr)?.groupValues?.get(1)?.toLongOrNull()
                ?: 0L
            val prev = audioByGroup[groupId]
            if (prev == null || bwHint >= prev.second) {
                audioByGroup[groupId] = resolved to bwHint
            }
            if (bestOverallAudio == null || bwHint >= bestOverallAudio.second) {
                bestOverallAudio = resolved to bwHint
            }
        }

        var bestUrl: String? = null
        var bestAudio: String? = null
        var bestScore = -1L
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val bw = ATTR_BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val h = ATTR_RESOLUTION_H_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val audioGrp = ATTR_AUDIO_REGEX.find(line)?.groupValues?.get(1)
                val score = h * 100_000_000L + bw
                var next = i + 1
                while (next < lines.size && (lines[next].isEmpty() || lines[next].startsWith("#"))) next++
                if (next < lines.size && score > bestScore) {
                    bestScore = score
                    bestUrl = HlsSniffer.resolveUrl(masterUrl, lines[next])
                    bestAudio = if (!audioGrp.isNullOrBlank()) {
                        audioByGroup[audioGrp]?.first ?: bestOverallAudio?.first
                    } else {
                        bestOverallAudio?.first
                    }
                }
                i = next
            }
            i++
        }
        return (bestUrl ?: masterUrl) to bestAudio
    }

    private fun parseMediaPlaylist(playlistUrl: String, text: String): Pair<String?, List<HlsSegmentSpec>> {
        var initMapUrl: String? = null
        var mediaSeq = 0L
        var curKeyUri: String? = null
        var curKeyIv: ByteArray? = null
        var curDurUs = 4_000_000L
        var pendingDiscontinuity = false
        val list = ArrayList<HlsSegmentSpec>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1)
                    if (!uri.isNullOrBlank()) initMapUrl = HlsSniffer.resolveUrl(playlistUrl, uri)
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = ATTR_METHOD_REGEX.find(line)?.groupValues?.get(1)?.trim()
                    if (method.equals("AES-128", ignoreCase = true)) {
                        val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1)
                        curKeyUri = if (!uri.isNullOrBlank()) HlsSniffer.resolveUrl(playlistUrl, uri) else null
                        val ivHex = ATTR_IV_HEX_REGEX.find(line)?.groupValues?.get(1)
                        curKeyIv = ivHex?.let { hexToBytes16(it) }
                    } else {
                        curKeyUri = null
                        curKeyIv = null
                    }
                }
                line.startsWith("#EXT-X-DISCONTINUITY") -> {
                    pendingDiscontinuity = true
                }
                line.startsWith("#EXTINF:") -> {
                    val sec = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 4.0
                    curDurUs = (sec * 1_000_000.0).toLong()
                }
                !line.startsWith("#") -> {
                    val segIdx = list.size
                    list.add(
                        HlsSegmentSpec(
                            index = segIdx,
                            url = HlsSniffer.resolveUrl(playlistUrl, line),
                            durationUs = curDurUs,
                            discontinuity = pendingDiscontinuity,
                            keyUri = curKeyUri,
                            keyIv = curKeyIv,
                            mediaSequence = mediaSeq + segIdx
                        )
                    )
                    pendingDiscontinuity = false
                }
            }
        }
        return initMapUrl to list
    }

    private fun decryptAes128(cipherBytes: ByteArray, key: ByteArray, explicitIv: ByteArray?, seq: Long): ByteArray {
        val iv = explicitIv ?: ByteArray(16).also { buf ->
            var v = seq
            for (i in 15 downTo 8) {
                buf[i] = (v and 0xFFL).toByte()
                v = v ushr 8
            }
        }
        val cipher = aesCbcCipher.get()!!
        val keyBytes = if (key.size == 16) key else key.copyOf(16)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherBytes)
    }

    private fun hexToBytes16(hex: String): ByteArray {
        val padded = hex.padStart(32, '0').takeLast(32)
        return ByteArray(16) { i ->
            padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private suspend fun fetchStringWithRetry(url: String, headers: Map<String, String>): String {
        val bytes = fetchBytesWithRetry(url, headers, allowRateLimitThrow = false)
        return String(bytes, Charsets.UTF_8)
    }

    private class HttpStatusException(val code: Int, val retryAfterMs: Long?, message: String) :
        IllegalStateException(message)

    private suspend fun fetchBytesWithRetry(
        url: String,
        headers: Map<String, String>,
        allowRateLimitThrow: Boolean = true
    ): ByteArray {
        var lastErr: Throwable? = null
        val delays = longArrayOf(600L, 1500L, 3000L)
        for (attempt in 0..delays.size) {
            try {
                val reqBuilder = Request.Builder().url(url).get()
                HttpClients.applyHeaders(reqBuilder, headers, url)
                segmentHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        val retryMs = retrySec?.coerceIn(1L, 30L)?.times(1000L)
                        throw HttpStatusException(resp.code, retryMs, "HTTP ${resp.code} (${url.takeLast(32)})")
                    }
                    val contentEnc = resp.header("Content-Encoding")?.lowercase().orEmpty()
                    val declaredLen = if (contentEnc.isEmpty() || contentEnc == "identity") {
                        resp.body?.contentLength() ?: -1L
                    } else -1L
                    val bytes = resp.body?.bytes() ?: throw IllegalStateException("空分片数据")
                    if (declaredLen > 0L && bytes.size.toLong() != declaredLen) {
                        throw IllegalStateException("分片传输截断 (${bytes.size}/$declaredLen)")
                    }
                    return bytes
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                // Hand 403 / 429 / 503 immediately to task-level RateLimitCoordinator so all workers pause together!
                if (allowRateLimitThrow && t is HttpStatusException && (t.code == 403 || t.code == 429 || t.code == 503)) {
                    throw t
                }
                if (attempt < delays.size) {
                    val waitMs = if (t is HttpStatusException && t.retryAfterMs != null) {
                        maxOf(delays[attempt], t.retryAfterMs)
                    } else {
                        delays[attempt]
                    }
                    delay(waitMs)
                }
            }
        }
        throw lastErr ?: IllegalStateException("下载请求失败")
    }

    private fun scanMedia(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
        } catch (_: Exception) {
        }
    }
}
