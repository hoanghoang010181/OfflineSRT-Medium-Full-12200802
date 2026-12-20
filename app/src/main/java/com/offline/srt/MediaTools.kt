package com.offline.srt

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MediaTools {
    private fun copyTempToTree(
        context: Context, tempFile: File, treeUri: Uri, mime: String, displayName: String
    ): String {
        val dir = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw RuntimeException("Không thể truy cập thư mục lưu đã chọn.")
        dir.findFile(displayName)?.delete()
        val created = dir.createFile(mime, displayName)
            ?: throw RuntimeException("Không thể tạo file $displayName.")
        FileInputStream(tempFile).use { input ->
            context.contentResolver.openOutputStream(created.uri)?.use { out ->
                input.copyTo(out)
            } ?: throw RuntimeException("Không thể ghi dữ liệu ra $displayName.")
        }
        tempFile.delete()
        return displayName
    }

    private fun writeWavHeader(out: FileOutputStream, sampleRate: Int, channels: Int) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(0)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1)
        header.putShort(channels.toShort()).putInt(sampleRate)
        header.putInt(sampleRate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII)).putInt(0)
        out.write(header.array())
    }

    private fun finalizeWavHeader(wavFile: File) {
        val totalAudioLen = (wavFile.length() - 44L).coerceAtLeast(0L)
        RandomAccessFile(wavFile, "rw").use { raf ->
            val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            raf.seek(4); buf.putInt((totalAudioLen + 36L).toInt()); raf.write(buf.array())
            buf.clear(); raf.seek(40); buf.putInt(totalAudioLen.toInt()); raf.write(buf.array())
        }
    }

    private fun extractPcm16Bytes(outBuf: ByteBuffer, size: Int, offset: Int, pcmEncoding: Int): ByteArray {
        outBuf.position(offset); outBuf.limit(offset + size); outBuf.order(ByteOrder.LITTLE_ENDIAN)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = outBuf.asFloatBuffer()
                val bytes = ByteArray(fb.remaining() * 2)
                val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                while (fb.hasRemaining()) sb.put((fb.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                bytes
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val bytes = ByteArray(size * 2)
                val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                for (i in 0 until size) sb.put((((outBuf.get().toInt() and 0xFF) - 128) shl 8).toShort())
                bytes
            }
            else -> ByteArray(size).also { outBuf.get(it) }
        }
    }

    fun extractAudioFromVideo(
        context: Context, videoUri: Uri, targetFormat: String, treeUri: Uri,
        baseName: String, isCancelled: () -> Boolean, onProgress: (Int) -> Unit
    ): String {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, videoUri, null)
        var audioTrackIdx = -1; var audioFmt: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                audioTrackIdx = i; audioFmt = f; break
            }
        }
        require(audioTrackIdx >= 0 && audioFmt != null) { "Video này không có kênh âm thanh." }
        val mime = audioFmt.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (audioFmt.containsKey(MediaFormat.KEY_DURATION)) audioFmt.getLong(MediaFormat.KEY_DURATION) else 0L
        extractor.selectTrack(audioTrackIdx)

        if (targetFormat == "m4a" && mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            val tempOut = File(context.cacheDir, "extract_${System.currentTimeMillis()}.m4a")
            val muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val outTrack = muxer.addTrack(audioFmt); muxer.start()
                val buf = ByteBuffer.allocate(512 * 1024); val info = MediaCodec.BufferInfo(); var lastPts = -1L
                while (true) {
                    if (isCancelled()) throw InterruptedException("Đã hủy tách audio")
                    val sz = extractor.readSampleData(buf, 0); if (sz < 0) break
                    val rawPts = extractor.sampleTime
                    val pts = if (rawPts <= lastPts) lastPts + 1 else rawPts; lastPts = pts
                    info.set(0, sz, pts, extractor.sampleFlags)
                    muxer.writeSampleData(outTrack, buf, info)
                    if (durationUs > 0) onProgress(((rawPts.toDouble() / durationUs) * 100).toInt().coerceIn(0, 99))
                    extractor.advance()
                }
                muxer.stop(); onProgress(100)
                return copyTempToTree(context, tempOut, treeUri, "audio/mp4", "${baseName}_audio.m4a")
            } finally {
                try { muxer.release() } catch (_: Exception) {}
                extractor.release(); if (tempOut.exists()) tempOut.delete()
            }
        }

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(audioFmt, null, null, 0); codec.start()
        var sampleRate = audioFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = audioFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        val tempWav = File(context.cacheDir, "extract_${System.currentTimeMillis()}.wav")
        val wavOut = FileOutputStream(tempWav); var headerWritten = false
        val bufInfo = MediaCodec.BufferInfo(); var inDone = false; var outDone = false
        try {
            while (!outDone) {
                if (isCancelled()) throw InterruptedException("Đã hủy tách audio")
                if (!inDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val sz = extractor.readSampleData(codec.getInputBuffer(inIdx)!!, 0)
                        if (sz < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else {
                            val pts = extractor.sampleTime
                            if (durationUs > 0) onProgress(((pts.toDouble() / durationUs) * if (targetFormat == "m4a") 50 else 100).toInt().coerceIn(0, 99))
                            codec.queueInputBuffer(inIdx, 0, sz, pts, 0); extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)
                        if (ob != null && bufInfo.size > 0) {
                            if (!headerWritten) { writeWavHeader(wavOut, sampleRate, channels); headerWritten = true }
                            wavOut.write(extractPcm16Bytes(ob, bufInfo.size, bufInfo.offset, pcmEncoding))
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    }
                }
            }
            if (!headerWritten) writeWavHeader(wavOut, sampleRate, channels)
            wavOut.close(); finalizeWavHeader(tempWav)
        } finally {
            try { wavOut.close() } catch (_: Exception) {}
            codec.stop(); codec.release(); extractor.release()
        }
        if (targetFormat == "wav") { onProgress(100); return copyTempToTree(context, tempWav, treeUri, "audio/wav", "${baseName}_audio.wav") }

        val tempM4a = File(context.cacheDir, "encode_${System.currentTimeMillis()}.m4a")
        try {
            encodeWavToAacM4a(tempWav, tempM4a, sampleRate, channels, isCancelled) { onProgress(50 + it / 2) }
            onProgress(100)
            return copyTempToTree(context, tempM4a, treeUri, "audio/mp4", "${baseName}_audio.m4a")
        } finally {
            if (tempWav.exists()) tempWav.delete(); if (tempM4a.exists()) tempM4a.delete()
        }
    }

    private fun encodeWavToAacM4a(
        wavFile: File, outM4a: File, sampleRate: Int, channels: Int, isCancelled: () -> Boolean, onProgress: (Int) -> Unit
    ) {
        val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000); setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); encoder.start()
        val muxer = MediaMuxer(outM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxTrack = -1; var muxStarted = false
        val totalPcmBytes = (wavFile.length() - 44L).coerceAtLeast(1L); var readBytesTotal = 0L
        val bytesPerSec = sampleRate * channels * 2.0
        val info = MediaCodec.BufferInfo(); var inDone = false; var outDone = false; val readBuf = ByteArray(16 * 1024)
        FileInputStream(wavFile).use { fis ->
            fis.skip(44)
            try {
                while (!outDone) {
                    if (isCancelled()) throw InterruptedException("Đã hủy mã hóa AAC")
                    if (!inDone) {
                        val inIdx = encoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val ib = encoder.getInputBuffer(inIdx)!!; ib.clear()
                            val n = fis.read(readBuf, 0, minOf(readBuf.size, ib.remaining()))
                            val ptsUs = ((readBytesTotal / bytesPerSec) * 1_000_000.0).toLong()
                            if (n <= 0) { encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else {
                                ib.put(readBuf, 0, n); readBytesTotal += n
                                encoder.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                                onProgress(((readBytesTotal * 100) / totalPcmBytes).toInt().coerceIn(0, 99))
                            }
                        }
                    }
                    val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { muxTrack = muxer.addTrack(encoder.outputFormat); muxer.start(); muxStarted = true }
                        outIdx >= 0 -> {
                            val ob = encoder.getOutputBuffer(outIdx)
                            if (ob != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                                ob.position(info.offset); ob.limit(info.offset + info.size); muxer.writeSampleData(muxTrack, ob, info)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                        }
                    }
                }
                if (muxStarted) muxer.stop()
            } finally { try { muxer.release() } catch (_: Exception) {}; encoder.stop(); encoder.release() }
        }
    }

    fun splitMediaEqualParts(
        context: Context, mediaUri: Uri, intervalSeconds: Int, treeUri: Uri,
        baseName: String, isCancelled: () -> Boolean, onProgress: (Int) -> Unit
    ): List<String> {
        require(intervalSeconds >= 1) { "Khoảng thời gian cắt phải từ 1 giây trở lên." }
        val extractor = MediaExtractor(); extractor.setDataSource(context, mediaUri, null)
        var videoTrackIdx = -1; var audioTrackIdx = -1; var videoFmt: MediaFormat? = null; var audioFmt: MediaFormat? = null; var maxDurationUs = 0L
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i); val m = f.getString(MediaFormat.KEY_MIME) ?: ""
            val d = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            if (d > maxDurationUs) maxDurationUs = d
            if (m.startsWith("video/") && videoTrackIdx < 0) { videoTrackIdx = i; videoFmt = f }
            else if (m.startsWith("audio/") && audioTrackIdx < 0) { audioTrackIdx = i; audioFmt = f }
        }
        val intervalUs = intervalSeconds * 1_000_000L; val savedNames = mutableListOf<String>()

        if (videoTrackIdx < 0 && audioTrackIdx >= 0 && audioFmt?.getString(MediaFormat.KEY_MIME) == "audio/mpeg") {
            extractor.selectTrack(audioTrackIdx); val buf = ByteBuffer.allocate(64 * 1024)
            var partIndex = 1; var nextCutUs = intervalUs
            var tempFile = File(context.cacheDir, "split_mp3_${System.currentTimeMillis()}_$partIndex.mp3")
            var fos = FileOutputStream(tempFile); var hasData = false
            try {
                while (true) {
                    if (isCancelled()) throw InterruptedException("Đã hủy cắt MP3")
                    val sz = extractor.readSampleData(buf, 0); if (sz < 0) break
                    val pts = extractor.sampleTime
                    if (pts >= nextCutUs && hasData) {
                        fos.close()
                        savedNames.add(copyTempToTree(context, tempFile, treeUri, "audio/mpeg", "${baseName}_part${String.format("%03d", partIndex)}.mp3"))
                        partIndex++; while (pts >= nextCutUs) nextCutUs += intervalUs
                        tempFile = File(context.cacheDir, "split_mp3_${System.currentTimeMillis()}_$partIndex.mp3")
                        fos = FileOutputStream(tempFile); hasData = false
                    }
                    val arr = ByteArray(sz); buf.rewind(); buf.get(arr); fos.write(arr); hasData = true
                    if (maxDurationUs > 0) onProgress(((pts.toDouble() / maxDurationUs) * 100).toInt().coerceIn(0, 99))
                    extractor.advance()
                }
                fos.close()
                if (hasData) savedNames.add(copyTempToTree(context, tempFile, treeUri, "audio/mpeg", "${baseName}_part${String.format("%03d", partIndex)}.mp3")) else tempFile.delete()
                onProgress(100); return savedNames
            } finally { try { fos.close() } catch (_: Exception) {}; extractor.release(); if (tempFile.exists()) tempFile.delete() }
        }

        val vMime = videoFmt?.getString(MediaFormat.KEY_MIME) ?: ""; val aMime = audioFmt?.getString(MediaFormat.KEY_MIME) ?: ""
        val isWebM = vMime.contains("vp8") || vMime.contains("vp9") || aMime.contains("opus") || aMime.contains("vorbis")
        val canUseMuxer = videoTrackIdx >= 0 || aMime == MediaFormat.MIMETYPE_AUDIO_AAC || aMime == MediaFormat.MIMETYPE_AUDIO_AMR_NB || aMime == MediaFormat.MIMETYPE_AUDIO_AMR_WB
        if (canUseMuxer) {
            val muxFormat = if (isWebM) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            val ext = if (isWebM) "webm" else if (videoTrackIdx >= 0) "mp4" else "m4a"
            val outMime = if (isWebM) "video/webm" else if (videoTrackIdx >= 0) "video/mp4" else "audio/mp4"
            val selectedTracks = mutableListOf<Int>()
            if (videoTrackIdx >= 0) { extractor.selectTrack(videoTrackIdx); selectedTracks.add(videoTrackIdx) }
            if (audioTrackIdx >= 0) {
                val ok = if (isWebM) (aMime.contains("opus") || aMime.contains("vorbis")) else (aMime == MediaFormat.MIMETYPE_AUDIO_AAC || aMime == "audio/3gpp" || aMime == "audio/amr-wb")
                if (ok) { extractor.selectTrack(audioTrackIdx); selectedTracks.add(audioTrackIdx) }
            }
            require(selectedTracks.isNotEmpty()) { "Định dạng media chưa hỗ trợ cắt trực tiếp." }
            var partIndex = 1; var partBasePtsUs = -1L; var nextCutUs = intervalUs
            var tempFile = File(context.cacheDir, "split_${System.currentTimeMillis()}_$partIndex.$ext")
            var muxer = MediaMuxer(tempFile.absolutePath, muxFormat)
            val trackMap = mutableMapOf<Int, Int>(); val lastTrackPts = mutableMapOf<Int, Long>()
            fun startNewMuxer() {
                trackMap.clear(); lastTrackPts.clear()
                if (videoTrackIdx in selectedTracks && videoFmt != null) trackMap[videoTrackIdx] = muxer.addTrack(videoFmt)
                if (audioTrackIdx in selectedTracks && audioFmt != null) trackMap[audioTrackIdx] = muxer.addTrack(audioFmt)
                muxer.start()
            }
            startNewMuxer()
            val buf = ByteBuffer.allocate(1024 * 1024); val info = MediaCodec.BufferInfo(); var hasSamples = false
            try {
                while (true) {
                    if (isCancelled()) throw InterruptedException("Đã hủy cắt media")
                    val sz = extractor.readSampleData(buf, 0); if (sz < 0) break
                    val trackIdx = extractor.sampleTrackIndex
                    if (trackMap[trackIdx] == null) { extractor.advance(); continue }
                    val pts = extractor.sampleTime; val flags = extractor.sampleFlags
                    if (partBasePtsUs < 0L) partBasePtsUs = pts
                    val shouldCut = if (videoTrackIdx >= 0) trackIdx == videoTrackIdx && (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0 && pts >= nextCutUs && hasSamples else pts >= nextCutUs && hasSamples
                    if (shouldCut) {
                        muxer.stop(); muxer.release()
                        savedNames.add(copyTempToTree(context, tempFile, treeUri, outMime, "${baseName}_part${String.format("%03d", partIndex)}.$ext"))
                        partIndex++; partBasePtsUs = pts; while (pts >= nextCutUs) nextCutUs += intervalUs
                        tempFile = File(context.cacheDir, "split_${System.currentTimeMillis()}_$partIndex.$ext")
                        muxer = MediaMuxer(tempFile.absolutePath, muxFormat); startNewMuxer(); hasSamples = false
                    }
                    val relPts = (pts - partBasePtsUs).coerceAtLeast(0L)
                    val safePts = if (relPts <= (lastTrackPts[trackIdx] ?: -1L)) (lastTrackPts[trackIdx] ?: -1L) + 1 else relPts
                    lastTrackPts[trackIdx] = safePts
                    info.set(0, sz, safePts, flags); muxer.writeSampleData(trackMap[trackIdx]!!, buf, info); hasSamples = true
                    if (maxDurationUs > 0) onProgress(((pts.toDouble() / maxDurationUs) * 100).toInt().coerceIn(0, 99))
                    extractor.advance()
                }
                if (hasSamples) {
                    muxer.stop(); muxer.release()
                    savedNames.add(copyTempToTree(context, tempFile, treeUri, outMime, "${baseName}_part${String.format("%03d", partIndex)}.$ext"))
                } else { try { muxer.release() } catch (_: Exception) {}; tempFile.delete() }
                onProgress(100); return savedNames
            } finally { try { muxer.release() } catch (_: Exception) {}; extractor.release(); if (tempFile.exists()) tempFile.delete() }
        }

        require(audioTrackIdx >= 0 && audioFmt != null) { "Không tìm thấy track âm thanh." }
        extractor.selectTrack(audioTrackIdx)
        val codec = MediaCodec.createDecoderByType(aMime); codec.configure(audioFmt, null, null, 0); codec.start()
        var sampleRate = audioFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var channels = audioFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT; var partIndex = 1; var bytesWritten = 0L
        var maxBytesPerPart = intervalSeconds.toLong() * sampleRate * channels * 2L
        var tempWav = File(context.cacheDir, "split_wav_${System.currentTimeMillis()}_$partIndex.wav")
        var wavOut = FileOutputStream(tempWav); var headerWritten = false
        val bufInfo = MediaCodec.BufferInfo(); var inDone = false; var outDone = false
        try {
            while (!outDone) {
                if (isCancelled()) throw InterruptedException("Đã hủy cắt audio")
                if (!inDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val sz = extractor.readSampleData(codec.getInputBuffer(inIdx)!!, 0)
                        if (sz < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else {
                            val pts = extractor.sampleTime
                            if (maxDurationUs > 0) onProgress(((pts.toDouble() / maxDurationUs) * 100).toInt().coerceIn(0, 99))
                            codec.queueInputBuffer(inIdx, 0, sz, pts, 0); extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        maxBytesPerPart = intervalSeconds.toLong() * sampleRate * channels * 2L
                    }
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)
                        if (ob != null && bufInfo.size > 0) {
                            val pcmBytes = extractPcm16Bytes(ob, bufInfo.size, bufInfo.offset, pcmEncoding)
                            var offset = 0
                            while (offset < pcmBytes.size) {
                                if (!headerWritten) { writeWavHeader(wavOut, sampleRate, channels); headerWritten = true }
                                val chunk = minOf(pcmBytes.size - offset, (maxBytesPerPart - bytesWritten).toInt().coerceAtLeast(0))
                                if (chunk > 0) { wavOut.write(pcmBytes, offset, chunk); bytesWritten += chunk; offset += chunk }
                                if (bytesWritten >= maxBytesPerPart) {
                                    wavOut.close(); finalizeWavHeader(tempWav)
                                    savedNames.add(copyTempToTree(context, tempWav, treeUri, "audio/wav", "${baseName}_part${String.format("%03d", partIndex)}.wav"))
                                    partIndex++; bytesWritten = 0L
                                    tempWav = File(context.cacheDir, "split_wav_${System.currentTimeMillis()}_$partIndex.wav")
                                    wavOut = FileOutputStream(tempWav); headerWritten = false
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    }
                }
            }
            wavOut.close()
            if (headerWritten && bytesWritten > 0L) {
                finalizeWavHeader(tempWav)
                savedNames.add(copyTempToTree(context, tempWav, treeUri, "audio/wav", "${baseName}_part${String.format("%03d", partIndex)}.wav"))
            } else tempWav.delete()
            onProgress(100); return savedNames
        } finally { try { wavOut.close() } catch (_: Exception) {}; codec.stop(); codec.release(); extractor.release(); if (tempWav.exists()) tempWav.delete() }
    }
}
