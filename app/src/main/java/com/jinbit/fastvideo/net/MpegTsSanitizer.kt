package com.jinbit.fastvideo.net

/**
 * Utilities for handling disguised HLS MPEG-TS segments (such as `.jpeg`/`.png` extensions
 * or fake image headers prepended before the first 0x47 MPEG-TS sync byte) and reading
 * exact 90kHz PES presentation timestamps to guarantee zero A/V sync drift during MP4 muxing.
 */
object MpegTsSanitizer {

    const val TS_PACKET_SIZE = 188
    private const val SYNC_BYTE: Byte = 0x47

    /**
     * Returns the byte offset where valid 188-byte MPEG-TS packets start.
     * Returns 0 if already aligned at 0 or if data is not MPEG-TS (e.g., fMP4 / MP4 / M3U8).
     */
    fun findTsStartOffset(data: ByteArray, length: Int = data.size): Int {
        if (length < TS_PACKET_SIZE * 2) return 0
        if (data[0] == SYNC_BYTE && data[TS_PACKET_SIZE] == SYNC_BYTE) return 0
        // Do not strip #EXTM3U playlists or MP4/fMP4 ('ftyp' / 'styp' / 'moof' at offset 4)
        if (data[0] == '#'.code.toByte()) return 0
        if (length >= 8) {
            val box = String(data, 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "styp" || box == "moof" || box == "mdat" ||
                box == "sidx" || box == "emsg" || box == "moov" || box == "free"
            ) {
                return 0
            }
        }
        val maxScan = minOf(length - TS_PACKET_SIZE * 3, 8192)
        if (maxScan < 1) return 0
        for (i in 1..maxScan) {
            if (data[i] == SYNC_BYTE &&
                data[i + TS_PACKET_SIZE] == SYNC_BYTE &&
                data[i + TS_PACKET_SIZE * 2] == SYNC_BYTE
            ) {
                return i
            }
        }
        return 0
    }

    data class SegmentFirstPts(
        val firstVideoPtsUs: Long?,
        val firstAudioPtsUs: Long?
    )

