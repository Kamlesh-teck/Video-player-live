package com.example.iptvplayer

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import java.io.File
import java.net.URL

data class Channel(
    val name: String,
    val url: String,
    val group: String,
    val logo: String
)

val groupRegex = Regex("group-title=\"([^\"]*)\"")
val logoRegex = Regex("tvg-logo=\"([^\"]*)\"")

var pipAllowed = false
var inPip by mutableStateOf(false)

fun parseM3u(text: String): List<Channel> {
    val list = mutableListOf<Channel>()
    var name: String? = null
    var group = ""
    var logo = ""
    for (raw in text.lines()) {
        val line = raw.trim()
        if (line.startsWith("#EXTINF")) {
            name = line.substringAfterLast(",").trim()
            group = groupRegex.find(line)?.groupValues?.get(1)?.trim() ?: ""
            logo = logoRegex.find(line)?.groupValues?.get(1)?.trim() ?: ""
        } else if (line.isNotEmpty() && !line.startsWith("#")) {
            list.add(Channel(if (name.isNullOrBlank()) line else name, line, group, logo))
            name = null
            group = ""
            logo = ""
        }
    }
    return list
}

fun buildM3u(list: List<Channel>): String {
    val sb = StringBuilder("#EXTM3U\n")
    for (c in list) {
        val g = c.group.replace("\"", "'")
        val l = c.logo.replace("\"", "'")
        sb.append("#EXTINF:-1 tvg-logo=\"$l\" group-title=\"$g\",${c.name}\n")
        sb.append(c.url).append("\n")
    }
    return sb.toString()
}

@Composable
fun OptionRow(text: String, onClick: () -> Unit) {
    Text(
        text,
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp)
    )
    HorizontalDivider()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val sp = getSharedPreferences("iptv", MODE_PRIVATE)
            var themeMode by remember { mutableStateOf(sp.getInt("theme", 0)) }
            val dark = when (themeMode) {
                1 -> false
                2 -> true
                3 -> true
                else -> isSystemInDarkTheme()
            }
            val scheme = when {
                themeMode == 3 -> darkColorScheme(background = Color.Black, surface = Color.Black)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) {
                    IptvApp(themeMode) { m ->
                        themeMode = m
                        sp.edit().putInt("theme", m).apply()
                    }
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pipAllowed && Build.VERSION.SDK_INT >= 26) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .build()
                )
            } catch (e: Exception) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.media3.common.util.UnstableApi::class)
