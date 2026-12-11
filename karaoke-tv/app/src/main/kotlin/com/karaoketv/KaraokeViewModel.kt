package com.karaoketv

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.karaoketv.core.library.ArtistNode
import com.karaoketv.core.library.LibraryTree
import com.karaoketv.core.library.MissLog
import com.karaoketv.core.library.SmbLocation
import com.karaoketv.core.library.TagCache
import com.karaoketv.core.lyrics.LrcLibClient
import com.karaoketv.core.lyrics.LrcLibTrack
import com.karaoketv.core.lyrics.Lyrics
import com.karaoketv.core.lyrics.LyricsRepository
import com.karaoketv.core.lyrics.SidecarLrcProvider
import com.karaoketv.media.ArtLoader
import com.karaoketv.media.Artwork
import com.karaoketv.media.KaraokeDataSourceFactory
import com.karaoketv.media.LocalLibrary
import com.karaoketv.media.NetworkFolder
import com.karaoketv.media.NetworkFolderStore
import com.karaoketv.media.PlaybackClock
import com.karaoketv.media.PlayerClock
import com.karaoketv.media.SmbConnection
import com.karaoketv.media.SmbSidecarLrcProvider
import com.karaoketv.media.Song
import com.karaoketv.media.StopwatchClock
import com.karaoketv.media.VocalRemover
import com.karaoketv.ui.Appearance
import com.karaoketv.ui.AppearanceStore
import com.karaoketv.ui.VideoWindow
import com.karaoketv.core.lyrics.LyricsFileNames
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface LyricsState {
    data object Loading : LyricsState
    data class Found(val lyrics: Lyrics) : LyricsState
    /** [searched] describes the query; [problems] lists errors such as no internet. */
    data class NotFound(val searched: String = "", val problems: List<String> = emptyList()) : LyricsState
}

@OptIn(UnstableApi::class)
class KaraokeViewModel(app: Application) : AndroidViewModel(app) {
    private val folderStore = NetworkFolderStore(app)
    var networkFolder by mutableStateOf(folderStore.load())
        private set

    @Volatile
    private var smb: SmbConnection? = connect(networkFolder)

    @Volatile
    private var lyricsDir: String? = lyricsDirFor(networkFolder)

    /** Share-relative folder for the library index and artwork thumbnails on the NAS. */
    @Volatile
    private var appDataDir: String? = dirOnMusicShare(networkFolder, networkFolder.appDataFolder)

    /** Artist and album pictures for the image menus. */
    val art = ArtLoader(app, { smb }, { appDataDir })

    private val lrcLib = LrcLibClient()

    // Synced lyrics found online are downloaded into the shared lyrics folder (see saveLyrics).
    private val shareLyrics = SmbSidecarLrcProvider({ smb }, { lyricsDir })
    private val lyricsRepository = LyricsRepository(
        providers = listOf(SidecarLrcProvider(), shareLyrics),
        online = listOf(lrcLib),
    )

    private val appearanceStore = AppearanceStore(app)
    var appearance by mutableStateOf(appearanceStore.load())
        private set

    private val vocalRemover = VocalRemover()
    private val player: ExoPlayer = buildPlayer(app)

    var library by mutableStateOf<List<Song>>(emptyList())
        private set
    var libraryLoading by mutableStateOf(false)
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set

    /**
     * My music grouped as Artist → Album → Songs. Built off the main thread whenever the library
     * changes and kept here, so coming back from a song doesn't regroup thousands of songs.
     */
    var libraryTree by mutableStateOf<List<ArtistNode<Song>>>(emptyList())
        private set

    init {
        viewModelScope.launch {
            snapshotFlow { library }.collectLatest { songs ->
                libraryTree = withContext(Dispatchers.Default) { LibraryTree.build(songs) { it.treeInfo() } }
            }
        }
    }

    var searchResults by mutableStateOf<List<LrcLibTrack>>(emptyList())
        private set
    var searching by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set

    var nowPlaying by mutableStateOf<Song?>(null)
        private set
    var lyrics by mutableStateOf<LyricsState>(LyricsState.NotFound())
        private set
    var clock by mutableStateOf<PlaybackClock>(PlayerClock(player))
        private set
    var lyricOffsetMs by mutableLongStateOf(0L)
    var vocalsReduced by mutableStateOf(false)
        private set
    var playbackError by mutableStateOf<String?>(null)
        private set

