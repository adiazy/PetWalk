package com.karaoketv.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.karaoketv.KaraokeViewModel
import com.karaoketv.LyricsState
import com.karaoketv.media.Song

@Composable
fun PlayerScreen(vm: KaraokeViewModel) {
    val song = vm.nowPlaying ?: return
    val clock = vm.clock
    var position by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(clock) {
        while (true) {
            withFrameMillis {
                position = clock.positionMs
                playing = clock.isPlaying
                duration = clock.durationMs ?: song.durationMs
                vm.syncVideo(position, playing)
            }
        }
    }

    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    var searchingByHand by remember(song.id) { mutableStateOf(false) }
    var browsing by remember { mutableStateOf(false) }
    var refocusBrowseButton by remember { mutableStateOf(false) }
    val playFocus = remember { FocusRequester() }
    val browseButtonFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }

    val look = LocalAppearance.current
    val art = vm.artwork.takeIf { look.albumArtBackground }
    Box(Modifier.fillMaxSize().background(look.background.brush)) {
        if (art != null) {
            Image(art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // Darken the art so the lyrics stay readable.
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.55f), Color.Black.copy(alpha = 0.7f), Color.Black.copy(alpha = 0.85f)),
                    ),
                ),
            )
        }
        // While picking the next song, the screen splits: lyrics (drawn smaller) on the left,
        // the song menu on the right, so the current song stays readable.
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Scaled(if (browsing) LYRICS_SCALE_WHILE_PICKING else 1f) {
                    PlayerContent(
                        vm, song, position, playing, duration, searchingByHand, { searchingByHand = it }, playFocus,
                        browsing = browsing,
                        onBrowse = {
                            vm.libraryFocusRequest = true
                            browsing = true
                        },
                        browseButtonFocus = browseButtonFocus,
                    )
                }
                val videoSize = look.videoWindow.sizeDp
                if (vm.videoAvailable && !vm.videoHidden && videoSize > 0) {
                    MusicVideo(
                        vm,
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 96.dp, end = 40.dp)
                            .size((if (browsing) videoSize * LYRICS_SCALE_WHILE_PICKING else videoSize.toFloat()).dp),
                    )
                }
            }
            if (browsing) {
                NextSongPanel(vm, Modifier.fillMaxWidth(PANEL_WIDTH).fillMaxHeight()) {
                    browsing = false
                    refocusBrowseButton = true
                }
            }
        }
    }

    // Closing the panel puts focus back on its button (once the buttons are enabled again).
    LaunchedEffect(refocusBrowseButton) {
        if (!refocusBrowseButton) return@LaunchedEffect
        withFrameNanos { }
        runCatching { browseButtonFocus.requestFocus() }
        refocusBrowseButton = false
    }
}

/** The song's music video, muted and cropped to a square; it follows the song's position. */
@OptIn(UnstableApi::class)
@Composable
private fun MusicVideo(vm: KaraokeViewModel, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            PlayerView(context).apply {
                useController = false
                isFocusable = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                player = vm.videoPlayer
            }
        },
        onRelease = { it.player = null },
        modifier = modifier.clip(RoundedCornerShape(12.dp)),
    )
}

/** Draws [content] at [scale] of its normal size (text, spacing and buttons together). */
@Composable
private fun Scaled(scale: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale), content = content)
}

private const val PANEL_WIDTH = 0.38f
private const val PANEL_SCALE = 0.85f
private const val LYRICS_SCALE_WHILE_PICKING = 0.8f

/**
 * The song menu in a column on the right of the karaoke screen; the song keeps playing. Selecting
 * a song adds it to Up next. Back goes up a level, and closes the panel from the artist grid.
 */
