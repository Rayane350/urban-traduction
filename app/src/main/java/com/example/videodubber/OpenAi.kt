package com.example.videodubber

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class Seg(val start: Double, val end: Double, val text: String, var translated: String = "")

object OpenAi {
    private const val BASE = "https://api.openai.com/v1"
    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    private fun execute(req: Request): ByteArray {
        client.newCall(req).execute().use { r ->
            val bytes = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) {
                val msg = runCatching {
                    JSONObject(String(bytes)).getJSONObject("error").getString("message")
                }.getOrDefault("HTTP ${r.code}")
                throw IOException(msg)
            }
            return bytes
        }
    }

    /** Whisper : renvoie les segments horodatés et la langue détectée. */
    fun transcribe(key: String, audio: File): Pair<List<Seg>, String> {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", "whisper-1")
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .addFormDataPart("file", audio.name, audio.asRequestBody("audio/mp4".toMediaType()))
            .build()
        val res = JSONObject(String(execute(
            Request.Builder().url("$BASE/audio/transcriptions")
                .header("Authorization", "Bearer $key").post(body).build()
        )))
        val arr = res.optJSONArray("segments") ?: JSONArray()
        val segs = (0 until arr.length()).mapNotNull {
            val o = arr.getJSONObject(it)
            val t = o.getString("text").trim()
            if (t.isEmpty()) null else Seg(o.getDouble("start"), o.getDouble("end"), t)
        }
        return segs to res.optString("language", "inconnue")
    }

    /** Traduction par lots de 40 phrases, avec la durée de chaque phrase comme contrainte. */
    fun translate(key: String, segs: List<Seg>, source: String, target: String) {
        for (batch in segs.chunked(40)) {
            val payload = JSONArray()
            batch.forEachIndexed { i, s ->
                payload.put(JSONObject().put("id", i).put("text", s.text)
                    .put("seconds", Math.round((s.end - s.start) * 10) / 10.0))
            }
            val system = "Tu es un traducteur de doublage. Traduis chaque phrase de $source vers $target. " +
                "Le texte sera lu à voix haute : style naturel et oral, longueur adaptée à la durée " +
                "'seconds'. Réponds en JSON : {\"segments\": [{\"id\": n, \"text\": \"...\"}]} avec les mêmes id."
            val req = JSONObject()
                .put("model", "gpt-4o-mini")
                .put("response_format", JSONObject().put("type", "json_object"))
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", payload.toString())))
            val res = JSONObject(String(execute(
                Request.Builder().url("$BASE/chat/completions")
                    .header("Authorization", "Bearer $key")
                    .post(req.toString().toRequestBody("application/json".toMediaType())).build()
            )))
            val content = res.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val out = JSONObject(content).getJSONArray("segments")
            val byId = (0 until out.length()).associate {
                out.getJSONObject(it).getInt("id") to out.getJSONObject(it).getString("text")
            }
            batch.forEachIndexed { i, s -> s.translated = byId[i] ?: s.text }
        }
    }

    /** Synthèse vocale : PCM brut 16 bits, mono, 24 kHz, little-endian. */
    fun speak(key: String, text: String, voice: String): ByteArray {
        val req = JSONObject().put("model", "gpt-4o-mini-tts").put("voice", voice)
            .put("input", text).put("response_format", "pcm")
        return execute(
            Request.Builder().url("$BASE/audio/speech")
                .header("Authorization", "Bearer $key")
                .post(req.toString().toRequestBody("application/json".toMediaType())).build()
        )
    }
}
