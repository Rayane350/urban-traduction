package com.example.videodubber

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

val LANGUAGES = listOf("Français", "English", "Español", "Deutsch", "Italiano", "Português",
    "العربية", "中文", "日本語", "한국어", "Русский", "Türkçe", "हिन्दी")
val VOICES = listOf("alloy", "ash", "coral", "echo", "fable", "nova", "onyx", "sage", "shimmer")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)  // le traitement s'arrête en arrière-plan
        setContent { MaterialTheme { Surface { Screen() } } }
    }
}

@Composable
fun Dropdown(label: String, value: String, options: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(value) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { o -> DropdownMenuItem(text = { Text(o) }, onClick = { onPick(o); open = false }) }
            }
        }
    }
}

@Composable
fun Screen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE) }

    var video by remember { mutableStateOf<Uri?>(null) }
    var lang by remember { mutableStateOf(LANGUAGES[1]) }
    var voice by remember { mutableStateOf(VOICES[0]) }
    var key by remember { mutableStateOf(prefs.getString("key", "") ?: "") }
    var running by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf("") }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { video = it }

    Column(
        Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("🎬 Doublage vidéo", style = MaterialTheme.typography.headlineMedium)
        Text("Détecte la langue, traduit et génère une voix dans la langue choisie.")

        OutlinedButton({ picker.launch("video/*") }, Modifier.fillMaxWidth(), enabled = !running) {
            Text(if (video == null) "Choisir une vidéo" else "Vidéo choisie ✓ (changer)")
        }
        Dropdown("Traduire vers", lang, LANGUAGES) { lang = it }
        Dropdown("Voix", voice, VOICES) { voice = it }
        OutlinedTextField(
            value = key, onValueChange = { key = it },
            label = { Text("Clé API OpenAI") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )

        Button(
            enabled = !running && video != null && key.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                prefs.edit().putString("key", key.trim()).apply()
                running = true; error = null; result = null; progress = 0f
                scope.launch {
                    try {
                        val file = withContext(Dispatchers.IO) {
                            dubVideo(ctx, video!!, lang, voice, key.trim()) { s, p -> step = s; progress = p }
                        }
                        result = withContext(Dispatchers.IO) { saveToMovies(ctx, file) }
                    } catch (e: Throwable) {
                        error = e.message ?: e.toString()
                    } finally { running = false }
                }
            },
        ) { Text("Lancer le doublage") }

        if (running) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Text(step)
            Text("Gardez l'écran allumé et l'application ouverte.", style = MaterialTheme.typography.bodySmall)
        }
        error?.let { Text("Erreur : $it", color = MaterialTheme.colorScheme.error) }
        result?.let { uri ->
            Text("Terminé ! Enregistrée dans Films/VideoDubber.")
            Button({
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }, Modifier.fillMaxWidth()) { Text("▶ Ouvrir") }
            OutlinedButton({
                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
            }, Modifier.fillMaxWidth()) { Text("Partager") }
        }
    }
}

fun saveToMovies(ctx: Context, file: File): Uri {
    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "video_doublee_${System.currentTimeMillis()}.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoDubber")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
    ctx.contentResolver.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
    return uri
}
