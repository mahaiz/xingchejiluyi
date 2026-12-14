package com.mahaiz.dashcam

import android.media.MediaExtractor
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Practical recovery for incomplete MediaRecorder MP4s that are missing a trailing `moov`.
 *
 * Strategy:
 * 1) If MediaExtractor can open the file → already playable.
 * 2) If boxes show `mdat` without `moov`, scan length-prefixed NALs in `mdat`
 *    (typical MediaRecorder AVCC/HVCC layout), rebuild a minimal single-track moov,
 *    and append it so players / MediaStore can open the file.
 *
 * This is intentionally scoped to our dashcam pipeline (fixed fps, one video track).
 * Audio tracks in broken files are dropped during repair (video salvage first).
 */
object Mp4Repair {
    private const val TAG = "Mp4Repair"

    data class Result(
        val playableFile: File?,
        val repaired: Boolean,
        val message: String,
    )

    fun isPlayable(file: File): Boolean {
        if (!file.exists() || file.length() < 32) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            extractor.trackCount > 0
        } catch (_: Throwable) {
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun repairIfNeeded(input: File, meta: SegmentMeta?): Result {
        if (!input.exists()) {
            return Result(null, false, "missing file")
        }
        if (isPlayable(input)) {
            return Result(input, false, "already playable")
        }

        val boxes = scanBoxes(input)
        val mdat = boxes.firstOrNull { it.type == "mdat" }
            ?: return Result(null, false, "no mdat atom; cannot salvage")
        val hasMoov = boxes.any { it.type == "moov" }
        if (hasMoov) {
            return Result(null, false, "has moov but MediaExtractor failed; leave as-is")
        }

        val codecHint = meta?.videoCodec ?: "hevc"
        val width = meta?.width ?: 1920
        val height = meta?.height ?: 1080
        val fps = (meta?.fps ?: 30).coerceIn(1, 60)

        val repaired = File(input.parentFile, input.nameWithoutExtension + "_repaired.mp4")
        return try {
            val ok = rebuildWithAppendedMoov(
                input = input,
                output = repaired,
                mdatOffset = mdat.offset,
                mdatHeaderSize = mdat.headerSize,
                mdatSize = mdat.size,
                codecHint = codecHint,
                width = width,
                height = height,
                fps = fps,
            )
            if (ok && isPlayable(repaired)) {
                Result(repaired, true, "moov rebuilt; playable")
            } else if (ok) {
                // File written but extractor still unhappy — keep for diagnostics.
                Result(repaired, true, "moov appended but still not extractor-playable")
            } else {
                repaired.delete()
                Result(null, false, "NAL scan / moov rebuild failed")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "repair failed: ${t.message}", t)
            repaired.delete()
            Result(null, false, "repair exception: ${t.message}")
        }
    }

    private data class Box(val type: String, val offset: Long, val size: Long, val headerSize: Int)

    private fun scanBoxes(file: File): List<Box> {
        val out = mutableListOf<Box>()
        RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            val len = raf.length()
            while (pos + 8 <= len) {
                raf.seek(pos)
                val size32 = raf.readInt().toLong() and 0xffffffffL
                val typeBytes = ByteArray(4)
                raf.readFully(typeBytes)
                val type = String(typeBytes, Charsets.US_ASCII)
                var size = size32
                var header = 8
                if (size32 == 1L) {
                    if (pos + 16 > len) break
                    size = raf.readLong()
                    header = 16
                } else if (size32 == 0L) {
                    size = len - pos
                }
                if (size < header || pos + size > len) break
                out.add(Box(type, pos, size, header))
                pos += size
            }
        }
        return out
    }

    private data class Sample(
        val offsetInFile: Long,
        val size: Int,
        val isSync: Boolean,
    )