    /** Album art for the current song: embedded in the file if present, else from its folder. */
    var artwork by mutableStateOf<ImageBitmap?>(null)
        private set
    private var artworkIsEmbedded = false
    private var artworkJob: Job? = null

    private var lyricsJob: Job? = null
    private var playerReady: CompletableDeferred<Unit>? = null

    init {
        player.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                // Cover art embedded in the file beats a folder image.
                mediaMetadata.artworkData?.let { bytes ->
                    val songId = nowPlaying?.id
                    viewModelScope.launch {
                        val image = withContext(Dispatchers.Default) { runCatching { Artwork.decode(bytes) }.getOrNull() }
                        if (image != null && nowPlaying?.id == songId) {
                            artworkJob?.cancel()
                            artworkIsEmbedded = true
                            artwork = image
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // Ready means the file's tags and length are known: the best moment to search.
                if (playbackState == Player.STATE_READY) playerReady?.complete(Unit)
                // Random play: when a song finishes, go straight to the next one.
                if (playbackState == Player.STATE_ENDED && hasNext) playNext()
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playbackError = error.localizedMessage ?: error.errorCodeName
            }
        })
    }

    fun updateAppearance(change: (Appearance) -> Appearance) {
        appearance = change(appearance)
        appearanceStore.save(appearance)
    }

    private var libraryRequested = false

    /** First visit to "My music" scans; later visits reuse the list until Refresh. */
    fun loadLibraryIfNeeded() {
        if (libraryRequested) return
        libraryRequested = true
        loadLibrary()
    }

