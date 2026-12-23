// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * The app's one screen, the phone version of the desktop window:
 * choose a source, accuracy and options, press Start, watch the transcript
 * appear, then open or share the Word document.
 *
 * The screen only collects settings and shows [Session.state]; the work
 * happens in [TranscriptionService].
 */
class MainActivity : ComponentActivity() {

    /** An audio file shared to the app from another app, if any. */
    private var sharedFile by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        sharedFile = sharedFileFrom(intent)
        setContent {
            VoiceToWordTheme {
                MainScreen(sharedFile = sharedFile, onSharedFileUsed = { sharedFile = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sharedFileFrom(intent)?.let { sharedFile = it }
    }

    /** "Share → Voice-to-Word" from a recorder or file manager. */
    private fun sharedFileFrom(intent: Intent?): Uri? =
        if (intent?.action == Intent.ACTION_SEND)
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        else null
}

/** Settings remembered between uses of the app. */
private class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var source: Source
        get() = runCatching { Source.valueOf(prefs.getString("source", null)!!) }.getOrDefault(Source.PHONE)
        set(v) = prefs.edit().putString("source", v.name).apply()
    var model: WhisperModel
        get() = WhisperModel.fromId(prefs.getString("model", null))
        set(v) = prefs.edit().putString("model", v.id).apply()
    var words: String
        get() = prefs.getString("words", "")!!
        set(v) = prefs.edit().putString("words", v).apply()
    var timestamps: Boolean
        get() = prefs.getBoolean("timestamps", false)
        set(v) = prefs.edit().putBoolean("timestamps", v).apply()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(sharedFile: Uri?, onSharedFileUsed: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val session by Session.state.collectAsStateWithLifecycle()

    var source by rememberSaveable { mutableStateOf(settings.source) }
    var model by rememberSaveable { mutableStateOf(settings.model) }
    var words by rememberSaveable { mutableStateOf(settings.words) }
    var timestamps by rememberSaveable { mutableStateOf(settings.timestamps) }
    var fileUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var fileName by rememberSaveable { mutableStateOf<String?>(null) }

    // A file shared from another app: switch to "Audio file" mode with it.
    LaunchedEffect(sharedFile) {
        if (sharedFile != null) {
            source = Source.FILE
            fileUri = sharedFile
            fileName = displayName(context, sharedFile)
            onSharedFileUsed()
        }
    }

    val busy = session.isActive

    fun startService(projectionCode: Int = 0, projectionData: Intent? = null) {
        settings.source = source; settings.model = model
        settings.words = words; settings.timestamps = timestamps
        TranscriptionService.start(context, source, model, words, timestamps,
            file = if (source == Source.FILE) fileUri else null, fileName = fileName,
            projectionCode = projectionCode, projectionData = projectionData)
    }

    // Android's "Start recording or casting?" prompt, for Phone audio.
    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startService(result.resultCode, result.data)
        } else {
            toast(context, "Phone audio needs that permission. Nothing is recorded until you allow it.")
        }
    }

    fun askForPhoneAudio() {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        // Android 14+: offer only "entire screen", which is what audio needs.
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        projectionLauncher.launch(intent)
    }

    // Microphone (needed for both live modes) and notification permissions.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val audioOk = granted[Manifest.permission.RECORD_AUDIO] ?: hasAudioPermission(context)
        if (!audioOk) {
            toast(context, "Voice-to-Word needs permission to record audio for this.")
        } else if (source == Source.PHONE) askForPhoneAudio()
        else startService()
    }

