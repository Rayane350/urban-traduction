package com.example.videodubber

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

private const val MAX_SPEEDUP = 1.4
private const val MAX_AUDIO_BYTES = 24L * 1024 * 1024  // limite de 25 Mo de Whisper

/** Pipeline complet. À appeler hors du thread principal. Renvoie le fichier MP4 doublé. */
fun dubVideo(
    ctx: Context, uri: Uri, lang: String, voice: String, key: String,
    progress: (String, Float) -> Unit,
): File {
    val dir = File(ctx.cacheDir, "job").apply { deleteRecursively(); mkdirs() }

    progress("Copie de la vidéo", 0.02f)
    val video = File(dir, "input.mp4")
    ctx.contentResolver.openInputStream(uri)!!.use { i -> video.outputStream().use { o -> i.copyTo(o) } }

    progress("Extraction de l'audio", 0.08f)
    val audio = File(dir, "audio.m4a")
    extractAudio(video, audio)
    if (audio.length() > MAX_AUDIO_BYTES) {
        throw IllegalStateException("Audio trop long (> 25 Mo, environ 25 min). Utilisez une vidéo plus courte.")
    }
    val total = videoDurationSeconds(video)

    progress("Transcription", 0.15f)
    val (segs, source) = OpenAi.transcribe(key, audio)
    if (segs.isEmpty()) throw IllegalStateException("Aucune parole détectée.")

    progress("Traduction ($source → $lang)", 0.30f)
    OpenAi.translate(key, segs, source, lang)

    val totalSamples = (total * SAMPLE_RATE).toInt() + SAMPLE_RATE
    val bytes = ByteArray(totalSamples * 2)
    val mix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

    segs.forEachIndexed { i, s ->
        progress("Voix ${i + 1}/${segs.size}", 0.35f + 0.55f * (i + 1) / segs.size)
        val clip = bytesToShorts(OpenAi.speak(key, s.translated, voice))
        val slotEnd = if (i + 1 < segs.size) segs[i + 1].start else total
        val slot = max(slotEnd - s.start, 0.5)
        val speed = min(max(clip.size.toDouble() / SAMPLE_RATE / slot, 1.0), MAX_SPEEDUP)
        val pcm = speedUp(clip, speed)
        val start = (s.start * SAMPLE_RATE).toInt()
        val n = min(pcm.size, totalSamples - start)
        for (k in 0 until n) {
            val sum = mix.get(start + k) + pcm[k]
            mix.put(start + k, sum.coerceIn(-32768, 32767).toShort())
        }
    }

    progress("Assemblage de la vidéo", 0.93f)
    val out = File(dir, "video_doublee.mp4")
    encodeAndMux(video, bytes, out)
    progress("Terminé", 1f)
    return out
}