    fun loadLibrary() {
        if (libraryLoading) return
        libraryLoading = true
        libraryError = null
        tagJob?.cancel()
        backgroundJob?.cancel()
        val folder = networkFolder
        val connection = smb
        var index: TagCache? = null
        viewModelScope.launch {
            val (songs, error) = withContext(Dispatchers.IO) {
                val dir = lyricsDir
                val network = connection?.let { smbConnection ->
                    runCatching {
                        lrcFolderFiles = dir?.let { runCatching { smbConnection.listNames(it) }.getOrNull() }.orEmpty()
                        index = libraryIndex(smbConnection)
                        smbConnection.scan().map { song ->
                            // Tags stored in the NAS library index, if the file hasn't changed.
                            val stored = index?.get(song.id.removePrefix("smb:"), song.sizeBytes ?: -1, song.modifiedMs ?: -1)
                            markLyricsFile(if (stored != null) song.applyTags(stored.tags) else song)
                        }
                    }
                }
                val device = if (folder.includeDeviceMusic) {
                    runCatching { LocalLibrary.query(getApplication()) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val all = (network?.getOrNull().orEmpty() + device).sortedBy { it.title.lowercase() }
                val problem = when {
                    connection == null -> "\"${folder.path}\" isn't a valid network folder (use \\\\server\\share\\folder)"
                    network?.isFailure == true ->
                        "Couldn't open ${folder.path}: ${network.exceptionOrNull()?.localizedMessage ?: "unknown error"}"
                    else -> null
                }
                all to problem
            }
            library = songs
            libraryError = error
            libraryLoading = false
            if (connection != null) readMissingTags(connection, index)
        }
    }

    // ---- Song tags, kept in a library index on the NAS ----

    /** Progress of reading song tags, or a problem saving the library index; null when idle. */
    var tagStatus by mutableStateOf<String?>(null)
        private set
    private var tagJob: Job? = null
    private var lrcFolderFiles: Set<String> = emptySet()

    /** The library index file in the app's NAS folder, or null if no usable folder is set. */
    private fun libraryIndex(connection: SmbConnection): TagCache? {
        val dir = appDataDir ?: return null
        val file = "$dir\\$LIBRARY_INDEX_FILE"
        return TagCache(
            read = { connection.readText(file) },
            write = { text ->
                connection.ensureFolder(dir)
                connection.writeText(file, text)
            },
        )
    }

    private fun markLyricsFile(song: Song): Song =
        if (song.hasLyricsFile || !shareLyrics.hasFile(song.toQuery().cleaned(), lrcFolderFiles)) song
        else song.copy(hasLyricsFile = true)

    /** Reads tags for new or changed files, a few at a time, updating the menu as they arrive. */
    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    private fun readMissingTags(connection: SmbConnection, index: TagCache?) {
        tagJob?.cancel()
        val networkSongs = library.filter { it.id.startsWith("smb:") }
        val keep = networkSongs.mapTo(HashSet()) { it.id.removePrefix("smb:") }
        val todo = networkSongs.filter { !it.tagsRead }
        tagJob = viewModelScope.launch {
            if (todo.isNotEmpty()) {
                val readers = Dispatchers.IO.limitedParallelism(TAG_READERS)
                var done = 0
                for ((n, chunk) in todo.chunked(TAG_CHUNK).withIndex()) {
                    tagStatus = "Reading song tags ${done + 1}–${done + chunk.size} of ${todo.size}…"
                    val read = chunk.map { song ->
                        async(readers) {
                            val path = song.id.removePrefix("smb:")
                            val result = runCatching { connection.readTags(path) }
                            // Only remember real answers; a network hiccup shouldn't stick.
                            result.onSuccess { index?.put(path, song.sizeBytes ?: -1, song.modifiedMs ?: -1, it) }
                            song.id to result.getOrNull()
                        }
                    }.awaitAll().toMap()
                    done += chunk.size
                    library = library.map { s -> if (s.id in read) markLyricsFile(s.applyTags(read[s.id])) else s }
                    if (n % 5 == 4) withContext(Dispatchers.IO) { runCatching { index?.save() } }
                }
            }
            val saved = withContext(Dispatchers.IO) { runCatching { index?.save(keep) } }
            startBackgroundDownloads()
            tagStatus = when {
                index == null && todo.isNotEmpty() ->
                    "Set an app data folder on the music share (Change folder) so tags don't have to be read every time."
                saved.isFailure ->
                    "Couldn't save the library to the NAS: ${saved.exceptionOrNull()?.message ?: "unknown error"}"
                else -> null
            }
        }
    }

    fun updateNetworkFolder(folder: NetworkFolder) {
        networkFolder = folder
        folderStore.save(folder)
        val old = smb
        smb = connect(folder)
        lyricsDir = lyricsDirFor(folder)
        appDataDir = dirOnMusicShare(folder, folder.appDataFolder)
        art.clear()
        viewModelScope.launch(Dispatchers.IO) { runCatching { old?.close() } }
        loadLibrary()
    }

    /** Share-relative lyrics folder path, if it's on the same server and share as the music. */
    private fun lyricsDirFor(folder: NetworkFolder): String? = dirOnMusicShare(folder, folder.lyricsFolder)

    /** Share-relative path of [path] if it's on the same server and share as the music. */
    private fun dirOnMusicShare(folder: NetworkFolder, path: String): String? {
        val music = SmbLocation.parse(folder.path) ?: return null
        val target = SmbLocation.parse(path) ?: return null
        val sameShare = target.host.equals(music.host, ignoreCase = true) && target.share.equals(music.share, ignoreCase = true)
        return target.path.takeIf { sameShare && it.isNotEmpty() }
    }

    private fun connect(folder: NetworkFolder): SmbConnection? =
        SmbLocation.parse(folder.path)?.let { SmbConnection(it, folder.username, folder.password) }

    fun searchOnline(text: String) {
        if (text.isBlank()) return
        searching = true
        searchError = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { lrcLib.search(text.trim()) } }
            searchResults = result.getOrDefault(emptyList())
            searchError = result.exceptionOrNull()?.let { "Search failed: ${it.localizedMessage}" }
            searching = false
        }
    }

    /** Lyrics-only mode: the lyrics run on a timer while music plays from another device. */
    fun playLyricsOnly(track: LrcLibTrack) {
        play(
            Song(
                id = "lrclib:${track.id}",
                title = track.trackName ?: "Unknown",
                artist = track.artistName,
                album = track.albumName,
                durationMs = track.duration?.let { (it * 1000).toLong() },
                preloadedLyrics = lrcLib.toLyrics(track),
            ),
        )
    }

    fun playUrl(url: String, artistAndTitle: String) {
        val parts = artistAndTitle.split(Regex("""\s+[-–—]\s+"""), limit = 2)
        val (artist, title) = if (parts.size == 2) parts[0] to parts[1] else null to artistAndTitle
        play(Song(id = "url:$url", title = title.trim(), artist = artist?.trim(), uri = Uri.parse(url.trim())))
    }

    // ---- Music video (muted, in a corner of the karaoke screen) ----

    /** True while the current song has a music video ready to show. */
    var videoAvailable by mutableStateOf(false)
        private set