    fun onStart() {
        if (source == Source.FILE) {
            if (fileUri == null) { toast(context, "Choose an audio file first."); return }
            if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(context)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            } else startService()
            return
        }
        val needed = buildList {
            if (!hasAudioPermission(context)) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(context))
                add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
        else if (source == Source.PHONE) askForPhoneAudio()
        else startService()
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // Keep permission to read it even if the app is restarted.
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            fileUri = uri
            fileName = displayName(context, uri)
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Voice-to-Word") }) }) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ---- Listen to ----
            Text("Listen to", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val icons = mapOf(Source.PHONE to Icons.Filled.PhoneAndroid, Source.MIC to Icons.Filled.Mic,
                    Source.FILE to Icons.Filled.AudioFile)
                Source.entries.forEachIndexed { i, s ->
                    SegmentedButton(
                        selected = source == s,
                        onClick = { source = s },
                        enabled = !busy,
                        shape = SegmentedButtonDefaults.itemShape(i, Source.entries.size),
                        icon = { Icon(icons.getValue(s), null, Modifier.size(18.dp)) },
                    ) { Text(s.label, maxLines = 1) }
                }
            }
            Text(
                when (source) {
                    Source.PHONE -> "Records what other apps play, such as a page read aloud. Android will ask to " +
                        "share your screen: only the sound is used. Then switch to the app that's speaking."
                    Source.MIC -> "Listens through the microphone, for a voice playing on another device nearby."
                    Source.FILE -> "Transcribes a saved recording (mp3, m4a, wav, mp4…). You can also share a file " +
                        "to Voice-to-Word from another app."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (source == Source.FILE) {
                OutlinedButton(onClick = { filePicker.launch(arrayOf("audio/*", "video/*")) }, enabled = !busy) {
                    Icon(Icons.Filled.AudioFile, null)
                    Spacer(Modifier.width(8.dp))
                    Text(fileName ?: "Choose an audio file", maxLines = 1)
                }
            }

            // ---- Accuracy ----
            var menuOpen by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(expanded = menuOpen, onExpandedChange = { if (!busy) menuOpen = it }) {
                OutlinedTextField(
                    value = "${model.label} — ${model.note}",
                    onValueChange = {},
                    readOnly = true,
                    enabled = !busy,
                    label = { Text("Accuracy") },
                    supportingText = {
                        Text(if (ModelStore.isDownloaded(context, model)) "Downloaded"
                             else "Downloads ${model.sizeLabel} the first time (Wi-Fi recommended)")
                    },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(menuOpen) },
                    modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
                )
                ExposedDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    WhisperModel.entries.forEach { m ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(m.label, fontWeight = FontWeight.Medium)
                                    Text("${m.note} · ${m.sizeLabel}" +
                                        if (ModelStore.isDownloaded(context, m)) " · downloaded" else "",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            onClick = { model = m; menuOpen = false },
                        )
                    }
                }
            }

            // ---- Words to expect ----
            OutlinedTextField(
                value = words,
                onValueChange = { words = it },
                enabled = !busy,
                label = { Text("Words to expect") },
                placeholder = { Text("e.g. Kehinde Wiley, Nasher") },
                supportingText = { Text("Names or unusual terms, separated by commas, so they're spelled right") },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Add timestamps to each paragraph", Modifier.weight(1f))
                Switch(checked = timestamps, onCheckedChange = { timestamps = it }, enabled = !busy)
            }

            // ---- Start / Stop ----
            if (busy) {
                Button(
                    onClick = { TranscriptionService.stop(context) },
                    enabled = session.phase != Phase.STOPPING,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(8.dp)); Text("Stop")
                }
            } else {
                Button(onClick = { onStart() }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(8.dp))
                    Text(if (source == Source.FILE) "Transcribe file" else "Start listening")
                }
            }

            // ---- Status ----
            if (session.status.isNotEmpty()) {
                Text(session.status, style = MaterialTheme.typography.bodyMedium,
                    color = if (session.phase == Phase.ERROR) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface)
            }
            session.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }

            // ---- Live transcript ----
            if (session.transcript.isNotEmpty() || busy) {
                val scroll = rememberScrollState()
                LaunchedEffect(session.transcript) { scroll.animateScrollTo(scroll.maxValue) }
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    SelectionContainer {
                        Text(
                            session.transcript.ifEmpty { "The transcript will appear here…" },
                            Modifier.heightIn(min = 120.dp, max = 360.dp).verticalScroll(scroll).padding(14.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }

            // ---- The document ----
            val doc = session.documentUri
            if (doc != null && !busy) {
                Text("Saved to ${session.documentLabel}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { openDocument(context, doc) }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Spacer(Modifier.width(8.dp)); Text("Open")
                    }
                    OutlinedButton(onClick = { shareDocument(context, doc) }) {
                        Icon(Icons.Filled.Share, null); Spacer(Modifier.width(8.dp)); Text("Share")
                    }
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

// ------------------------------------------------------------------ helpers

private fun hasAudioPermission(c: Context) =
    ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun hasNotificationPermission(c: Context) = Build.VERSION.SDK_INT < 33 ||
    ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

private fun toast(c: Context, text: String) = Toast.makeText(c, text, Toast.LENGTH_LONG).show()

/** The file's name as shown in file managers. */
private fun displayName(c: Context, uri: Uri): String? =
    c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment

/** Open the transcript in Word, Google Docs or another app that reads .docx. */
private fun openDocument(c: Context, uri: Uri) {
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, TranscriptFile.MIME)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        c.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        toast(c, "No app here can open Word documents. Install Microsoft Word or Google Docs, or use Share.")
    }
}

/** Send the transcript by email, Drive, messages, etc. */
private fun shareDocument(c: Context, uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).setType(TranscriptFile.MIME)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    c.startActivity(Intent.createChooser(send, "Share transcript").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Colors: the phone's own wallpaper-based colors on Android 12+, blue otherwise. */
@Composable
private fun VoiceToWordTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary = Color(0xFF9DB7F0))
        else -> lightColorScheme(primary = Color(0xFF2F5496))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