@Composable
fun IptvApp(themeMode: Int, onThemeChange: (Int) -> Unit) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val prefs = remember { context.getSharedPreferences("iptv", Context.MODE_PRIVATE) }
    val player = remember { ExoPlayer.Builder(context).build() }
    val recorder = remember { Recorder() }
    val recDir = remember {
        (context.getExternalFilesDir("Recordings") ?: context.filesDir).also { it.mkdirs() }
    }

    val resizeModes = remember {
        listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        )
    }
    val resizeLabels = listOf("Fit", "Zoom", "Fill")

    var buffering by remember { mutableStateOf(false) }
    var playError by remember { mutableStateOf<String?>(null) }
    var retryCount by remember { mutableStateOf(0) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var dialog by remember { mutableStateOf("") }
    var pipRequest by remember { mutableStateOf(false) }
    var resizeIdx by remember { mutableStateOf(prefs.getInt("resize", 0).coerceIn(0, 2)) }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    playError = null
                    retryCount = 0
                }
            }

            override fun onTracksChanged(t: Tracks) {
                tracks = t
            }

            override fun onPlayerError(error: PlaybackException) {
                val code = error.errorCodeName
                val reason = when {
                    code.contains("NETWORK") || code.contains("TIMEOUT") ->
                        "Internet ya server nahi mil raha"
                    code.contains("BAD_HTTP_STATUS") ->
                        "Link band ya expire hai (403/404)"
                    code.contains("PARSING") ->
                        "Stream ka format kharab hai"
                    code.contains("DECODER") || code.contains("DECODING") ->
                        "Phone ye video/audio format nahi chala sakta"
                    else -> "Unknown error"
                }
                playError = "$reason\n($code)"
                retryCount++
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    var link by remember { mutableStateOf(prefs.getString("link", "") ?: "") }
    var channels by remember { mutableStateOf(listOf<Channel>()) }
    var selected by remember {
        mutableStateOf<Channel?>(
            (prefs.getString("last", "") ?: "").split("\t").let {
                if (it.size == 4) Channel(it[0], it[3], it[1], it[2]) else null
            }
        )
    }
    var status by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var fullscreen by remember { mutableStateOf(false) }
    var group by remember { mutableStateOf("All") }
    var tab by remember { mutableStateOf(0) }
    var showGroups by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var plName by remember { mutableStateOf("") }
    var activePl by remember { mutableStateOf(prefs.getString("activePl", "") ?: "") }
    var playlists by remember {
        mutableStateOf(
            (prefs.getString("playlists", "") ?: "")
                .split("\n")
                .filter { it.contains("|") }
                .map { it.substringBefore("|") to it.substringAfter("|") }
        )
    }
    var recording by remember { mutableStateOf(false) }
    var recSeconds by remember { mutableStateOf(0) }
    var recName by remember { mutableStateOf("") }
    var currentRecFile by remember { mutableStateOf<File?>(null) }
    var recFiles by remember { mutableStateOf(listOf<File>()) }
    var favList by remember {
        mutableStateOf(
            (prefs.getString("favch", "") ?: "")
                .split("\n")
                .map { it.split("\t") }
                .filter { it.size == 4 }
                .map { Channel(it[0], it[3], it[1], it[2]) }
        )
    }
    val favs = favList.map { it.url }.toSet()

    SideEffect {
        pipAllowed = selected != null
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                activity.setPictureInPictureParams(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .setAutoEnterEnabled(pipAllowed)
                        .build()
                )
            } catch (_: Exception) {}
        }
    }

    fun savePlaylists(list: List<Pair<String, String>>) {
        playlists = list
        prefs.edit().putString(
            "playlists",
            list.joinToString("\n") { it.first + "|" + it.second }
        ).apply()
    }

    fun saveFavs(list: List<Channel>) {
        favList = list
        prefs.edit().putString(
            "favch",
            list.joinToString("\n") {
                listOf(
                    it.name.replace("\t", " ").replace("\n", " "),
                    it.group.replace("\t", " "),
                    it.logo.replace("\t", " "),
                    it.url
                ).joinToString("\t")
            }
        ).apply()
    }

    fun toggleFav(ch: Channel) {
        if (ch.url in favs) saveFavs(favList.filter { it.url != ch.url })
        else saveFavs(favList + ch)
    }

    fun setActive(key: String) {
        activePl = key
        prefs.edit().putString("activePl", key).apply()
    }

    fun loadFile(path: String) {
        val f = File(path)
        if (!f.exists()) {
            status = "File nahi mili"
            return
        }
        val result = parseM3u(f.readText())
        channels = result
        prefs.edit().putBoolean("useFile", true).putString("localPath", path).apply()
        setActive("file:$path")
        status = "${result.size} channels (file)"
    }

    fun loadLink() {
        val url = link.trim()
        if (url.isEmpty()) return
        prefs.edit().putString("link", url).apply()
        prefs.edit().putBoolean("useFile", false).apply()
        setActive(url)
        status = "Load ho raha hai..."
        Thread {
            try {
                val result = parseM3u(URL(url).readText())
                channels = result
                status = "${result.size} channels mile"
            } catch (e: Exception) {
                status = "Error: ${e.message}"
            }
        }.start()
    }

    var pendingExport by remember { mutableStateOf<List<Channel>>(emptyList()) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(buildM3u(pendingExport).toByteArray())
                }
                status = "${pendingExport.size} channels export ho gaye"
            } catch (e: Exception) {
                status = "Export error: ${e.message}"
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            Thread {
                try {
                    val text = context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() } ?: ""
                    val f = File(context.filesDir, "pl_${System.currentTimeMillis()}.m3u")
                    f.writeText(text)
                    val n = plName.trim().ifEmpty { "File ${playlists.size + 1}" }
                    savePlaylists(playlists + (n to "file:" + f.absolutePath))
                    loadFile(f.absolutePath)
                } catch (e: Exception) {
                    status = "File error: ${e.message}"
                }
            }.start()
        }
    }

    var pendingSave by remember { mutableStateOf<File?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp2t")
    ) { uri: Uri? ->
        val src = pendingSave
        if (uri != null && src != null) {
            Thread {
                try {
                    context.contentResolver.openOutputStream(uri)?.use { o ->
                        src.inputStream().use { it.copyTo(o) }
                    }
                    status = "Save ho gayi (.ts)"
                } catch (e: Exception) {
                    status = "Save error: ${e.message}"
                }
            }.start()
        }
    }

    var pendingMp4 by remember { mutableStateOf<File?>(null) }
    val mp4Launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri: Uri? ->
        val src = pendingMp4
        if (uri != null && src != null) {
            status = "MP4 ban rahi hai..."
            val tmp = File(context.cacheDir, "conv.mp4")
            tmp.delete()
            val t = Transformer.Builder(context)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(
                        composition: Composition,
                        exportResult: ExportResult
                    ) {
                        Thread {
                            try {
                                context.contentResolver.openOutputStream(uri)?.use { o ->
                                    tmp.inputStream().use { it.copyTo(o) }
                                }
                                tmp.delete()
                                status = "MP4 save ho gayi"
                            } catch (e: Exception) {
                                status = "MP4 error: ${e.message}"
                            }
                        }.start()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        status = "MP4 error: ${exportException.message}"
                    }
                })
                .build()
            t.start(MediaItem.fromUri(Uri.fromFile(src)), tmp.absolutePath)
        }
    }

    fun refreshRecs() {
        recFiles = (recDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.extension == "ts" }
            .sortedByDescending { it.lastModified() }
    }

    fun toggleRecord() {
        val ch = selected ?: return
        if (recording) {
            recorder.stop()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val safe = ch.name.replace(Regex("[^A-Za-z0-9]+"), "_").take(30)
        val file = File(recDir, "${safe}_${System.currentTimeMillis()}.ts")
        recName = ch.name
        currentRecFile = file
        recording = true
        ContextCompat.startForegroundService(
            context, Intent(context, RecordService::class.java)
        )
        recorder.start(ch.url, file) { error ->
            recording = false
            currentRecFile = null
            context.stopService(Intent(context, RecordService::class.java))
            status = if (error == null) {
                "Saved: ${file.name}"
            } else {
                "Recording error: $error"
            }
        }
    }

    fun playFile(f: File) {
        selected = Channel(f.name, Uri.fromFile(f).toString(), "", "")
    }

    fun retryNow() {
        val ch = selected ?: return
        playError = null
        retryCount = 0
        player.setMediaItem(MediaItem.fromUri(ch.url))
        player.prepare()
        player.playWhenReady = true
    }

    fun enterPip() {
        val ch = selected ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !android.provider.Settings.canDrawOverlays(context)
        ) {
            status = "Pehle 'Display over other apps' permission ON karo"
            val i = Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            context.startActivity(i)
            return
        }
        player.pause()
        val i = Intent(context, OverlayService::class.java).apply {
            putExtra("url", ch.url)
            putExtra("title", ch.name)
        }
        context.startService(i)
        activity.moveTaskToBack(true)
    }
    
    LaunchedEffect(pipRequest) {
        if (pipRequest) {
            delay(500)
            pipRequest = false
            enterPip()
        }
    }

    fun trackItems(type: Int): List<Triple<String, Tracks.Group, Int>> {
        val out = mutableListOf<Triple<String, Tracks.Group, Int>>()
        for (g in tracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val label = if (type == C.TRACK_TYPE_VIDEO) {
                    (if (f.height > 0) "${f.height}p" else "Video") +
                        (if (f.bitrate > 0) " (${f.bitrate / 1000} kbps)" else "")
                } else {
                    (f.label ?: f.language ?: "Audio ${out.size + 1}") +
                        (if (f.channelCount > 0) " ${f.channelCount}ch" else "")
                }
                out.add(Triple(label, g, i))
            }
        }
        return out
    }

    fun pickTrack(type: Int, g: Tracks.Group?, i: Int) {
        val b = player.trackSelectionParameters.buildUpon()
        if (g == null) {
            b.clearOverridesOfType(type)
        } else {
            b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
        }
        player.trackSelectionParameters = b.build()
    }

    LaunchedEffect(Unit) {
        val path = prefs.getString("localPath", "") ?: ""
        if (prefs.getBoolean("useFile", false) && path.isNotEmpty() && File(path).exists()) {
            loadFile(path)
        } else {
            val old = File(context.filesDir, "local.m3u")
            if (prefs.getBoolean("useFile", false) && old.exists()) {
                loadFile(old.absolutePath)
            } else {
                loadLink()
            }
        }
    }

    LaunchedEffect(channels) {
        val old = prefs.getStringSet("favs", emptySet()) ?: emptySet()
        if (old.isNotEmpty() && channels.isNotEmpty()) {
            val m = channels.filter { it.url in old && it.url !in favs }
            if (m.isNotEmpty()) {
                saveFavs(favList + m)
                prefs.edit().putStringSet("favs", old - m.map { it.url }.toSet()).apply()
            }
        }
    }

    LaunchedEffect(recording, tab) { refreshRecs() }

    LaunchedEffect(recording) {
        recSeconds = 0
        while (recording) {
            delay(1000)
            recSeconds++
        }
    }

    DisposableEffect(selected != null) {
        if (selected != null) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(selected) {
        selected?.let {
            playError = null
            retryCount = 0
            if (!it.url.startsWith("file:")) {
                prefs.edit().putString(
                    "last",
                    listOf(
                        it.name.replace("\t", " ").replace("\n", " "),
                        it.group.replace("\t", " "),
                        it.logo.replace("\t", " "),
                        it.url
                    ).joinToString("\t")
                ).apply()
            }
            player.trackSelectionParameters =
                player.trackSelectionParameters.buildUpon().clearOverrides().build()
            player.setMediaItem(MediaItem.fromUri(it.url))
            player.prepare()
            player.playWhenReady = true
        }
    }

    LaunchedEffect(retryCount) {
        if (playError != null && retryCount in 1..3) {
            delay(3000)
            player.prepare()
            player.playWhenReady = true
        }
    }

    LaunchedEffect(fullscreen) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (fullscreen) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    BackHandler(enabled = fullscreen) { fullscreen = false }

    BackHandler(enabled = !fullscreen && (selected != null || tab == 1)) {
        if (tab == 1) {
            tab = 0
        } else {
            player.stop()
            selected = null
        }
    }

    val groups = listOf("All", "Favorites") +
        channels.map { it.group }.filter { it.isNotBlank() }.distinct().sorted()

    fun countOf(g: String): Int = when (g) {
        "All" -> channels.size
        "Favorites" -> favList.size
        else -> channels.count { it.group == g }
    }

    val baseList = when (group) {
        "All" -> channels
        "Favorites" -> favList
        else -> channels.filter { it.group == group }
    }
    val filtered = baseList.filter { it.name.contains(query, ignoreCase = true) }

    fun move(delta: Int) {
        if (filtered.isEmpty()) return
        val i = filtered.indexOfFirst { it.url == selected?.url }
        val n = if (i < 0) 0 else (i + delta + filtered.size) % filtered.size
        selected = filtered[n]
    }
    val moveRef = rememberUpdatedState<(Int) -> Unit>({ d -> move(d) })

    val recLabel = if (recording) {
        "⏹ %02d:%02d".format(recSeconds / 60, recSeconds % 60)
    } else {
        "⏺ Rec"
    }

    val errorText = when {
        playError == null -> null
        retryCount in 1..3 -> "Dobara koshish ($retryCount/3)..."
        else -> "Channel nahi chal raha: $playError"
    }
    val showRetryButton = playError != null && retryCount > 3

    if (dialog == "options") {
        AlertDialog(
            onDismissRequest = { dialog = "" },
            confirmButton = { TextButton(onClick = { dialog = "" }) { Text("Band karo") } },
            title = { Text("Options") },
            text = {
                Column {
                    OptionRow("📐 Screen: ${resizeLabels[resizeIdx]} (badalne ke liye dabao)") {
                        resizeIdx = (resizeIdx + 1) % 3
                        prefs.edit().putInt("resize", resizeIdx).apply()
                    }
                    OptionRow("🎞 Quality chuno") { dialog = "quality" }
                    OptionRow("🔊 Audio track chuno") { dialog = "audio" }
                    OptionRow("🪟 Chhoti window (PiP)") {
                        dialog = ""
                        enterPip()
                    }
                }
            }
        )
    }

    if (dialog == "quality" || dialog == "audio") {
        val type = if (dialog == "quality") C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
        val list = trackItems(type)
        AlertDialog(
            onDismissRequest = { dialog = "" },
            confirmButton = { TextButton(onClick = { dialog = "" }) { Text("Band karo") } },
            title = { Text(if (type == C.TRACK_TYPE_VIDEO) "Quality chuno" else "Audio track chuno") },
            text = {
                LazyColumn {
                    item {
                        OptionRow("Auto") {
                            pickTrack(type, null, 0)
                            dialog = ""
                        }
                    }
                    if (list.isEmpty()) {
                        item { Text("Is stream mein alag option nahi hai", Modifier.padding(vertical = 8.dp)) }
                    }
                    items(list) { t ->
                        OptionRow((if (t.second.isTrackSelected(t.third)) "✓ " else "") + t.first) {
                            pickTrack(type, t.second, t.third)
                            dialog = ""
                        }
                    }
                }
            }
        )
    }

    if (inPip && selected != null) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = {
                    PlayerView(it).apply {
                        this.player = player
                        useController = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                update = { it.resizeMode = resizeModes[resizeIdx] },
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }

    if (fullscreen && selected != null) {
        val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
        var indicator by remember { mutableStateOf("") }
        var volAcc by remember { mutableStateOf(0f) }

        DisposableEffect(Unit) {
            onDispose {
                val lp = activity.window.attributes
                lp.screenBrightness = -1f
                activity.window.attributes = lp
            }
        }
        LaunchedEffect(selected?.url) {
            indicator = selected?.name ?: ""
            delay(1500)
            indicator = ""
        }
        LaunchedEffect(Unit) { showControls = true }
        LaunchedEffect(showControls) {
            if (showControls) {
                delay(4000)
                showControls = false
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = {
                    PlayerView(it).apply {
                        this.player = player
                        useController = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                update = { it.resizeMode = resizeModes[resizeIdx] },
                modifier = Modifier.fillMaxSize()
            )
            Row(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { moveRef.value(-1) }
                            )
                        }
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragEnd = { indicator = "" },
                                onDragCancel = { indicator = "" }
                            ) { _, dragAmount ->
                                val lp = activity.window.attributes
                                val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                                val n = (cur - dragAmount / size.height * 1.5f).coerceIn(0.02f, 1f)
                                lp.screenBrightness = n
                                activity.window.attributes = lp
                                indicator = "☀ " + (n * 100).toInt() + "%"
                            }
                        }
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { moveRef.value(1) }
                            )
                        }
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = {
                                    volAcc = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                                },
                                onDragEnd = { indicator = "" },
                                onDragCancel = { indicator = "" }
                            ) { _, dragAmount ->
                                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                volAcc = (volAcc - dragAmount / size.height * max * 1.5f)
                                    .coerceIn(0f, max.toFloat())
                                val v = (volAcc + 0.5f).toInt()
                                audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                                indicator = "🔊 $v/$max"
                            }
                        }
                )
            }
            if (buffering) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
            if (indicator.isNotEmpty()) {
                Text(
                    indicator,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 24.dp)
                        .background(Color(0x99000000))
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            if (showControls) {
                Column(
                    Modifier.align(Alignment.CenterEnd).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { fullscreen = false },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("Exit") }
                    Button(
                        onClick = { move(-1); showControls = true },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("⏮") }
                    Button(
                        onClick = { move(1); showControls = true },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("⏭") }
                    Button(
                        onClick = { toggleRecord(); showControls = true },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text(recLabel) }
                    Button(
                        onClick = { dialog = "options"; showControls = true },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("⋮") }
                }
            }
            if (errorText != null) {
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(errorText, color = Color.White)
                    if (showRetryButton) {
                        Button(onClick = { retryNow() }) { Text("Retry") }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(8.dp)) {
        if (selected != null) {
            Box(Modifier.fillMaxWidth().height(220.dp)) {
                AndroidView(
                    factory = { PlayerView(it).apply { this.player = player } },
                    update = { it.resizeMode = resizeModes[resizeIdx] },
                    modifier = Modifier.fillMaxSize()
                )
                if (buffering) {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    selected!!.name,
                    Modifier.weight(1f),
                    maxLines = 1,
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(
                    onClick = { move(-1) },
                    modifier = Modifier.size(40.dp),
                    contentPadding = PaddingValues(0.dp)
                ) { Text("⏮") }
                TextButton(
                    onClick = { toggleRecord() },
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text(recLabel) }
                TextButton(
                    onClick = { move(1) },
                    modifier = Modifier.size(40.dp),
                    contentPadding = PaddingValues(0.dp)
                ) { Text("⏭") }
                TextButton(
                    onClick = { fullscreen = true },
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Full") }
                TextButton(
                    onClick = { dialog = "options" },
                    modifier = Modifier.size(40.dp),
                    contentPadding = PaddingValues(0.dp)
                ) { Text("⋮") }
            }
            if (errorText != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        errorText,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (showRetryButton) {
                        Button(
                            onClick = { retryNow() },
                            contentPadding = PaddingValues(horizontal = 12.dp)
                        ) { Text("Retry") }
                    }
                }
            }
            if (recording) {
                Text("Recording: $recName", style = MaterialTheme.typography.bodySmall)
            }
        }

        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Channels") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Recordings") })
        }

        Text(status, style = MaterialTheme.typography.bodySmall)

        if (tab == 0) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { showSettings = !showSettings }) {
                    Text(if (showSettings) "✕" else "⚙")
                }
            }

            if (showSettings) {
                Text("Theme", Modifier.padding(top = 4.dp))
                Row {
                    listOf("Auto", "Light", "Dark", "Black").forEachIndexed { i, n ->
                        FilterChip(
                            selected = themeMode == i,
                            onClick = { onThemeChange(i) },
                            label = { Text(n) },
                            modifier = Modifier.padding(end = 6.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text("M3U link yahan daalo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                OutlinedTextField(
                    value = plName,
                    onValueChange = { plName = it },
                    label = { Text("Playlist ka naam (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                if (playlists.isNotEmpty()) {
                    Text("Saved playlists", Modifier.padding(top = 8.dp))
                    LazyRow {
                        items(playlists) { p ->
                            InputChip(
                                selected = activePl == p.second,
                                onClick = {
                                    plName = p.first
                                    if (p.second.startsWith("file:")) {
                                        loadFile(p.second.removePrefix("file:"))
                                    } else {
                                        link = p.second
                                        loadLink()
                                    }
                                },
                                label = { Text(p.first) },
                                trailingIcon = {
                                    Text(
                                        "✕",
                                        Modifier
                                            .clickable {
                                                savePlaylists(playlists.filter { it != p })
                                            }
                                            .padding(start = 4.dp)
                                    )
                                },
                                modifier = Modifier.padding(end = 6.dp)
                            )
                        }
                    }
                }
                Button(
                    onClick = {
                        val u = link.trim()
                        if (u.isNotEmpty()) {
                            val n = plName.trim().ifEmpty { "Playlist ${playlists.size + 1}" }
                            savePlaylists(playlists.filter { it.second != u } + (n to u))
                        }
                        loadLink()
                    },
                    modifier = Modifier.padding(vertical = 8.dp)
                ) { Text("Load karo") }

                Button(
                    onClick = { importLauncher.launch("*/*") },
                    modifier = Modifier.padding(bottom = 8.dp)
                ) { Text("📁 File se load karo (M3U)") }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { showGroups = true },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        "📂 " + (if (group == "Favorites") "★ Favorites" else group) +
                            " (" + countOf(group) + ")",
                        maxLines = 1
                    )
                }
                TextButton(
                    onClick = {
                        pendingExport = baseList
                        val nm = group.replace(Regex("[^A-Za-z0-9]+"), "_")
                        exportLauncher.launch("$nm.m3u")
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("⬇ M3U") }
            }

            if (showGroups) {
                AlertDialog(
                    onDismissRequest = { showGroups = false },
                    confirmButton = {
                        TextButton(onClick = { showGroups = false }) { Text("Band karo") }
                    },
                    title = { Text("Category chuno") },
                    text = {
                        LazyColumn {
                            items(groups) { g ->
                                Text(
                                    (if (g == "Favorites") "★ Favorites" else g) +
                                        " (" + countOf(g) + ")",
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            group = g
                                            showGroups = false
                                        }
                                        .padding(vertical = 12.dp),
                                    color = if (g == group) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                                HorizontalDivider()
                            }
                        }
                    }
                )
            }

            LazyColumn {
                itemsIndexed(filtered) { idx, ch ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { selected = ch }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (ch.logo.isNotBlank()) {
                            AsyncImage(
                                model = ch.logo,
                                contentDescription = ch.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.size(36.dp).padding(end = 8.dp)
                            )
                        } else {
                            Spacer(Modifier.size(36.dp))
                        }
                        Text(
                            "${idx + 1}. ${ch.name}",
                            Modifier.weight(1f).padding(4.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            if (ch.url in favs) "★" else "☆",
                            Modifier.clickable { toggleFav(ch) }.padding(8.dp)
                        )
                    }
                    HorizontalDivider()
                }
            }
        } else {
            if (recFiles.isEmpty()) {
                Text("Abhi koi recording nahi hai", Modifier.padding(16.dp))
            }
            LazyColumn {
                items(recFiles) { f ->
                    val isActive = recording && f == currentRecFile
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { playFile(f) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(6.dp)) {
                            Text(f.name)
                            Text(
                                if (isActive) "Recording chal rahi hai..."
                                else "%.1f MB".format(f.length() / 1048576.0)
                            )
                        }
                        TextButton(
                            onClick = {
                                pendingSave = f
                                saveLauncher.launch(f.name)
                            },
                            enabled = !isActive,
                            contentPadding = PaddingValues(horizontal = 6.dp)
                        ) { Text("Save") }
                        TextButton(
                            onClick = {
                                pendingMp4 = f
                                mp4Launcher.launch(f.nameWithoutExtension + ".mp4")
                            },
                            enabled = !isActive,
                            contentPadding = PaddingValues(horizontal = 6.dp)
                        ) { Text("MP4") }
                        TextButton(
                            onClick = {
                                f.delete()
                                refreshRecs()
                            },
                            enabled = !isActive,
                            contentPadding = PaddingValues(horizontal = 6.dp)
                        ) { Text("Delete") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