    /** The singer hid the video for now (the 🎬 button); comes back with the next song. */
    var videoHidden by mutableStateOf(false)

    private var videoPlayerOrNull: ExoPlayer? = null
    private var videoJob: Job? = null
    private var lastVideoSync = 0L

    /** A second, silent player for the video, created the first time a song has one. */
    val videoPlayer: ExoPlayer
        get() = videoPlayerOrNull ?: ExoPlayer.Builder(getApplication())
            .setMediaSourceFactory(DefaultMediaSourceFactory(KaraokeDataSourceFactory(getApplication()) { smb }))
            .build()
            .apply {
                volume = 0f
                // The sound comes from the song itself, so the video's audio isn't even decoded.
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
            }
            .also { videoPlayerOrNull = it }

    /**
     * Looks for a video for [song]: next to it with the same name, or in the music folder's
     * `.videos` folder as `Artist - Title.mp4` (or named like the audio file).
     */
    private fun loadVideo(song: Song) {
        stopVideo()
        videoHidden = false
        if (appearance.videoWindow == VideoWindow.Off || song.uri == null) return
        val connection = smb ?: return
        if (!song.id.startsWith("smb:")) return
        videoJob = viewModelScope.launch {
            val path = song.videoPath ?: withContext(Dispatchers.IO) {
                val dir = dirOnMusicShare(networkFolder, networkFolder.path.trimEnd('\\', '/') + "\\$VIDEOS_FOLDER")
                    ?: return@withContext null
                val query = song.toQuery().cleaned()
                val names = LyricsFileNames.candidates(query.artist, query.title, song.id.substringAfterLast('\\'), query.extraFileNames)
                names.asSequence()
                    .flatMap { name -> SmbConnection.VIDEO_EXTENSIONS.asSequence().map { "$dir\\$name.$it" } }
                    .firstOrNull { runCatching { connection.exists(it) }.getOrDefault(false) }
            } ?: return@launch
            if (nowPlaying?.id != song.id) return@launch
            videoPlayer.setMediaItem(MediaItem.fromUri(connection.uriFor(path)))
            videoPlayer.prepare()
            videoAvailable = true
        }
    }

    private fun stopVideo() {
        videoJob?.cancel()
        videoAvailable = false
        videoPlayerOrNull?.run {
            stop()
            clearMediaItems()
        }
    }

    /**
     * Keeps the video in step with the song: follows play/pause and jumps back into place when
     * it drifts. Called often by the karaoke screen; does the work at most twice a second.
     */
    fun syncVideo(positionMs: Long, playing: Boolean) {
        if (!videoAvailable) return
        val now = SystemClock.uptimeMillis()
        if (now - lastVideoSync < VIDEO_SYNC_INTERVAL_MS) return
        lastVideoSync = now
        val video = videoPlayerOrNull ?: return
        if (video.playWhenReady != playing) video.playWhenReady = playing
        val length = video.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: Long.MAX_VALUE
        if (positionMs < length && abs(video.currentPosition - positionMs) > VIDEO_MAX_DRIFT_MS) video.seekTo(positionMs)
    }

    // ---- Random play ----

    private var randomQueue: List<Song> = emptyList()
    private var randomIndex = 0

    /** What random play is shuffling ("all songs", an artist or an album), or null when off. */
    var randomScope by mutableStateOf<String?>(null)
        private set

    /** Plays [songs] in random order, one after another; no repeats until all have played. */
    fun playRandom(songs: List<Song>, scope: String) {
        val playable = songs.filter { it.uri != null }
        if (playable.isEmpty()) return
        randomQueue = playable.shuffled()
        randomIndex = 0
        randomScope = scope
        play(randomQueue[0], fromRandom = true)
    }

    fun playNextRandom() {
        if (randomQueue.isEmpty()) return
        randomIndex++
        if (randomIndex >= randomQueue.size) {
            // Played them all: shuffle again, avoiding the song that just played coming first.
            val last = randomQueue.last()
            randomQueue = randomQueue.shuffled().let { if (it.size > 1 && it.first() == last) it.drop(1) + it.first() else it }
            randomIndex = 0
        }
        play(randomQueue[randomIndex], fromRandom = true)
    }

    private fun stopRandom() {
        randomQueue = emptyList()
        randomScope = null
    }

    // ---- Up next (picked on the karaoke screen) ----