    private fun rebuildWithAppendedMoov(
        input: File,
        output: File,
        mdatOffset: Long,
        mdatHeaderSize: Int,
        mdatSize: Long,
        codecHint: String,
        width: Int,
        height: Int,
        fps: Int,
    ): Boolean {
        val mdatDataOffset = mdatOffset + mdatHeaderSize.toLong()
        val mdatDataEnd = mdatOffset + mdatSize
        if (mdatDataEnd <= mdatDataOffset) return false

        val samples = mutableListOf<Sample>()
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var vps: ByteArray? = null
        var isHevc = codecHint.equals("hevc", ignoreCase = true)

        RandomAccessFile(input, "r").use { raf ->
            var cursor = mdatDataOffset
            while (cursor + 4 <= mdatDataEnd) {
                raf.seek(cursor)
                val nalSize = raf.readInt()
                if (nalSize <= 0 || nalSize > 8_000_000 || cursor + 4 + nalSize > mdatDataEnd) {
                    // Likely not length-prefixed; abort scan.
                    break
                }
                val nalOffset = cursor + 4
                val header = ByteArray(minOf(5, nalSize))
                raf.seek(nalOffset)
                raf.readFully(header)

                // Prefer codec hint; also auto-detect from NAL headers.
                val hevcType = (header[0].toInt() and 0x7E) shr 1
                val avcType = header[0].toInt() and 0x1F
                val looksHevcParam = hevcType in setOf(32, 33, 34)
                val useHevc = isHevc || looksHevcParam || codecHint.equals("hevc", ignoreCase = true)

                val isSync: Boolean
                if (useHevc) {
                    isHevc = true
                    when (hevcType) {
                        32 -> vps = ByteArray(nalSize).also {
                            raf.seek(nalOffset)
                            raf.readFully(it)
                        }
                        33 -> sps = ByteArray(nalSize).also {
                            raf.seek(nalOffset)
                            raf.readFully(it)
                        }
                        34 -> pps = ByteArray(nalSize).also {
                            raf.seek(nalOffset)
                            raf.readFully(it)
                        }
                    }
                    isSync = hevcType == 19 || hevcType == 20 || hevcType == 32 || hevcType == 33 || hevcType == 34
                } else {
                    when (avcType) {
                        7 -> sps = ByteArray(nalSize).also {
                            raf.seek(nalOffset)
                            raf.readFully(it)
                        }
                        8 -> pps = ByteArray(nalSize).also {
                            raf.seek(nalOffset)
                            raf.readFully(it)
                        }
                    }
                    isSync = avcType == 5 || avcType == 7 || avcType == 8
                }

                // Keep every length-prefixed unit as a sample so stco/stsz offsets stay contiguous.
                samples.add(Sample(cursor, 4 + nalSize, isSync))
                cursor += 4L + nalSize
            }
        }

        if (samples.isEmpty() || sps == null || pps == null) {
            Log.w(TAG, "NAL scan produced samples=${samples.size} sps=${sps != null} pps=${pps != null}")
            return false
        }
        if (isHevc && vps == null) {
            Log.w(TAG, "HEVC without VPS; continuing with SPS/PPS only")
        }

        // Copy original bytes then append moov.
        input.copyTo(output, overwrite = true)

        val timescale = fps
        val sampleDelta = 1
        val duration = samples.size.toLong() * sampleDelta

        val stsd = if (isHevc) {
            buildHevcSampleEntry(width, height, vps, sps!!, pps!!)
        } else {
            buildAvcSampleEntry(width, height, sps!!, pps!!)
        }

        val moov = buildMoov(
            timescale = timescale,
            duration = duration,
            sampleDelta = sampleDelta,
            samples = samples,
            stsd = stsd,
        )

        RandomAccessFile(output, "rw").use { raf ->
            raf.seek(raf.length())
            raf.write(moov)
        }
        Log.i(TAG, "Appended moov (${moov.size} bytes) samples=${samples.size} hevc=$isHevc -> ${output.name}")
        return true
    }

    private fun buildAvcSampleEntry(width: Int, height: Int, sps: ByteArray, pps: ByteArray): ByteArray {
        val avcC = ByteBuffer.allocate(11 + sps.size + pps.size).order(ByteOrder.BIG_ENDIAN)
        avcC.put(1) // configurationVersion
        avcC.put(sps[1]) // AVCProfileIndication
        avcC.put(sps[2]) // profile_compatibility
        avcC.put(sps[3]) // AVCLevelIndication
        avcC.put(0xFF.toByte()) // lengthSizeMinusOne = 3
        avcC.put(0xE1.toByte()) // numOfSPS = 1
        avcC.putShort(sps.size.toShort())
        avcC.put(sps)
        avcC.put(1) // numOfPPS
        avcC.putShort(pps.size.toShort())
        avcC.put(pps)
        val avcCBytes = avcC.array().copyOf(avcC.position())

        // SampleEntry header later wrapped as avc1 box
        val body = ByteBuffer.allocate(78 + avcCBytes.size).order(ByteOrder.BIG_ENDIAN)
        body.put(ByteArray(6)) // reserved
        body.putShort(1) // data_reference_index
        body.putShort(0) // pre_defined
        body.putShort(0) // reserved
        body.putInt(0); body.putInt(0); body.putInt(0) // pre_defined
        body.putShort(width.toShort())
        body.putShort(height.toShort())
        body.putInt(0x00480000) // horizresolution 72 dpi
        body.putInt(0x00480000) // vertresolution
        body.putInt(0) // reserved
        body.putShort(1) // frame_count
        body.put(ByteArray(32)) // compressorname
        body.putShort(0x0018) // depth
        body.putShort((-1).toShort()) // pre_defined
        // avcC box
        body.putInt(8 + avcCBytes.size)
        body.put("avcC".toByteArray(Charsets.US_ASCII))
        body.put(avcCBytes)

        val bodyBytes = body.array().copyOf(body.position())
        return box("avc1", bodyBytes)
    }

