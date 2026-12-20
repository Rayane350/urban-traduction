package com.example.videodubber

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

const val SAMPLE_RATE = 24000

fun findTrack(ex: MediaExtractor, prefix: String): Int {
    for (i in 0 until ex.trackCount) {
        if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
    }
    return -1
}

/** Copie la piste audio d'origine dans un .m4a, sans la ré-encoder. */
fun extractAudio(video: File, out: File) {
    val ex = MediaExtractor()
    ex.setDataSource(video.absolutePath)
    val idx = findTrack(ex, "audio/")
    if (idx < 0) { ex.release(); throw IllegalStateException("Cette vidéo n'a pas de piste audio.") }
    ex.selectTrack(idx)
    val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val track = muxer.addTrack(ex.getTrackFormat(idx))
    muxer.start()
    val buf = ByteBuffer.allocate(1 shl 20)
    val info = MediaCodec.BufferInfo()
    while (true) {
        val size = ex.readSampleData(buf, 0)
        if (size < 0) break
        info.set(0, size, ex.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, buf, info)
        ex.advance()
    }
    muxer.stop(); muxer.release(); ex.release()
}

fun videoDurationSeconds(video: File): Double {
    val r = MediaMetadataRetriever()
    r.setDataSource(video.absolutePath)
    val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
    r.release()
    return ms / 1000.0
}

/** Accélère un clip PCM (interpolation linéaire). factor >= 1. */
fun speedUp(pcm: ShortArray, factor: Double): ShortArray {
    if (factor <= 1.001) return pcm
    val n = (pcm.size / factor).toInt()
    val out = ShortArray(n)
    for (i in 0 until n) {
        val pos = i * factor
        val a = pos.toInt()
        val b = min(a + 1, pcm.size - 1)
        val f = pos - a
        out[i] = (pcm[a] * (1 - f) + pcm[b] * f).toInt().toShort()
    }
    return out
}

fun bytesToShorts(b: ByteArray): ShortArray {
    val s = ShortArray(b.size / 2)
    ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
    return s
}

/** Encode le PCM mono 24 kHz en AAC, remplace la piste audio de la vidéo et écrit le MP4. */
fun encodeAndMux(video: File, pcm: ByteArray, out: File) {
    // 1. Encodage AAC en mémoire
    val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_BIT_RATE, 64000)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
    }
    val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    enc.start()

    val chunks = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
    var audioFormat: MediaFormat? = null
    var pos = 0
    var inputDone = false
    var outDone = false
    while (!outDone) {
        if (!inputDone) {
            val i = enc.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val ib = enc.getInputBuffer(i)!!
                ib.clear()
                val n = min(ib.remaining(), pcm.size - pos)
                val pts = pos / 2 * 1_000_000L / SAMPLE_RATE
                if (n <= 0) {
                    enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    ib.put(pcm, pos, n)
                    enc.queueInputBuffer(i, 0, n, pts, 0)
                    pos += n
                }
            }
        }
        val info = MediaCodec.BufferInfo()
        val o = enc.dequeueOutputBuffer(info, 10_000)
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            audioFormat = enc.outputFormat
        } else if (o >= 0) {
            val ob = enc.getOutputBuffer(o)!!
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val bytes = ByteArray(info.size)
                ob.position(info.offset); ob.limit(info.offset + info.size); ob.get(bytes)
                val copy = MediaCodec.BufferInfo()
                copy.set(0, info.size, info.presentationTimeUs, info.flags)
                chunks.add(bytes to copy)
            }
            enc.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
        }
    }
    enc.stop(); enc.release()

    // 2. Muxage : vidéo d'origine copiée + nouvelle piste audio
    val ex = MediaExtractor()
    ex.setDataSource(video.absolutePath)
    val vIdx = findTrack(ex, "video/")
    if (vIdx < 0) throw IllegalStateException("Pas de piste vidéo.")
    ex.selectTrack(vIdx)
    val vFormat = ex.getTrackFormat(vIdx)

    val r = MediaMetadataRetriever()
    r.setDataSource(video.absolutePath)
    val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
    r.release()

    val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    muxer.setOrientationHint(rotation)
    val vTrack = muxer.addTrack(vFormat)
    val aTrack = muxer.addTrack(audioFormat ?: throw IllegalStateException("Encodage audio échoué."))
    muxer.start()

    for ((bytes, info) in chunks) {
        muxer.writeSampleData(aTrack, ByteBuffer.wrap(bytes), info)
    }
    val maxSize = if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
        vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 2 shl 20
    val buf = ByteBuffer.allocate(maxOf(maxSize, 1 shl 20))
    val vInfo = MediaCodec.BufferInfo()
    while (true) {
        val size = ex.readSampleData(buf, 0)
        if (size < 0) break
        val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        vInfo.set(0, size, ex.sampleTime, flags)
        muxer.writeSampleData(vTrack, buf, vInfo)
        ex.advance()
    }
    muxer.stop(); muxer.release(); ex.release()
}