    /**
     * Parses raw 188-byte MPEG-TS packets starting at [offset] to extract the first Video PES PTS
     * and first Audio PES PTS in microseconds (from 33-bit 90kHz PTS).
     */
    fun extractFirstPtsUs(data: ByteArray, offset: Int = 0, length: Int = data.size): SegmentFirstPts {
        var pmtPid = -1
        val videoPids = HashSet<Int>()
        val audioPids = HashSet<Int>()
        var firstVideoPtsUs: Long? = null
        var firstAudioPtsUs: Long? = null

        var pos = offset
        val end = length - TS_PACKET_SIZE
        while (pos <= end) {
            if (data[pos] != SYNC_BYTE) {
                // Re-sync if needed
                pos++
                continue
            }
            val b1 = data[pos + 1].toInt() and 0xFF
            val b2 = data[pos + 2].toInt() and 0xFF
            val b3 = data[pos + 3].toInt() and 0xFF

            val pusi = (b1 and 0x40) != 0
            val pid = ((b1 and 0x1F) shl 8) or b2
            val adaptationCtrl = (b3 ushr 4) and 0x03
            val hasPayload = (adaptationCtrl and 0x01) != 0
            if (!hasPayload) {
                pos += TS_PACKET_SIZE
                continue
            }

            var payloadPos = pos + 4
            if ((adaptationCtrl and 0x02) != 0) {
                val adaptLen = data[payloadPos].toInt() and 0xFF
                payloadPos += 1 + adaptLen
            }
            if (payloadPos >= pos + TS_PACKET_SIZE) {
                pos += TS_PACKET_SIZE
                continue
            }

            if (pid == 0 && pusi) {
                // PAT
                val pointer = data[payloadPos].toInt() and 0xFF
                val secPos = payloadPos + 1 + pointer
                if (secPos + 12 <= pos + TS_PACKET_SIZE && (data[secPos].toInt() and 0xFF) == 0x00) {
                    val secLen = ((data[secPos + 1].toInt() and 0x0F) shl 8) or (data[secPos + 2].toInt() and 0xFF)
                    val progEnd = minOf(secPos + 3 + secLen - 4, pos + TS_PACKET_SIZE)
                    var p = secPos + 8
                    while (p + 4 <= progEnd) {
                        val progNum = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                        val progPid = ((data[p + 2].toInt() and 0x1F) shl 8) or (data[p + 3].toInt() and 0xFF)
                        if (progNum != 0) {
                            pmtPid = progPid
                            break
                        }
                        p += 4
                    }
                }
            } else if (pid == pmtPid && pmtPid > 0 && pusi) {
                // PMT
                val pointer = data[payloadPos].toInt() and 0xFF
                val secPos = payloadPos + 1 + pointer
                if (secPos + 12 <= pos + TS_PACKET_SIZE && (data[secPos].toInt() and 0xFF) == 0x02) {
                    val secLen = ((data[secPos + 1].toInt() and 0x0F) shl 8) or (data[secPos + 2].toInt() and 0xFF)
                    val progInfoLen = ((data[secPos + 10].toInt() and 0x0F) shl 8) or (data[secPos + 11].toInt() and 0xFF)
                    val esEnd = minOf(secPos + 3 + secLen - 4, pos + TS_PACKET_SIZE)
                    var p = secPos + 12 + progInfoLen
                    while (p + 5 <= esEnd) {
                        val streamType = data[p].toInt() and 0xFF
                        val esPid = ((data[p + 1].toInt() and 0x1F) shl 8) or (data[p + 2].toInt() and 0xFF)
                        val esInfoLen = ((data[p + 3].toInt() and 0x0F) shl 8) or (data[p + 4].toInt() and 0xFF)
                        when (streamType) {
                            0x1B, 0x24, 0x02, 0x10 -> videoPids.add(esPid) // H.264, HEVC, MPEG2, MPEG4
                            0x0F, 0x11, 0x03, 0x04, 0x81 -> audioPids.add(esPid) // AAC, LATM, MP3, AC3
                        }
                        p += 5 + esInfoLen
                    }
                }
            } else if (pusi && payloadPos + 14 <= pos + TS_PACKET_SIZE) {
                // PES start code 00 00 01
                if (data[payloadPos] == 0.toByte() &&
                    data[payloadPos + 1] == 0.toByte() &&
                    data[payloadPos + 2] == 1.toByte()
                ) {
                    val streamId = data[payloadPos + 3].toInt() and 0xFF
                    val flags2 = data[payloadPos + 7].toInt() and 0xFF
                    val ptsFlag = (flags2 and 0x80) != 0
                    if (ptsFlag) {
                        val pts90k = parsePts33(data, payloadPos + 9)
                        val ptsUs = (pts90k * 1_000_000L) / 90_000L
                        val isVideo = pid in videoPids || (videoPids.isEmpty() && (streamId in 0xE0..0xEF))
                        val isAudio = pid in audioPids || (audioPids.isEmpty() && (streamId in 0xC0..0xDF))
                        if (isVideo && firstVideoPtsUs == null) {
                            firstVideoPtsUs = ptsUs
                        } else if (isAudio && firstAudioPtsUs == null) {
                            firstAudioPtsUs = ptsUs
                        }
                        if (firstVideoPtsUs != null && firstAudioPtsUs != null) {
                            return SegmentFirstPts(firstVideoPtsUs, firstAudioPtsUs)
                        }
                    }
                }
            }
            pos += TS_PACKET_SIZE
        }
        return SegmentFirstPts(firstVideoPtsUs, firstAudioPtsUs)
    }

    private fun parsePts33(b: ByteArray, off: Int): Long {
        val p0 = (b[off].toLong() ushr 1) and 0x07L
        val p1 = b[off + 1].toLong() and 0xFFL
        val p2 = (b[off + 2].toLong() ushr 1) and 0x7FL
        val p3 = b[off + 3].toLong() and 0xFFL
        val p4 = (b[off + 4].toLong() ushr 1) and 0x7FL
        return (p0 shl 30) or (p1 shl 22) or (p2 shl 15) or (p3 shl 7) or p4
    }
}