    /** Songs picked to play after the current one, in order. They come before random songs. */
    val upNext = mutableStateListOf<Song>()

    val hasNext get() = upNext.isNotEmpty() || randomScope != null

    fun queueNext(song: Song) {
        if (song.uri != null) upNext.add(song)
    }

    /** The next picked song, else the next random one. Keeps random play on. */
    fun playNext() {
        val picked = upNext.removeFirstOrNull()
        if (picked != null) play(picked, fromRandom = true) else playNextRandom()
    }

    /**
     * Random play from the karaoke screen: turns it on for after the current song (whole library,
     * without interrupting what's playing), or off.
     */
    fun setRandomAfterCurrent(on: Boolean) {
        if (!on) {
            stopRandom()
            return
        }
        val current = nowPlaying?.id
        randomQueue = library.filter { it.uri != null && it.id != current }.shuffled()
        if (randomQueue.isEmpty()) return
        randomIndex = -1 // playNextRandom() moves to the first one
        randomScope = "all songs"
    }

    fun play(song: Song, fromRandom: Boolean = false) {
        if (!fromRandom) stopRandom()
        nowPlaying = song
        lyricOffsetMs = 0
        manualResults = emptyList()
        manualError = null
        playbackError = null
        loadArtwork(song)
        loadVideo(song)
        if (song.uri != null) {
            player.setMediaItem(MediaItem.fromUri(song.uri))
            player.prepare()
            player.play()
            clock = PlayerClock(player)
        } else {
            player.stop()
            clock = StopwatchClock(song.durationMs).also { it.play() }
        }
        val preloaded = song.preloadedLyrics
        if (preloaded != null) {
            lyricsJob?.cancel()
            lyrics = LyricsState.Found(preloaded)
        } else {
            loadLyrics(song)
        }
    }

    /**
     * 1. Lyrics files (lyrics folder, next to the song) right away; no network needed.
     * 2. Otherwise wait until the player has read the file's tags and length (at most
     *    [TAGS_WAIT_MS]) and search online with those, which match far better than file names.
     */
    private fun loadLyrics(song: Song) {
        lyricsJob?.cancel()
        if (song.title.isBlank()) {
            lyrics = LyricsState.NotFound("(no song title)")
            return
        }
        lyrics = LyricsState.Loading
        val ready = CompletableDeferred<Unit>().also { playerReady = it }
        if (song.uri == null || player.playbackState == Player.STATE_READY) ready.complete(Unit)

        lyricsJob = viewModelScope.launch {
            val started = System.currentTimeMillis()
            val local = withContext(Dispatchers.IO) { lyricsRepository.search(song.toQuery(), includeOnline = false) }
            val fromFile = local.lyrics
            if (fromFile != null) {
                Log.i(TAG, "Lyrics for ${song.title} from ${fromFile.source} in ${System.currentTimeMillis() - started} ms")
                lyrics = LyricsState.Found(fromFile)
                return@launch
            }

            withTimeoutOrNull(TAGS_WAIT_MS) { ready.await() }
            val tagged = withTags(song)
            if (tagged != song && nowPlaying?.id == song.id) nowPlaying = tagged

            val report = withContext(Dispatchers.IO) {
                lyricsRepository.search(tagged.toQuery()).also { r ->
                    // Save under the library's name for the song so the next lookup finds it instantly.
                    r.lyrics?.let { saveLyrics(song, it) }
                }
            }
            val searched = listOfNotNull(report.query.title, report.query.artist?.let { "by $it" }).joinToString(" ")
            Log.i(
                TAG,
                "Lyrics for \"$searched\": ${report.lyrics?.source ?: "not found"} in " +
                    "${System.currentTimeMillis() - started} ms ${report.problems}",
            )
            lyrics = report.lyrics?.let { LyricsState.Found(it) } ?: LyricsState.NotFound(searched, report.problems)
        }
    }

    /** The song with title/artist/album/length from the file's tags where the player found them. */
    private fun withTags(song: Song): Song {
        if (song.uri == null) return song
        val tags = player.mediaMetadata
        fun clean(c: CharSequence?) = c?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        return song.copy(
            title = clean(tags.title) ?: song.title,
            artist = clean(tags.artist) ?: clean(tags.albumArtist) ?: song.artist,
            album = clean(tags.albumTitle) ?: song.album,
            durationMs = duration ?: song.durationMs,
        )
    }