    private fun buildHevcSampleEntry(
        width: Int,
        height: Int,
        vps: ByteArray?,
        sps: ByteArray,
        pps: ByteArray,
    ): ByteArray {
        // Minimal hvcC
        val arrays = mutableListOf<Pair<Int, ByteArray>>()
        if (vps != null) arrays.add(32 to vps)
        arrays.add(33 to sps)
        arrays.add(34 to pps)

        var arraysSize = 0
        for ((_, nal) in arrays) arraysSize += 5 + nal.size

        val hvcC = ByteBuffer.allocate(23 + arraysSize).order(ByteOrder.BIG_ENDIAN)
        hvcC.put(1) // configurationVersion
        // general_profile_space/tier/profile_idc etc. — fill conservative defaults from SPS if possible
        hvcC.put(1) // general_profile_space(2)|tier(1)|profile_idc(5) simplified
        hvcC.putInt(0x60000000) // general_profile_compatibility_flags
        hvcC.put(ByteArray(6)) // general_constraint_indicator_flags
        hvcC.put(93) // general_level_idc (Level 3.1-ish)
        hvcC.putShort(0xF000.toShort()) // min_spatial_segmentation_idc
        hvcC.put(0xFC.toByte()) // parallelismType
        hvcC.put(0xFC.toByte()) // chromaFormat
        hvcC.put(0xF8.toByte()) // bitDepthLumaMinus8
        hvcC.put(0xF8.toByte()) // bitDepthChromaMinus8
        hvcC.putShort(0) // avgFrameRate
        hvcC.put(0x0F.toByte()) // constantFrameRate|numTemporalLayers|temporalIdNested|lengthSizeMinusOne=3
        hvcC.put(arrays.size.toByte())
        for ((type, nal) in arrays) {
            hvcC.put(type.toByte()) // array_completeness(1)|reserved(1)|nal_unit_type(6) simplified
            hvcC.putShort(1) // numNalus
            hvcC.putShort(nal.size.toShort())
            hvcC.put(nal)
        }
        val hvcCBytes = hvcC.array().copyOf(hvcC.position())

        val body = ByteBuffer.allocate(78 + hvcCBytes.size).order(ByteOrder.BIG_ENDIAN)
        body.put(ByteArray(6))
        body.putShort(1)
        body.putShort(0)
        body.putShort(0)
        body.putInt(0); body.putInt(0); body.putInt(0)
        body.putShort(width.toShort())
        body.putShort(height.toShort())
        body.putInt(0x00480000)
        body.putInt(0x00480000)
        body.putInt(0)
        body.putShort(1)
        body.put(ByteArray(32))
        body.putShort(0x0018)
        body.putShort((-1).toShort())
        body.putInt(8 + hvcCBytes.size)
        body.put("hvcC".toByteArray(Charsets.US_ASCII))
        body.put(hvcCBytes)

        val bodyBytes = body.array().copyOf(body.position())
        return box("hvc1", bodyBytes)
    }