@Composable
private fun NextSongPanel(vm: KaraokeViewModel, modifier: Modifier, onClose: () -> Unit) {
    BackHandler { onClose() } // composed before the browser, so the browser's levels win first
    Box(modifier.background(Color.Black.copy(alpha = 0.85f))) {
        Scaled(PANEL_SCALE) {
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 20.dp)) {
                Text("Pick the next song", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Text(
                    "It plays when this one ends, or press Next ⏭. Back closes this menu.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.6f),
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                LibraryBrowser(
                    vm,
                    onSong = { song ->
                        vm.queueNext(song)
                        onClose()
                    },
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun PlayerContent(
    vm: KaraokeViewModel,
    song: Song,
    position: Long,
    playing: Boolean,
    duration: Long?,
    searchingByHand: Boolean,
    setSearchingByHand: (Boolean) -> Unit,
    playFocus: FocusRequester,
    browsing: Boolean,
    onBrowse: () -> Unit,
    browseButtonFocus: FocusRequester,
) {
    // While the song menu is open, these controls step aside so the remote stays in the menu.
    val enabled = !browsing
    Column(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { vm.togglePlay(); true }
                    Key.MediaFastForward -> { vm.seekBy(10_000); true }
                    Key.MediaRewind -> { vm.seekBy(-10_000); true }
                    Key.MediaNext -> { if (vm.hasNext) vm.playNext(); true }
                    else -> false
                }
            }
            .padding(horizontal = 48.dp, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            vm.artwork?.let {
                Image(
                    it,
                    contentDescription = "Album art",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(song.title, style = MaterialTheme.typography.headlineSmall, color = Color.White)
                Text(song.artist ?: "", style = MaterialTheme.typography.titleMedium, color = Pink)
            }
            val lyricsSource = (vm.lyrics as? LyricsState.Found)?.lyrics?.source
            val mode = when {
                song.uri == null -> "Lyrics-only mode · "
                vm.randomScope != null -> "🔀 Random: ${vm.randomScope} · "
                else -> ""
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("$mode${lyricsSource?.let { "Lyrics: $it" } ?: ""}", color = Color.White.copy(alpha = 0.5f))
                val next = vm.upNext.firstOrNull()
                when {
                    next != null -> Text(
                        "Up next: ${next.title}" + (if (vm.upNext.size > 1) "  (+${vm.upNext.size - 1} more)" else ""),
                        color = Gold,
                        maxLines = 1,
                    )
                    vm.randomScope != null -> Text("Next: random", color = Gold)
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when (val state = vm.lyrics) {
                LyricsState.Loading -> Text("Looking for lyrics…", style = MaterialTheme.typography.headlineMedium)
                is LyricsState.NotFound -> LyricsSearchPanel(vm, song, state)
                is LyricsState.Found ->
                    if (searchingByHand) {
                        LyricsSearchPanel(vm, song, null) { setSearchingByHand(false) }
                    } else {
                        LyricsDisplay(state.lyrics, position + vm.lyricOffsetMs, duration)
                    }
            }
        }

        vm.playbackError?.let { Text("Playback error: $it", color = Pink) }
        ProgressBar(position, duration)
        Spacer(Modifier.height(12.dp))
        // Scrolls sideways as focus moves, so all the buttons fit on any TV.
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            Button(onClick = vm::togglePlay, enabled = enabled, modifier = Modifier.focusRequester(playFocus)) {
                Text(if (playing) "❚❚ Pause" else "▶ Play")
            }
            if (vm.hasNext) {
                Button(onClick = vm::playNext, enabled = enabled) { Text("Next ⏭") }
            }
            Button(onClick = onBrowse, enabled = enabled, modifier = Modifier.focusRequester(browseButtonFocus)) {
                Text("🎵 Pick next song")
            }
            if (vm.videoAvailable && LocalAppearance.current.videoWindow != VideoWindow.Off) {
                Button(onClick = { vm.videoHidden = !vm.videoHidden }, enabled = enabled) {
                    Text(if (vm.videoHidden) "🎬 Video: Off" else "🎬 Video: On")
                }
            }
            if (song.uri != null) {
                Button(onClick = { vm.setRandomAfterCurrent(vm.randomScope == null) }, enabled = enabled) {
                    Text(if (vm.randomScope != null) "🔀 Random: On" else "🔀 Random: Off")
                }
            }
            Button(onClick = { vm.seekBy(-10_000) }, enabled = enabled) { Text("⟲ 10s") }
            Button(onClick = { vm.seekBy(10_000) }, enabled = enabled) { Text("10s ⟳") }
            // The offset is added to the playback position, so a positive value shows lyrics sooner.
            Button(onClick = { vm.lyricOffsetMs += 250 }, enabled = enabled) { Text("Lyrics earlier") }
            Button(onClick = { vm.lyricOffsetMs -= 250 }, enabled = enabled) { Text("Lyrics later") }
            if (vm.lyrics is LyricsState.Found) {
                Button(onClick = { setSearchingByHand(!searchingByHand) }, enabled = enabled) {
                    Text(if (searchingByHand) "Back to lyrics" else "Wrong lyrics?")
                }
            }
            if (song.uri != null) {
                Button(onClick = vm::toggleVocals, enabled = enabled) {
                    Text(if (vm.vocalsReduced) "Vocals: reduced" else "Vocals: normal")
                }
            }
            Spacer(Modifier.width(8.dp))
            if (vm.lyricOffsetMs != 0L) {
                Text("Lyrics %+.2fs".format(-vm.lyricOffsetMs / 1000f), color = Gold)
            }
        }
    }
}

@Composable
private fun ProgressBar(position: Long, duration: Long?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(formatTime(position), color = Color.White.copy(alpha = 0.7f))
        Spacer(Modifier.width(12.dp))
        Box(
            Modifier
                .weight(1f)
                .height(6.dp)
                .background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(3.dp)),
        ) {
            val fraction = if (duration != null && duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .height(6.dp)
                    .background(Brush.horizontalGradient(listOf(Pink, Gold)), RoundedCornerShape(3.dp)),
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(formatTime(duration), color = Color.White.copy(alpha = 0.7f))
    }
}

/**
 * Shown when no lyrics were found (with what was searched and why), or on request when the match
 * is wrong. Lets the singer search LRCLIB by hand and pick the right song.
 */
@Composable
private fun LyricsSearchPanel(
    vm: KaraokeViewModel,
    song: Song,
    notFound: LyricsState.NotFound?,
    onPicked: () -> Unit = {},
) {
    var text by remember(song.id) {
        mutableStateOf(listOfNotNull(song.artist, song.title).joinToString(" "))
    }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 96.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (notFound != null) {
            Text("No lyrics found", style = MaterialTheme.typography.headlineSmall, color = Color.White)
            if (notFound.searched.isNotEmpty()) {
                Text("Searched for: ${notFound.searched}", color = Color.White.copy(alpha = 0.7f))
            }
            notFound.problems.forEach { Text("⚠ $it", color = Pink) }
        } else {
            Text("Find the right lyrics", style = MaterialTheme.typography.headlineSmall, color = Color.White)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvTextField(
                text,
                { text = it },
                "Artist and song title",
                Modifier.weight(1f),
                onSubmit = { vm.searchLyricsManually(text) },
            )
            Spacer(Modifier.width(12.dp))
            Button(onClick = { vm.searchLyricsManually(text) }) {
                Text(if (vm.manualSearching) "Searching…" else "Search lyrics")
            }
        }
        vm.manualError?.let { Text(it, color = Pink) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(vm.manualResults.take(MAX_RESULTS), key = { it.id }) { track ->
                val kind = if (track.syncedLyrics != null) "✓ synced" else "text only"
                Button(
                    onClick = {
                        vm.useLyrics(track)
                        onPicked()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        listOfNotNull(track.trackName, track.artistName, formatTime(track.duration?.let { (it * 1000).toLong() }), kind)
                            .joinToString("  ·  "),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private const val MAX_RESULTS = 8