    private fun loadArtwork(song: Song) {
        artworkJob?.cancel()
        artwork = null
        artworkIsEmbedded = false
        val connection = smb
        artworkJob = viewModelScope.launch {
            val image = withContext(Dispatchers.IO) {
                runCatching { Artwork.forSong(getApplication(), song, connection) }.getOrNull()
            }
            if (!artworkIsEmbedded && nowPlaying?.id == song.id) artwork = image
        }
    }

    var manualResults by mutableStateOf<List<LrcLibTrack>>(emptyList())
        private set
    var manualSearching by mutableStateOf(false)
        private set
    var manualError by mutableStateOf<String?>(null)
        private set

    /** Lets the singer search LRCLIB by hand from the karaoke screen when the automatic match fails. */
    fun searchLyricsManually(text: String) {
        if (text.isBlank()) return
        manualSearching = true
        manualError = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { lrcLib.search(text.trim()) } }
            manualResults = result.getOrDefault(emptyList()).filter { it.syncedLyrics != null || it.plainLyrics != null }
            manualError = result.exceptionOrNull()?.let { e ->
                Log.w(TAG, "Manual lyrics search failed", e)
                "Search failed: ${e.message ?: e::class.simpleName}"
            } ?: if (manualResults.isEmpty()) "Nothing found for \"$text\"." else null
            manualSearching = false
        }
    }

    /** Shows the chosen result for the current song (kept in memory only). */
    fun useLyrics(track: LrcLibTrack) {
        lyricsJob?.cancel()
        val chosen = lrcLib.toLyrics(track) ?: return
        lyrics = LyricsState.Found(chosen)
        // The singer picked these by hand, so they replace whatever file was there.
        val song = nowPlaying ?: return
        viewModelScope.launch(Dispatchers.IO) { saveLyrics(song, chosen, overwrite = true) }
    }

    /**
     * Downloads synced lyrics into the shared lyrics folder as `Artist - Title.lrc`, unless they
     * came from a file on the share already. Blocking; call on IO. Returns true if a file was written.
     */
    private fun saveLyrics(song: Song, found: com.karaoketv.core.lyrics.Lyrics, overwrite: Boolean = false): Boolean {
        if (!found.synced) return false
        if (!overwrite && SmbSidecarLrcProvider.isFromShare(found)) return false
        val saved = shareLyrics.save(song.toQuery().cleaned(), found)
        if (saved) {
            Log.i(TAG, "Saved lyrics for ${song.title} to $lyricsDir")
            viewModelScope.launch {
                library = library.map { if (it.id == song.id) it.copy(hasLyricsFile = true) else it }
            }
        }
        return saved
    }

    // My music menu position, kept here so it survives a trip to the karaoke screen and back.
    /** Artist picked in the image menu (its grouping name), or null for the artist grid. */
    var browseArtist by mutableStateOf<String?>(null)
    /** Album picked within [browseArtist], or null for that artist's album grid. */
    var browseAlbum by mutableStateOf<String?>(null)
    val artistGridState = LazyGridState()
    val albumListState = LazyListState()
    val songListState = LazyListState()
    /** Last focused item on each level, to put focus back when returning to it. */
    var focusedArtist: String? = null
    var focusedAlbum: String? = null
    var focusedSong: String? = null
    /** Set by menu navigation and when leaving the karaoke screen: the menu should take focus. */
    var libraryFocusRequest = false

    // ---- Background downloads: lyrics and pictures for the whole library ----

    /** What the background downloads are doing, or null when idle/finished. */
    var backgroundStatus by mutableStateOf<String?>(null)
        private set
    private var backgroundJob: Job? = null
    val backgroundPaused get() = !networkFolder.backgroundDownloads

    fun toggleBackgroundDownloads() {
        networkFolder = networkFolder.copy(backgroundDownloads = !networkFolder.backgroundDownloads)
        folderStore.save(networkFolder)
        if (networkFolder.backgroundDownloads) {
            startBackgroundDownloads()
        } else {
            backgroundJob?.cancel()
            backgroundStatus = "Background downloads paused."
        }
    }

    /**
     * Once the library and its tags are loaded: download synced lyrics for every song without a
     * lyrics file, then make sure every album and artist has a picture thumbnail on the NAS.
     * Paced gently; skips what's already on the NAS and lyrics LRCLIB recently didn't have, so
     * after a restart it carries on where it stopped.
     */
    private fun startBackgroundDownloads() {
        backgroundJob?.cancel()
        if (!networkFolder.backgroundDownloads) {
            backgroundStatus = "Background downloads paused."
            return
        }
        val connection = smb ?: return
        backgroundJob = viewModelScope.launch {
            val misses = withContext(Dispatchers.IO) { lyricsMissLog(connection) }

            if (lyricsDir != null) {
                val todo = library.filter {
                    !it.hasLyricsFile && it.preloadedLyrics == null && misses?.recentlyMissed(it.id) != true
                }
                var saved = 0
                for ((i, queued) in todo.withIndex()) {
                    backgroundStatus = "Background: lyrics ${i + 1} of ${todo.size} (saved $saved)"
                    // Use the latest entry: tags or a lyrics file may have arrived meanwhile.
                    val song = library.firstOrNull { it.id == queued.id } ?: continue
                    if (song.hasLyricsFile) continue
                    val wrote = withContext(Dispatchers.IO) {
                        val found = runCatching { lyricsRepository.find(song.toQuery()) }.getOrNull()
                        val ok = found != null && saveLyrics(song, found)
                        if (ok || (found != null && SmbSidecarLrcProvider.isFromShare(found))) misses?.found(song.id)
                        else misses?.missed(song.id)
                        ok
                    }
                    if (wrote) saved++
                    if (i % 20 == 19) withContext(Dispatchers.IO) { runCatching { misses?.save() } }
                    delay(BACKGROUND_PAUSE_MS) // be gentle with the free lyrics service
                }
                withContext(Dispatchers.IO) { runCatching { misses?.save() } }
            }

            val tree = libraryTree
            for ((i, artist) in tree.withIndex()) {
                backgroundStatus = "Background: pictures for artist ${i + 1} of ${tree.size}"
                for (album in artist.albums) art.prefetchAlbum(artist.name, album)
                art.prefetchArtist(artist)
            }
            backgroundStatus = null
        }
    }

    /** Lyrics LRCLIB didn't have, kept on the NAS so they're retried only every two weeks. */
    private fun lyricsMissLog(connection: SmbConnection): MissLog? {
        val dir = appDataDir ?: return null
        val file = "$dir\\$LYRICS_MISSES_FILE"
        return MissLog(
            read = { connection.readText(file) },
            write = { text ->
                connection.ensureFolder(dir)
                connection.writeText(file, text)
            },
            retryAfterMs = LYRICS_RETRY_MS,
        )
    }

    private companion object {
        const val TAG = "KaraokeTV"
        const val TAGS_WAIT_MS = 2_500L
        const val VIDEOS_FOLDER = ".videos"
        const val VIDEO_SYNC_INTERVAL_MS = 500L
        const val VIDEO_MAX_DRIFT_MS = 400L
        const val LIBRARY_INDEX_FILE = "library.json"
        const val TAG_READERS = 4
        const val TAG_CHUNK = 24
        const val BACKGROUND_PAUSE_MS = 400L
        const val LYRICS_MISSES_FILE = "lyrics-missing.json"
        const val LYRICS_RETRY_MS = 14L * 24 * 60 * 60 * 1000
    }

    fun togglePlay() {
        if (clock.isPlaying) clock.pause() else clock.play()
    }

    fun seekBy(deltaMs: Long) = clock.seekTo(clock.positionMs + deltaMs)

    fun toggleVocals() {
        vocalsReduced = !vocalsReduced
        vocalRemover.enabled = vocalsReduced
    }

    fun stop() {
        stopVideo()
        stopRandom()
        upNext.clear()
        libraryFocusRequest = true
        lyricsJob?.cancel()
        player.stop()
        clock.pause()
        nowPlaying = null
    }

    override fun onCleared() {
        player.release()
        videoPlayerOrNull?.release()
        val connection = smb
        Thread { runCatching { connection?.close() } }.start()
    }

    private fun buildPlayer(app: Application): ExoPlayer {
        val renderers = RenderersFactory { handler, _, audioListener, _, _ ->
            val sink = DefaultAudioSink.Builder(app)
                .setAudioProcessors(arrayOf(vocalRemover))
                .build()
            arrayOf<Renderer>(
                MediaCodecAudioRenderer(app, MediaCodecSelector.DEFAULT, handler, audioListener, sink),
            )
        }
        return ExoPlayer.Builder(app, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(KaraokeDataSourceFactory(app) { smb }))
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true,
                )
            }
    }
}