    private fun buildMoov(
        timescale: Int,
        duration: Long,
        sampleDelta: Int,
        samples: List<Sample>,
        stsd: ByteArray,
    ): ByteArray {
        val stts = buildStts(samples.size, sampleDelta)
        val stss = buildStss(samples)
        val stsz = buildStsz(samples)
        val stsc = buildStsc(samples.size)
        val stco = buildStco(samples)

        val stbl = box(
            "stbl",
            stsd + stts + stss + stsz + stsc + stco
        )
        val minf = box(
            "minf",
            box("vmhd", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)) +
                box("dinf", box("dref", run {
                    val entry = box("url ", byteArrayOf(0, 0, 0, 1))
                    val body = ByteBuffer.allocate(4 + entry.size).order(ByteOrder.BIG_ENDIAN)
                    body.putInt(1)
                    body.put(entry)
                    body.array()
                })) +
                stbl
        )
        val mdhd = run {
            val b = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            b.putInt(0) // version/flags
            b.putInt(0) // creation
            b.putInt(0) // modification
            b.putInt(timescale)
            b.putInt(duration.toInt())
            b.putShort(0x55c4.toShort()) // language und
            b.putShort(0)
            box("mdhd", b.array())
        }
        val hdlr = run {
            val name = "VideoHandler"
            val b = ByteBuffer.allocate(25 + name.length).order(ByteOrder.BIG_ENDIAN)
            b.putInt(0)
            b.putInt(0)
            b.put("vide".toByteArray(Charsets.US_ASCII))
            b.putInt(0); b.putInt(0); b.putInt(0)
            b.put(name.toByteArray(Charsets.US_ASCII))
            b.put(0)
            box("hdlr", b.array().copyOf(b.position()))
        }
        val mdia = box("mdia", mdhd + hdlr + minf)
        val tkhd = run {
            val b = ByteBuffer.allocate(84).order(ByteOrder.BIG_ENDIAN)
            b.putInt(0x00000003) // version/flags track enabled+in movie
            b.putInt(0); b.putInt(0)
            b.putInt(1) // track id
            b.putInt(0)
            b.putInt(duration.toInt())
            b.putInt(0); b.putInt(0)
            b.putShort(0); b.putShort(0)
            b.putShort(0); b.putShort(0)
            // matrix identity
            b.putInt(0x00010000); b.putInt(0); b.putInt(0)
            b.putInt(0); b.putInt(0x00010000); b.putInt(0)
            b.putInt(0); b.putInt(0); b.putInt(0x40000000)
            b.putInt(0) // width << 16 filled below
            // overwrite last 8 bytes for width/height later — allocate properly
            val arr = b.array()
            // Actually put width/height as 16.16
            val bb = ByteBuffer.wrap(arr).order(ByteOrder.BIG_ENDIAN)
            bb.position(76)
            // width/height unknown here — use 0; visual size is in sample entry
            bb.putInt(0)
            bb.putInt(0)
            box("tkhd", arr)
        }
        val trak = box("trak", tkhd + mdia)
        val mvhd = run {
            val b = ByteBuffer.allocate(100).order(ByteOrder.BIG_ENDIAN)
            b.putInt(0)
            b.putInt(0); b.putInt(0)
            b.putInt(timescale)
            b.putInt(duration.toInt())
            b.putInt(0x00010000) // rate
            b.putShort(0x0100) // volume
            b.putShort(0)
            b.putInt(0); b.putInt(0)
            b.putInt(0x00010000); b.putInt(0); b.putInt(0)
            b.putInt(0); b.putInt(0x00010000); b.putInt(0)
            b.putInt(0); b.putInt(0); b.putInt(0x40000000)
            b.putInt(0); b.putInt(0); b.putInt(0); b.putInt(0); b.putInt(0); b.putInt(0)
            b.putInt(2) // next_track_ID
            box("mvhd", b.array())
        }
        return box("moov", mvhd + trak)
    }

    private fun buildStts(sampleCount: Int, sampleDelta: Int): ByteArray {
        val b = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0)
        b.putInt(1)
        b.putInt(sampleCount)
        b.putInt(sampleDelta)
        return box("stts", b.array())
    }

    private fun buildStss(samples: List<Sample>): ByteArray {
        val syncIndexes = samples.mapIndexedNotNull { idx, s -> if (s.isSync) idx + 1 else null }
        val entries = if (syncIndexes.isEmpty()) listOf(1) else syncIndexes
        val b = ByteBuffer.allocate(8 + entries.size * 4).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0)
        b.putInt(entries.size)
        entries.forEach { b.putInt(it) }
        return box("stss", b.array())
    }

    private fun buildStsz(samples: List<Sample>): ByteArray {
        val b = ByteBuffer.allocate(12 + samples.size * 4).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0)
        b.putInt(0) // sample_size=0 => table
        b.putInt(samples.size)
        samples.forEach { b.putInt(it.size) }
        return box("stsz", b.array())
    }

    private fun buildStsc(sampleCount: Int): ByteArray {
        val b = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0)
        b.putInt(1)
        b.putInt(1) // first_chunk
        b.putInt(sampleCount) // samples_per_chunk
        b.putInt(1) // sample_description_index
        return box("stsc", b.array())
    }

    private fun buildStco(samples: List<Sample>): ByteArray {
        // One chunk starting at first sample offset.
        val b = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0)
        b.putInt(1)
        b.putInt(samples.first().offsetInFile.toInt())
        return box("stco", b.array())
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val b = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        b.putInt(size)
        b.put(type.toByteArray(Charsets.US_ASCII))
        b.put(payload)
        return b.array()
    }
}
