package app.simple.felicity.engine.managers

import android.animation.ValueAnimator
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.net.toUri
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import app.simple.felicity.engine.managers.MediaPlaybackManager._songPositionFlow
import app.simple.felicity.engine.managers.MediaPlaybackManager.currentSongPosition
import app.simple.felicity.engine.managers.MediaPlaybackManager.getSongs
import app.simple.felicity.engine.managers.MediaPlaybackManager.mediaController
import app.simple.felicity.engine.managers.MediaPlaybackManager.moveQueueItemSilently
import app.simple.felicity.engine.managers.MediaPlaybackManager.next
import app.simple.felicity.engine.managers.MediaPlaybackManager.notifyCurrentPosition
import app.simple.felicity.engine.managers.MediaPlaybackManager.notifyPlaybackState
import app.simple.felicity.engine.managers.MediaPlaybackManager.originalQueue
import app.simple.felicity.engine.managers.MediaPlaybackManager.pendingSeekPositions
import app.simple.felicity.engine.managers.MediaPlaybackManager.playNext
import app.simple.felicity.engine.managers.MediaPlaybackManager.previous
import app.simple.felicity.engine.managers.MediaPlaybackManager.removeQueueItemSilently
import app.simple.felicity.engine.managers.MediaPlaybackManager.setSongs
import app.simple.felicity.engine.managers.MediaPlaybackManager.switchToQueue
import app.simple.felicity.engine.managers.MediaPlaybackManager.updatePosition
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.ShufflePreferences
import app.simple.felicity.repository.constants.MediaConstants
import app.simple.felicity.repository.listeners.MediaStateListener
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.online.OnlineTrack
import app.simple.felicity.repository.shuffle.Shuffle.smartShuffle
import app.simple.felicity.repository.utils.AudioUtils.getProperAlbum
import app.simple.felicity.repository.utils.AudioUtils.getProperArtists
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import app.simple.felicity.shared.utils.ProcessUtils.ensureOnMainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

/**
 * Converts an audio path string to a URI that ExoPlayer can open for playback.
 *
 * When the path is already a content:// URI (from a SAF-scanned file), we parse
 * it directly. Otherwise, we wrap it as a file:// URI the old-fashioned way.
 */
private fun String.toPlaybackUri(): Uri {
    return if (this.startsWith("content://")) {
        this.toUri()
    } else {
        File(this).toUri()
    }
}

/**
 * Builds a [MediaItem] for this audio track with essential metadata for the system notification.
 *
 * The title, artist, and album title are included so that the Media3 notification displays
 * meaningful information instead of falling back to the generic "App is running" placeholder.
 * Null or blank fields are automatically replaced with "Unknown" by the utility functions.
 */
private fun Audio.toMediaItem(): MediaItem {
    return MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri.toPlaybackUri())
        .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(getProperTitle())
                    .setArtist(getProperArtists())
                    .setAlbumTitle(getProperAlbum())
                    .build()
        )
        .build()
}

object MediaPlaybackManager {

    private const val TAG = "MediaPlaybackManager"

    // Single app-scoped Main dispatcher scope to avoid leaking ad-hoc scopes
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaController: MediaController? = null

    // Backing store for the queue provided by UI/db. Treat as read-only outside.
    private var songs: List<Audio> = emptyList()

    /**
     * The queue exactly as it was handed to [setSongs] — never reordered.
     * Kept so we can restore original playback order when shuffle is turned off.
     */
    private var originalQueue: List<Audio> = emptyList()

    /**
     * A randomized copy of [originalQueue] built whenever shuffle is turned on.
     * The currently playing song always lands at position 0 so the active track
     * is not interrupted when shuffle is enabled mid-queue.
     */
    private var shuffledQueue: List<Audio> = emptyList()

    // When true the currentSongPosition setter will NOT emit _songPositionFlow.
    // Used during queue reorders so that moving the playing song's index does not
    // trigger onAudio() in every observer — the song itself hasn't changed.
    private var suppressPositionEmit: Boolean = false

    /**
     * Tracks which of the five saved queue slots (0–4) is currently active.
     * Defaults to 0 so existing users start on the original queue.
     * Updated when the user switches queues via [switchToQueue] or when
     * state is restored from the database on cold launch.
     */
    private var activeQueueId: Int = 0

    /**
     * Tracks positions for which a user-initiated [mediaController.seekTo] has been issued
     * but the corresponding [notifyCurrentPosition] callback has not yet arrived.
     *
     * When the user swipes songs rapidly, ExoPlayer fires [Player.Listener.onMediaItemTransition]
     * for every intermediate seek — including ones the user has already moved past.
     * By recording every seekTo target here and consuming entries in [notifyCurrentPosition],
     * stale callbacks that would otherwise revert [currentSongPosition] and fight the user
     * are silently discarded.
     *
     * All access happens on the main thread, so a plain [MutableSet] is safe.
     *
     * @author Hamza417
     */
    private val pendingSeekPositions = mutableSetOf<Int>()

    /**
     * Set to `true` for the entire window between [setSongs] being called and the new
     * media items actually being handed to the [MediaController].
     *
     * During that window the heavy song-to-[MediaItem] mapping runs on a background thread
     * while ExoPlayer still holds the old queue. Any [notifyCurrentPosition] callback that
     * arrives during this window reflects the old queue's state and must be discarded;
     * otherwise ExoPlayer's stale [Player.Listener.onMediaItemTransition] for the old
     * current index (e.g. position 10) would overwrite the freshly set [currentSongPosition]
     * and briefly flash the wrong song in the UI before the correct emit arrives.
     *
     * Reset to `false` immediately after [MediaController.setMediaItems] returns so that
     * the first real [notifyCurrentPosition] for the new queue is processed normally.
     *
     * All access is on the main thread.
     */
    var isQueueBeingReplaced: Boolean = false
        private set

    /**
     * The most recently emitted playback state constant from [notifyPlaybackState].
     * Initialized to [MediaConstants.PLAYBACK_STOPPED] so callers can safely query it
     * before the service has started.
     */
    private var lastKnownPlaybackState: Int = MediaConstants.PLAYBACK_STOPPED

    /**
     * Returns `true` when the player has reached [MediaConstants.PLAYBACK_READY],
     * [MediaConstants.PLAYBACK_PLAYING], or [MediaConstants.PLAYBACK_PAUSED] — i.e., whenever
     * the decoder has finished its initial buffering phase, and it is safe to open the audio
     * file concurrently (for example for waveform extraction).
     */
    fun isPlayerReady(): Boolean {
        return lastKnownPlaybackState == MediaConstants.PLAYBACK_READY
                || lastKnownPlaybackState == MediaConstants.PLAYBACK_PLAYING
                || lastKnownPlaybackState == MediaConstants.PLAYBACK_PAUSED
    }

    private val listeners = mutableSetOf<MediaStateListener>()

    // Current queue index. Setter also emits to observers when valid and changed.
    private var currentSongPosition: Int = 0
        set(value) {
            if (value in songs.indices) {
                if (field != value) {
                    field = value
                    if (!suppressPositionEmit) {
                        scope.launch {
                            _songPositionFlow.emit(value)

                            /**
                             * Notify listeners on the main thread after the position flow emits, so that any
                             * MediaFragment observing the flow will have updated its current song before we call onAudioChange.
                             */
                            withContext(Dispatchers.Main) {
                                listeners.forEach { it.onAudioChange(getCurrentSong()) }
                            }
                        }
                    }
                }
            } else {
                Log.i(TAG, "Invalid song position: $value. Must be between 0 and ${songs.size - 1}.")
            }
        }

    private var seekJob: Job? = null

    // Flows are mutable internally but exposed as read-only to callers.
    private val _songListFlow = MutableSharedFlow<List<Audio>>(replay = 1)
    private val _songPositionFlow = MutableSharedFlow<Int>(replay = 1)

    /**
     * Using StateFlow here instead of SharedFlow because seek position is a "current value" —
     * we only ever care about the latest position, not the history. StateFlow's update never
     * suspends (it just replaces the stored value), so fast emission loops can't pile up in memory.
     */
    private val _songSeekPositionFlow = MutableStateFlow(0L)

    private val _playbackStateFlow = MutableSharedFlow<Int>(replay = 1)
    private val _repeatModeFlow = MutableSharedFlow<Int>(replay = 1)
    private val _shuffleStateFlow = MutableSharedFlow<Boolean>(replay = 1)
    private val _activeQueueIdFlow = MutableSharedFlow<Int>(replay = 1)

    val songListFlow: SharedFlow<List<Audio>> = _songListFlow.asSharedFlow()
    val songPositionFlow: SharedFlow<Int> = _songPositionFlow.asSharedFlow()
    val songSeekPositionFlow: StateFlow<Long> = _songSeekPositionFlow.asStateFlow()
    val playbackStateFlow: SharedFlow<Int> = _playbackStateFlow.asSharedFlow()
    val repeatModeFlow: SharedFlow<Int> = _repeatModeFlow.asSharedFlow()
    val shuffleStateFlow: SharedFlow<Boolean> = _shuffleStateFlow.asSharedFlow()
    val activeQueueIdFlow: SharedFlow<Int> = _activeQueueIdFlow.asSharedFlow()

    /**
     * Indicates the direction of the most recent song transition.
     * `true` means forward (next song); `false` means backward (previous song).
     * Updated by [next], [previous], and [updatePosition].
     */
    var lastNavigationDirection: Boolean = true
        private set

    fun setMediaController(controller: MediaController) {
        mediaController = controller
        // If controller is already playing when set, ensure seek updates are running
        if (controller.isPlaying) startSeekPositionUpdates() else stopSeekPositionUpdates()
    }

    fun clearMediaController() {
        stopSeekPositionUpdates()
        pendingSeekPositions.clear()
        mediaController = null
    }

    private val _currentOnlineTrackFlow = MutableStateFlow<OnlineTrack?>(null)

    /**
     * The [OnlineTrack] currently playing via [playOnlineTrack], or `null` when playback
     * is a normal local, [Audio]-backed track. [BasePlayerFragment] collects this to keep
     * the player screen's title/artist/album in sync with what's actually playing — see
     * [playOnlineTrack]'s kdoc for why that sync doesn't happen "for free" the way it does
     * for local songs.
     */
    val currentOnlineTrackFlow: StateFlow<OnlineTrack?> = _currentOnlineTrackFlow.asStateFlow()

    /** Plain-getter equivalent of [currentOnlineTrackFlow], for call sites that just need a one-off check rather than a collector. */
    fun getCurrentOnlineTrack(): OnlineTrack? = _currentOnlineTrackFlow.value

    /**
     * Plays a single [OnlineTrack] immediately — for
     * [app.simple.felicity.repository.online.OnlineSource.INTERNET_ARCHIVE], call
     * `InternetArchiveRepository.resolveStreamUrl()` first and pass the result via
     * [streamUrlOverride], since that source's search results never carry a
     * ready-to-play `streamUrl` of their own.
     *
     * Deliberately **not** integrated with the local-library queue: this does not touch
     * [songs] / [originalQueue] / [shuffledQueue] or update the playback-stats database
     * (all of which are typed around [Audio], a Room entity — an online track has no
     * corresponding row). It bypasses [setSongs] entirely and hands the controller a
     * single, disposable [MediaItem]. Practically, that means: no queue mixing with local
     * songs, no favorite/stats tracking, and pressing "next" afterward does nothing
     * meaningful. This is intentionally the minimal "play this one thing now" primitive —
     * folding online tracks into the full queue/shuffle/stats system would mean making
     * that entire pipeline polymorphic over more than just [Audio], which is a much larger,
     * separate change.
     *
     * @param track The track to play.
     * @param streamUrlOverride Required for Internet Archive results (see above); ignored
     *                          for every other source, which already carries its own
     *                          [OnlineTrack.streamUrl].
     * @return `false` if there is no controller yet, or no stream URL is available at all.
     */
    fun playOnlineTrack(track: OnlineTrack, streamUrlOverride: String? = null): Boolean {
        val controller = mediaController ?: return false
        val url = streamUrlOverride ?: track.streamUrl ?: return false

        val mediaItem = MediaItem.Builder()
            .setMediaId("online:${track.source}:${track.id}")
            .setUri(url)
            .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(track.title)
                        .setArtist(track.subtitle)
                        .setArtworkUri(track.artworkUrl?.let { Uri.parse(it) })
                        .build()
            )
            .build()

        controller.setMediaItem(mediaItem)
        controller.prepare()
        controller.play()
        _currentOnlineTrackFlow.value = track
        return true
    }

    // ---- Online queue (playlist) support ---------------------------------------------
    //
    // playOnlineTrack() above is the "play one thing now" primitive with no queue concept.
    // Playing a whole YouTube playlist needs next/previous/reorder, which is what this
    // section adds — as a separate, parallel queue rather than folding into
    // songs/originalQueue/shuffledQueue, for the same reason playOnlineTrack itself stayed
    // separate: those are typed around the local Audio Room entity.
    //
    // Unlike the local queue, an online queue can't have every item's MediaItem prepared
    // upfront: each OnlineTrack needs a fresh, on-demand-resolved stream URL right before
    // it plays (YouTube's URLs expire and are session-bound), and pre-resolving dozens of
    // tracks at once would be slow and mostly wasted work. So next()/previous() resolve
    // just the one adjacent track being moved to, via [onlineStreamResolver].

    private val _onlineQueueFlow = MutableStateFlow<List<OnlineTrack>>(emptyList())

    /** The full ordered queue when playing a YouTube playlist; empty when not. */
    val onlineQueueFlow: StateFlow<List<OnlineTrack>> = _onlineQueueFlow.asStateFlow()

    private val _onlineQueueIndexFlow = MutableStateFlow(-1)

    /** Index of [getCurrentOnlineTrack] within [onlineQueueFlow], or -1 when there is no online queue. */
    val onlineQueueIndexFlow: StateFlow<Int> = _onlineQueueIndexFlow.asStateFlow()

    private val _onlineQueueErrorFlow = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val onlineQueueErrorFlow: SharedFlow<String> = _onlineQueueErrorFlow.asSharedFlow()

    /**
     * Resolves a direct, playable stream URL for an [OnlineTrack] — assigned once by
     * whichever ViewModel has a `YoutubeRepository`/Hilt available (this is a plain
     * `object`, so it can't `@Inject` one itself). Re-assigning it to an equivalent lambda
     * on every ViewModel construction is harmless.
     */
    var onlineStreamResolver: (suspend (OnlineTrack) -> String?)? = null

    /** Starts playing [tracks] as a reorderable, skippable queue, beginning at [startIndex]. */
    fun playOnlineQueue(tracks: List<OnlineTrack>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        _onlineQueueFlow.value = tracks
        _onlineQueueIndexFlow.value = startIndex.coerceIn(0, tracks.lastIndex)
        playCurrentOnlineQueueEntry()
    }

    /** True while an online (YouTube playlist) queue is driving playback. */
    fun isOnlineQueueActive(): Boolean = _onlineQueueFlow.value.isNotEmpty()

    fun hasNextInOnlineQueue(): Boolean =
        _onlineQueueFlow.value.isNotEmpty() && _onlineQueueIndexFlow.value < _onlineQueueFlow.value.lastIndex

    fun hasPreviousInOnlineQueue(): Boolean =
        _onlineQueueFlow.value.isNotEmpty() && _onlineQueueIndexFlow.value > 0

    fun nextInOnlineQueue() {
        if (!hasNextInOnlineQueue()) return
        _onlineQueueIndexFlow.value += 1
        playCurrentOnlineQueueEntry()
    }

    fun previousInOnlineQueue() {
        if (!hasPreviousInOnlineQueue()) return
        _onlineQueueIndexFlow.value -= 1
        playCurrentOnlineQueueEntry()
    }

    /** Jumps straight to [index] in the current online queue (e.g. tapping a row in the queue UI). */
    fun jumpToOnlineQueueIndex(index: Int) {
        if (index !in _onlineQueueFlow.value.indices) return
        _onlineQueueIndexFlow.value = index
        playCurrentOnlineQueueEntry()
    }

    /**
     * Applies a new track order (e.g. from a drag-to-reorder UI), keeping playback on
     * whichever track is currently playing rather than jumping to whatever now sits at the
     * old index.
     */
    fun reorderOnlineQueue(newOrder: List<OnlineTrack>) {
        val currentTrack = _onlineQueueFlow.value.getOrNull(_onlineQueueIndexFlow.value)
        _onlineQueueFlow.value = newOrder

        val newIndex = currentTrack?.let { playing ->
            newOrder.indexOfFirst { it.source == playing.source && it.id == playing.id }
        } ?: -1

        if (newIndex >= 0) {
            _onlineQueueIndexFlow.value = newIndex
        }
    }

    fun clearOnlineQueue() {
        onlineQueueJob?.cancel()
        onlineQueueJob = null
        _onlineQueueFlow.value = emptyList()
        _onlineQueueIndexFlow.value = -1
    }

    /**
     * The in-flight resolve+play for the current online-queue entry. Each new request cancels
     * the previous one, and the result is re-checked against the live index after resolving,
     * so rapidly tapping next/previous can't let an older resolve finish last and play a track
     * that no longer matches the index the UI shows.
     */
    private var onlineQueueJob: Job? = null

    private fun playCurrentOnlineQueueEntry() {
        val expectedIndex = _onlineQueueIndexFlow.value
        val track = _onlineQueueFlow.value.getOrNull(expectedIndex) ?: return

        onlineQueueJob?.cancel()
        onlineQueueJob = scope.launch {
            val url = onlineStreamResolver?.invoke(track)
            // Superseded while resolving (another next/previous, reorder, or the queue was cleared).
            if (_onlineQueueIndexFlow.value != expectedIndex ||
                    _onlineQueueFlow.value.getOrNull(expectedIndex)?.id != track.id) {
                return@launch
            }
            if (url != null) {
                playOnlineTrack(track, url)

                // Pre-resolve stream URLs for the next 2 tracks in online queue for gapless playback
                val queue = _onlineQueueFlow.value
                val currentIndex = _onlineQueueIndexFlow.value
                val next1 = queue.getOrNull(currentIndex + 1)
                val next2 = queue.getOrNull(currentIndex + 2)
                launch(Dispatchers.IO) {
                    if (next1 != null) runCatching { onlineStreamResolver?.invoke(next1) }
                    if (next2 != null) runCatching { onlineStreamResolver?.invoke(next2) }
                }
            } else {
                _onlineQueueErrorFlow.emit("Couldn't get a playable stream for \"${track.title}\"")
            }
        }
    }

    /**
     * Provide a new queue to the controller and notify UI. Position is clamped to valid range.
     * Note: Emission order between list and position is not strictly guaranteed due to coroutines,
     * but replay=1 on both flows ensures UI will observe the latest of each.
     */
    fun setSongs(audios: List<Audio>, position: Int = 0, startPositionMs: Long = 0L, autoPlay: Boolean = false, isRestore: Boolean = false) {
        // An online track may have been playing — local playback taking over means the
        // player screen should go back to showing real Audio-backed info again.
        _currentOnlineTrackFlow.value = null
        clearOnlineQueue()

        Log.d(
                TAG,
                "setSongs called: count=${audios.size}, position=$position, startPositionMs=$startPositionMs, autoPlay=$autoPlay"
        )

        // simply skip to the song position since list is same and user does not want shuffling here.
        if (ShufflePreferences.isNoReshuffleEnabled()
                && shuffledQueue.isNotEmpty()
                && audios.size == originalQueue.size
                && audios.indices.all { audios[it].id == originalQueue[it].id }
        ) {
            val clickedSong = audios.getOrNull(position)
            val shuffledPos = clickedSong?.let { song ->
                shuffledQueue.indexOfFirst { it.id == song.id }
            } ?: -1
            if (shuffledPos >= 0) {
                Log.d(
                        TAG,
                        "setSongs: shuffle active and same queue detected — seeking to shuffled position $shuffledPos instead of reshuffling"
                )
                updatePosition(shuffledPos, forcePlay = autoPlay)
                return
            }
        }

        // Block notifyCurrentPosition for the old queue until the new items are set.
        isQueueBeingReplaced = true

        // Discard any seeks queued for the previous queue.
        pendingSeekPositions.clear()

        // Always remember the canonical order so we can restore it when shuffle is turned off.
        // This is a simple reference copy — no work done on the main thread yet.
        originalQueue = audios

        if (audios.isEmpty()) {
            isQueueBeingReplaced = false
            songs = emptyList()
            shuffledQueue = emptyList()
            mediaController?.clearMediaItems()
            mediaController?.stop()
            stopSeekPositionUpdates()
            scope.launch {
                _songPositionFlow.emit(0)
                _songListFlow.emit(emptyList())
            }
            return
        }

        // Set songs eagerly so that any synchronous callers (e.g. onStateReady) that read
        // getSongs() right after setSongs() see a non-empty list immediately — before the
        // coroutine below has a chance to run.  The coroutine may later replace this with the
        // shuffled order, but the important thing is that the queue is never momentarily empty.
        songs = audios
        currentSongPosition = position.coerceIn(0, audios.size - 1)

        // Launch immediately so the main thread is free. All the heavy work — shuffling
        // the list and building MediaItem objects — happens on the Default dispatcher.
        scope.launch {
            data class PrepResult(
                    val activeQueue: List<Audio>,
                    val newShuffledQueue: List<Audio>,
                    val clampedPosition: Int,
                    val mediaItems: List<MediaItem>
            )

            val prep = withContext(Dispatchers.Default) {
                val shuffleOn = ShufflePreferences.isShuffleEnabled()
                val activeQueue: List<Audio>
                val newShuffledQueue: List<Audio>

                if (shuffleOn && isRestore.not()) {
                    // Smart shuffle keeps artists spread out and anchors the tapped song first.
                    val startSong = audios.getOrNull(position)
                    val shuffled = smartShuffle(audios, { it.getProperArtists() }, startSong)
                    activeQueue = shuffled
                    newShuffledQueue = shuffled
                } else {
                    activeQueue = audios
                    newShuffledQueue = emptyList()
                }

                val clampedPosition = if (shuffleOn && isRestore.not()) 0 else position.coerceIn(0, activeQueue.size - 1)

                val mediaItems = activeQueue.map { it.toMediaItem() }

                PrepResult(activeQueue, newShuffledQueue, clampedPosition, mediaItems)
            }

            // Back on the main thread — update all shared state and hand off to ExoPlayer.
            shuffledQueue = prep.newShuffledQueue
            songs = prep.activeQueue
            currentSongPosition = prep.clampedPosition

            scope.launch {
                // Always emit the position flow so every subscriber sees the new song.
                // The setter only emits when the index number changes, but with shuffle the
                // index is always 0 — so the song at that position is completely different
                // yet the setter's guard would silently swallow the event. We emit here
                // unconditionally to cover that case, and also notify any legacy listeners.
                _songPositionFlow.emit(prep.clampedPosition)
                _songSeekPositionFlow.emit(startPositionMs)
                withContext(Dispatchers.Main) {
                    listeners.forEach { it.onAudioChange(getCurrentSong()) }
                }
            }

            pendingSeekPositions.add(prep.clampedPosition)

            if (mediaController != null) {
                val controller = mediaController!!
                val oldCount = controller.mediaItemCount

                /**
                 * When the player already has items loaded we can surgically replace them
                 * using replaceMediaItems, which keeps the decoder pipeline alive and avoids
                 * the full prepare() stall. We still need prepare() for the very first load
                 * (oldCount == 0) because the player has never been initialized yet.
                 */
                if (oldCount > 0) {
                    controller.replaceMediaItems(0, oldCount, prep.mediaItems)
                    controller.seekTo(prep.clampedPosition, startPositionMs)
                } else {
                    controller.setMediaItems(prep.mediaItems, prep.clampedPosition, startPositionMs)
                    controller.prepare()
                }

                if (autoPlay) {
                    controller.play()
                }
            } else {
                isQueueBeingReplaced = false
            }

            startSeekPositionUpdates()
            _songListFlow.emit(songs)
        }
    }

    fun getSongs(): List<Audio> = songs
    fun getQueueSize(): Int = songs.size

    /**
     * Returns the queue in its original, unshuffled order. When shuffle is off this is
     * identical to [getSongs]. Save this instead of [getSongs] so the database always
     * stores the canonical order and can reconstruct either mode on restore.
     */
    fun getOriginalQueue(): List<Audio> = originalQueue.ifEmpty { songs }

    fun getCurrentSong(): Audio? = songs.getOrNull(currentSongPosition)

    /**
     * Returns true if the given list has the exact same song IDs in the same order as the current queue.
     */
    fun isSameQueue(audios: List<Audio>): Boolean {
        if (audios.size != songs.size) return false
        return audios.indices.all { audios[it].id == songs[it].id }
    }

    /**
     * Updates the internal song list and emits the new list to observers WITHOUT touching
     * the media controller. Kept for compatibility; prefer [moveQueueItemSilently] or
     * [removeQueueItemSilently] for drag/swipe gestures so the ExoPlayer queue is also
     * updated surgically without any decoder reset.
     */
    fun updateQueueSilently(audios: List<Audio>, newPosition: Int) {
        this.songs = audios
        if (!ShufflePreferences.isShuffleEnabled()) {
            this.originalQueue = audios
        }
        val clampedPosition = if (audios.isEmpty()) 0 else newPosition.coerceIn(0, audios.size - 1)
        currentSongPosition = clampedPosition
        scope.launch {
            _songListFlow.emit(this@MediaPlaybackManager.songs)
        }

        // Update the media controller's queue in the background without prepare() to avoid interrupting playback.
        scope.launch {
            val mediaItems = withContext(Dispatchers.Default) {
                audios.map { it.toMediaItem() }
            }

            /**
             * replaceMediaItems swaps every item in the queue without resetting the decoder,
             * so there is no playback gap or app-level stutter. After the swap we seek to the
             * correct position so ExoPlayer knows which track is active.
             */
            val controller = mediaController ?: return@launch
            val oldCount = controller.mediaItemCount
            if (oldCount > 0) {
                controller.replaceMediaItems(0, oldCount, mediaItems)
            } else {
                controller.setMediaItems(mediaItems, clampedPosition, getSeekPosition())
                controller.prepare()
            }
            controller.seekTo(clampedPosition, getSeekPosition())
        }
    }

    /**
     * Moves a single media item in the ExoPlayer queue from [fromIndex] to [toIndex] without
     * interrupting playback. Also updates the internal song list to stay in sync.
     * Safe to call for drag-reorder gestures — the decoder is never reset.
     *
     * Does NOT emit [_songPositionFlow]. A queue reorder means the same song is still playing —
     * just at a different index. Emitting songPositionFlow would trigger onAudio() in every
     * observer which re-highlights the wrong adapter position while a drag is in progress.
     */
    fun moveQueueItemSilently(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (fromIndex !in songs.indices || toIndex !in songs.indices) {
            Log.w(TAG, "moveQueueItemSilently: invalid indices from=$fromIndex to=$toIndex (size=${songs.size})")
            return
        }

        // Capture the currently playing song BEFORE mutating the list
        val currentSong = getCurrentSong()

        // Update internal list
        val newList = songs.toMutableList()
        val moved = newList.removeAt(fromIndex)
        newList.add(toIndex, moved)
        this.songs = newList

        // Re-derive where the playing song ended up, suppressing the position flow emission —
        // the song itself hasn't changed, only its index in the queue.
        val newCurrentPosition = currentSong
            ?.let { cs -> this.songs.indexOfFirst { it.id == cs.id } }
            ?.coerceAtLeast(0) ?: currentSongPosition
        suppressPositionEmit = true
        currentSongPosition = newCurrentPosition
        suppressPositionEmit = false

        Log.d(TAG, "moveQueueItemSilently: $fromIndex -> $toIndex moved=${moved.id} playingId=${currentSong?.id} " +
                "playingPos=$currentSongPosition size=${songs.size}")

        // Surgically move item in ExoPlayer — no setMediaItems, no prepare, no gap
        mediaController?.moveMediaItem(fromIndex, toIndex)

        scope.launch {
            _songListFlow.emit(this@MediaPlaybackManager.songs)
        }
    }

    /**
     * Call once when a drag-reorder gesture ends. While dragging, [moveQueueItemSilently] keeps the
     * position flow quiet so observers don't flicker; this single final emission re-syncs every
     * observer (cover pager, mini player, queue highlight) to where the playing song actually ended
     * up, so nothing keeps showing the item that used to sit at the old index.
     */
    fun finishQueueReorder() {
        val position = currentSongPosition
        if (position !in songs.indices) return
        Log.d(TAG, "finishQueueReorder: position=$position id=${songs[position].id} size=${songs.size}")
        scope.launch {
            _songListFlow.emit(this@MediaPlaybackManager.songs)
            _songPositionFlow.emit(position)
        }
    }

    /**
     * Removes the item at [index] from the ExoPlayer queue without interrupting playback.
     * Also updates the internal song list. Safe to call for swipe-to-remove gestures.
     * When the currently playing song is removed, ExoPlayer auto-advances to the next item;
     * we ensure internal state and UI position are kept in sync.
     */
    fun removeQueueItemSilently(index: Int) {
        if (index !in songs.indices) {
            Log.w(TAG, "removeQueueItemSilently: invalid index=$index (size=${songs.size})")
            return
        }

        val removedSong = songs[index]
        val currentSong = getCurrentSong()
        val wasPlayingRemovedSong = currentSong?.id == removedSong.id
        val newList = songs.toMutableList()
        newList.removeAt(index)
        this.songs = newList
        if (originalQueue.isNotEmpty()) {
            originalQueue = originalQueue.filterNot { it.id == removedSong.id }
        }

        // Figure out where the currently playing song lands after removal
        val newCurrentPosition = if (wasPlayingRemovedSong) {
            // The playing song itself was removed — clamp to valid range
            index.coerceAtMost((newList.size - 1).coerceAtLeast(0))
        } else {
            currentSong?.let { cs -> newList.indexOfFirst { it.id == cs.id } }
                ?.coerceAtLeast(0) ?: currentSongPosition
        }
        // Update internal position before ExoPlayer removal so listeners see correct state
        currentSongPosition = newCurrentPosition

        // Surgically remove item in ExoPlayer — no setMediaItems, no prepare, no gap.
        // ExoPlayer will automatically advance to the next item when the current item is removed.
        mediaController?.removeMediaItem(index)

        if (wasPlayingRemovedSong) {
            scope.launch {
                if (newList.isEmpty()) {
                    // Queue is now empty — stop playback
                    mediaController?.stop()
                    stopSeekPositionUpdates()
                    _playbackStateFlow.emit(MediaConstants.PLAYBACK_STOPPED)
                    _songSeekPositionFlow.emit(0L)
                } else {
                    // ExoPlayer auto-advances; force seek to confirm correct item and ensure
                    // playback continues even if we were in a buffering state.
                    mediaController?.seekTo(newCurrentPosition, 0L)
                    mediaController?.play()
                }
                _songPositionFlow.emit(newCurrentPosition)
            }
        }

        scope.launch {
            _songListFlow.emit(this@MediaPlaybackManager.songs)
        }
    }

    /**
     * Removes every song from the queue except the currently playing one, without
     * interrupting playback. The currently playing song becomes the sole item in the
     * queue at index 0. Safe to call for a "Clear queue" action.
     *
     * Unlike [moveQueueItemSilently] (a pure reorder), the queue actually shrinks here and
     * the playing song's index genuinely changes (e.g. 3 -> 0) — exactly like the "some other
     * item removed, current position shifts" branch of [removeQueueItemSilently]. So this
     * DOES let [currentSongPosition]'s normal setter run and emit [_songPositionFlow],
     * ensuring every observer that keys off the raw index (not just the song list) learns
     * the position is now 0 instead of being left showing the old, stale index.
     */
    fun clearQueueExceptCurrent() {
        if (songs.size <= 1) return
        val current = getCurrentSong() ?: return
        val currentIndex = currentSongPosition.coerceIn(0, songs.size - 1)

        this.songs = listOf(current)
        this.originalQueue = listOf(current)
        currentSongPosition = 0

        // Surgically remove every item except the current one from ExoPlayer's queue —
        // no setMediaItems, no prepare, no gap in playback.
        val controller = mediaController
        if (controller != null) {
            val count = controller.mediaItemCount
            if (count > 1) {
                if (currentIndex + 1 < count) {
                    controller.removeMediaItems(currentIndex + 1, count)
                }
                if (currentIndex > 0) {
                    controller.removeMediaItems(0, currentIndex)
                }
            }
            // Belt-and-suspenders: explicitly confirm the controller's active index now
            // matches position 0, in case ExoPlayer doesn't reflect the reindex in
            // currentMediaItemIndex immediately after the surgical removals above.
            if (controller.currentMediaItemIndex != 0) {
                controller.seekTo(0, controller.currentPosition)
            }
        }

        scope.launch {
            _songListFlow.emit(this@MediaPlaybackManager.songs)
        }
    }

    // Line 133
    fun playCurrent() {
        // Only seek if we are NOT at the correct index already
        if (mediaController?.currentMediaItemIndex != currentSongPosition) {
            mediaController?.seekTo(currentSongPosition, 0L)
        }
        // Just play. If we are already there, this resumes perfectly.
        mediaController?.play()
        startSeekPositionUpdates()
    }

    fun playSong(audio: Audio) {
        val wasOnlineActive = _currentOnlineTrackFlow.value != null
        _currentOnlineTrackFlow.value = null
        clearOnlineQueue()

        val index = songs.indexOfFirst { it.id == audio.id }
        if (index != -1) {
            if (wasOnlineActive) {
                setSongs(songs, index, autoPlay = true)
            } else {
                currentSongPosition = index
                playCurrent()
            }
        } else {
            setSongs(listOf(audio), 0, autoPlay = true)
        }
    }

    fun pause() {
        mediaController?.pause()
        // Stop seek updates when paused to reduce unnecessary processing
        // UI will get the final position from the playback state change
        stopSeekPositionUpdates()
    }

    fun setPlayerVolume(volume: Float) {
        mediaController?.volume = volume.coerceIn(0f, 1f)
    }

    fun play() {
        if (mediaController == null) {
            Log.w(TAG, "play() called but mediaController is null")
            return
        }
        if (songs.isEmpty()) {
            Log.w(TAG, "play() called but songs list is empty")
            return
        }
        Log.d(
                TAG,
                "play() called: currentPosition=$currentSongPosition, mediaItemCount=${mediaController?.mediaItemCount}"
        )
        mediaController?.play()
        startSeekPositionUpdates()
    }

    fun startPlayingIfPaused() {
        if (mediaController?.isPlaying == false) {
            play()
        }
    }

    fun stop() {
        mediaController?.stop()
        stopSeekPositionUpdates()
    }

    fun isPlaying(): Boolean {
        return mediaController?.isPlaying == true
    }

    /**
     * Returns which of the five queue slots (0–4) is currently active.
     */
    fun getActiveQueueId(): Int = activeQueueId

    /**
     * Guards against overlapping queue-switch operations. While a switch is in
     * progress any subsequent [switchToQueue] call is silently ignored so the
     * first switch completes cleanly without racing against a second one.
     */
    @Volatile
    private var isSwitchingQueue: Boolean = false

    /**
     * Switches the active playback queue to the given slot without interrupting the
     * currently playing song.
     *
     * <p>The current queue is first saved to its archive slot, then the target queue
     * is loaded from the database. If the target queue has songs, they replace the
     * active queue — but the currently playing song continues uninterrupted. If the
     * target queue is empty the queue panel simply shows a blank list.</p>
     *
     * <p>Concurrent calls are ignored while a switch is already in progress to
     * prevent state corruption from overlapping database writes.</p>
     *
     * @param queueId The queue slot to switch to (0–4).
     * @param context The application context for database access.
     */
    fun switchToQueue(queueId: Int, context: Context) {
        if (queueId == activeQueueId) {
            Log.d(TAG, "switchToQueue: already on queue $queueId, ignoring")
            return
        }

        if (queueId !in 0 until PlaybackStateManager.QUEUE_COUNT) {
            Log.w(TAG, "switchToQueue: invalid queue ID $queueId, ignoring")
            return
        }

        if (isSwitchingQueue) {
            Log.w(TAG, "switchToQueue: switch already in progress, ignoring request for queue $queueId")
            return
        }

        Log.d(TAG, "switchToQueue: switching from queue $activeQueueId to queue $queueId")

        isSwitchingQueue = true
        val previousQueueId = activeQueueId

        scope.launch {
            try {
                // Capture the current playback position on the main thread BEFORE
                // switching to the IO dispatcher — getSeekPosition() reads from
                // the media controller which must only be touched on the main thread.
                val capturedPosition = currentSongPosition
                val capturedSeek = getSeekPosition()

                val switchResult = withContext(Dispatchers.IO) {
                    PlaybackStateManager.switchToQueue(
                            context, previousQueueId, queueId,
                            capturedPosition, capturedSeek
                    )
                }

                withContext(Dispatchers.Main) {
                    if (switchResult.songs.isNotEmpty()) {
                        val targetSongs = switchResult.songs

                        // Use the restored playback position from when the user
                        // last left this queue, clamped to the valid range.
                        val newPosition = switchResult.lastPosition
                        val newSeek = switchResult.lastSeek

                        // Replace the internal queue state with the loaded songs.
                        // Shuffle is reset — the loaded queue appears in its saved order.
                        originalQueue = targetSongs
                        shuffledQueue = emptyList()
                        songs = targetSongs

                        suppressPositionEmit = true
                        currentSongPosition = newPosition
                        suppressPositionEmit = false

                        // Build the MediaItem list on a background thread to avoid
                        // janking the main thread for large queues.
                        val mediaItems = withContext(Dispatchers.Default) {
                            targetSongs.map { it.toMediaItem() }
                        }

                        val controller = mediaController
                        if (controller != null) {
                            isQueueBeingReplaced = true
                            pendingSeekPositions.clear()
                            pendingSeekPositions.add(newPosition)

                            val oldCount = controller.mediaItemCount

                            if (oldCount > 0) {
                                // replaceMediaItems swaps the queue in-place but does NOT
                                // change the current playback index — ExoPlayer keeps
                                // playing whatever sits at the old index number in the
                                // new queue. We must explicitly seekTo so ExoPlayer
                                // jumps to the restored position in the new queue.
                                controller.replaceMediaItems(0, oldCount, mediaItems)
                                controller.seekTo(newPosition, newSeek)
                            } else {
                                controller.setMediaItems(mediaItems, newPosition, newSeek)
                                controller.prepare()
                            }
                        }

                        // Emit the new state so all observers (ViewModel → Fragment) update.
                        _songListFlow.emit(songs)
                        _songPositionFlow.emit(newPosition)

                        Log.d(TAG, "switchToQueue: queue $queueId loaded with ${targetSongs.size} songs, " +
                                "position=$newPosition, seek=$newSeek")
                    } else {
                        // Target queue is empty — clear everything so the UI shows blank.
                        songs = emptyList()
                        originalQueue = emptyList()
                        shuffledQueue = emptyList()
                        currentSongPosition = 0
                        mediaController?.clearMediaItems()
                        mediaController?.stop()
                        stopSeekPositionUpdates()
                        _songListFlow.emit(emptyList())
                        _songPositionFlow.emit(0)

                        Log.d(TAG, "switchToQueue: queue $queueId is empty, cleared playback")
                    }

                    // Mark the switch as fully complete — DB archive, in-memory state,
                    // and ExoPlayer are all updated. Notify observers of the new queue ID.
                    activeQueueId = queueId
                    _activeQueueIdFlow.emit(queueId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "switchToQueue: failed to switch to queue $queueId", e)
                activeQueueId = previousQueueId
            } finally {
                isSwitchingQueue = false
            }
        }
    }

    /**
     * Sets the active queue ID directly, used during cold-launch restore when the
     * database tells us which queue was active last session.
     *
     * @param queueId The queue slot ID (0–4) that was last active.
     */
    fun setActiveQueueId(queueId: Int) {
        if (queueId in 0 until PlaybackStateManager.QUEUE_COUNT) {
            if (activeQueueId != queueId) {
                activeQueueId = queueId
                scope.launch {
                    _activeQueueIdFlow.emit(queueId)
                }
            }
        }
    }

    fun flipState() {
        if (mediaController == null) {
            Log.w(TAG, "flipState() called but mediaController is null")
            return
        }
        if (songs.isEmpty()) {
            Log.w(TAG, "flipState() called but songs list is empty")
            return
        }
        Log.d(
                TAG,
                "flipState() called: isPlaying=${mediaController?.isPlaying}, mediaItemCount=${mediaController?.mediaItemCount}"
        )
        if (mediaController?.isPlaying == true) {
            pause()
        } else {
            play()
        }
    }

    fun next() {
        if (_onlineQueueFlow.value.isNotEmpty()) {
            nextInOnlineQueue()
            return
        }

        if (_currentOnlineTrackFlow.value != null) {
            val nextPos = findNextNonSkippedPosition(currentSongPosition) ?: currentSongPosition
            setSongs(songs, nextPos, autoPlay = true)
            return
        }

        lastNavigationDirection = true
        val nextPos = findNextNonSkippedPosition(currentSongPosition)
        if (nextPos != null) {
            // The immediate next item goes through seekToNextMediaItem() so the service can
            // crossfade into it; any other target is a plain jump.
            if (mediaController?.nextMediaItemIndex == nextPos) {
                mediaController?.seekToNextMediaItem()
            } else {
                mediaController?.seekTo(nextPos, 0L)
            }
        } else if (mediaController?.hasNextMediaItem() == true) {
            mediaController?.seekToNextMediaItem()
        }
    }

    fun previous() {
        if (_onlineQueueFlow.value.isNotEmpty()) {
            previousInOnlineQueue()
            return
        }

        if (_currentOnlineTrackFlow.value != null) {
            setSongs(songs, currentSongPosition, autoPlay = true)
            return
        }

        if (getSeekPosition() > 3000L) {
            // If we're more than 3 seconds into the song, just seek to the start for a quick restart.
            mediaController?.seekTo(currentSongPosition, 0L)
            return
        }

        lastNavigationDirection = false
        if (mediaController?.hasPreviousMediaItem() == true) {
            mediaController?.seekToPreviousMediaItem()
            // Let ExoPlayer handle the transition naturally for gapless playback
            // Don't force position updates here
        }
    }

    @MainThread
    fun getSeekPosition(): Long {
        ensureOnMainThread {
            val position = mediaController?.currentPosition ?: 0L
            val duration = getDuration()
            // Clamp to [0, duration] when duration is known
            return if (duration > 0L) position.coerceIn(0L, duration) else max(0L, position)
        }
    }

    fun seekTo(position: Long) {
        val duration = getDuration()
        val clamped = if (duration > 0L) position.coerceIn(0L, duration) else max(0L, position)
        mediaController?.seekTo(clamped)
        // StateFlow update is instant and non-suspending, no coroutine wrapper needed
        _songSeekPositionFlow.value = clamped
    }

    fun seekRelative(offsetMs: Long) {
        val current = getSeekPosition()
        seekTo(current + offsetMs)
    }

    fun getCurrentSongPosition(): Int {
        return currentSongPosition
    }

    fun getCurrentSongId(): Long? {
        return getCurrentSong()?.id
    }

    fun updatePosition(position: Int, forcePlay: Boolean = false) {
        if (_currentOnlineTrackFlow.value != null) {
            if (position in songs.indices) {
                setSongs(songs, position, autoPlay = forcePlay)
            }
            return
        }

        if (position != currentSongPosition) {
            if (position in songs.indices) {
                lastNavigationDirection = position > currentSongPosition
                currentSongPosition = position
                if (mediaController?.currentMediaItemIndex != position) {
                    pendingSeekPositions.add(position)
                    mediaController?.seekTo(position, 0L)
                }
                if (forcePlay) {
                    // Explicit user tap: always start playback regardless of prior pause state.
                    mediaController?.play()
                    startSeekPositionUpdates()
                } else if (mediaController?.isPlaying == true) {
                    // Passive navigation (pager swipe, mini player): keep running if already playing.
                    startSeekPositionUpdates()
                }
            } else {
                Log.w(TAG, "Invalid song position: $position. Must be between 0 and ${songs.size - 1}.")
            }
        } else {
            // Same position: resume only when the user explicitly tapped and player is paused.
            if (forcePlay && mediaController?.isPlaying == false) {
                mediaController?.play()
                startSeekPositionUpdates()
            }
        }
    }

    /**
     * Prefer controller duration when available; fallback to model.
     */
    fun getDuration(): Long {
        val controllerDuration = mediaController?.duration ?: C.TIME_UNSET
        return when {
            controllerDuration != C.TIME_UNSET && controllerDuration >= 0L -> controllerDuration
            else -> getCurrentSong()?.duration ?: 0L
        }
    }

    fun getSongAt(position: Int): Audio? {
        return if (position in songs.indices) {
            songs[position]
        } else {
            Log.w(TAG, "Invalid song position: $position. Must be between 0 and ${songs.size - 1}.")
            null
        }
    }

    fun notifyRepeatMode(repeatMode: Int) {
        scope.launch { _repeatModeFlow.emit(repeatMode) }
    }

    /**
     * Switches the active playback queue between the original order and a shuffled order
     * without interrupting the currently playing song.
     *
     * When [enabled] is `true`, a fresh shuffled copy of [originalQueue] is built with
     * the currently playing song placed first so it keeps playing uninterrupted. ExoPlayer
     * then receives the shuffled list and continues from position 0.
     *
     * When [enabled] is `false`, the original queue is restored and the player seeks to
     * wherever the current song lives in that list so playback continues seamlessly.
     *
     * This is intentionally called from the player service as a reaction to the
     * [ShufflePreferences.SHUFFLE] preference changing, keeping all active-state
     * decisions in one central place.
     */
    fun setShuffleEnabled(enabled: Boolean) {
        // Capture both values right here on the main thread before we hand off to the
        // background — getSeekPosition() reads mediaController.currentPosition which
        // must be read on the main thread, and getCurrentSong() reads the in-memory list.
        val currentSong = getCurrentSong()
        val seekPosition = getSeekPosition()

        scope.launch {
            // The shuffle algorithm and the song-to-MediaItem mapping can be slow for
            // large libraries, so we push both off the main thread entirely.
            data class QueueResult(val active: List<Audio>, val shuffled: List<Audio>)

            val result = withContext(Dispatchers.Default) {
                if (enabled) {
                    val shuffled = smartShuffle(originalQueue, { it.getProperArtists() }, currentSong)
                    QueueResult(active = shuffled, shuffled = shuffled)
                } else {
                    QueueResult(active = originalQueue, shuffled = emptyList())
                }
            }

            if (result.active.isEmpty()) {
                _shuffleStateFlow.emit(enabled)
                return@launch
            }

            val mediaItems = withContext(Dispatchers.Default) {
                result.active.map { it.toMediaItem() }
            }

            // All state mutations run on the main thread so there are no data races
            // with ExoPlayer callbacks or other main-thread code.
            shuffledQueue = result.shuffled
            songs = result.active

            val newPosition = currentSong
                ?.let { cs -> result.active.indexOfFirst { it.id == cs.id } }
                ?.coerceAtLeast(0) ?: 0

            suppressPositionEmit = true
            currentSongPosition = newPosition
            suppressPositionEmit = false

            val controller = mediaController
            if (controller != null) {
                val oldCount = controller.mediaItemCount
                val activeControllerIndex = controller.currentMediaItemIndex
                val canReorderSurgically = oldCount > 0
                        && currentSong != null
                        && activeControllerIndex in 0 until oldCount
                        && controller.getMediaItemAt(activeControllerIndex).mediaId == currentSong.id.toString()

                if (canReorderSurgically) {
                    // Keep the active MediaItem untouched so ExoPlayer never tears down
                    // AudioTrack/MediaCodec or fires a playlist-change item transition.
                    if (activeControllerIndex + 1 < oldCount) {
                        controller.removeMediaItems(activeControllerIndex + 1, oldCount)
                    }
                    if (activeControllerIndex > 0) {
                        controller.removeMediaItems(0, activeControllerIndex)
                    }
                    if (newPosition > 0) {
                        controller.addMediaItems(0, mediaItems.subList(0, newPosition))
                    }
                    if (newPosition + 1 < mediaItems.size) {
                        controller.addMediaItems(newPosition + 1, mediaItems.subList(newPosition + 1, mediaItems.size))
                    }
                    Log.d(
                            TAG,
                            "Surgical queue swap for shuffle ${if (enabled) "enable" else "disable"}: " +
                                    "oldIndex=$activeControllerIndex -> newPosition=$newPosition, count=${mediaItems.size}"
                    )
                } else {
                    isQueueBeingReplaced = true
                    pendingSeekPositions.clear()
                    pendingSeekPositions.add(newPosition)

                    if (oldCount > 0) {
                        controller.replaceMediaItems(0, oldCount, mediaItems)
                        Log.d(
                                TAG,
                                "replaceMediaItems called for shuffle ${if (enabled) "enable" else "disable"}: oldCount=$oldCount, newCount=${mediaItems.size}"
                        )
                    } else {
                        controller.setMediaItems(mediaItems, newPosition, seekPosition)
                        controller.prepare()
                        Log.d(
                                TAG,
                                "setMediaItems called for shuffle ${if (enabled) "enable" else "disable"}: newCount=${mediaItems.size}, starting at position $newPosition"
                        )
                    }
                    controller.seekTo(newPosition, seekPosition)
                }
            }

            if (isPlaying()) {
                mediaController?.play()
            }

            _songListFlow.emit(songs)
            _songPositionFlow.emit(newPosition)
            _shuffleStateFlow.emit(enabled)

            Log.d(
                    TAG,
                    "Shuffle ${if (enabled) "enabled" else "disabled"}: queue swapped, continuing at position $newPosition"
            )
        }
    }

    /**
     * Called by the service when the ExoPlayer signals STATE_ENDED (end of queue).
     * Applies the current repeat mode behavior:
     *  - REPEAT_ONE / REPEAT_QUEUE: ExoPlayer handles natively, this is a no-op.
     *  - REPEAT_OFF: pause and seek back to the first song.
     *  - Online queue active: advance / wrap (repeat-all) / stop, honouring the end-of-track sleep timer.
     */
    fun handleQueueEnded() {
        // Online queue: ExoPlayer holds one item at a time, so this is the only place an
        // online queue's "end of song" is ever observed.
        if (_onlineQueueFlow.value.isNotEmpty()) {
            // End-of-track sleep timer: the song just finished, so stop here instead of advancing.
            if (SleepTimerManager.consumeIfArmedForEndOfTrack()) {
                mediaController?.pause()
                return
            }
            if (hasNextInOnlineQueue()) {
                nextInOnlineQueue()
                return
            }
            if (PlayerPreferences.getRepeatMode() == MediaConstants.REPEAT_QUEUE) {
                // Repeat-all: wrap around to the first entry.
                _onlineQueueIndexFlow.value = 0
                playCurrentOnlineQueueEntry()
                return
            }
            // End of the online queue with repeat off: stop on the last track. The LOCAL queue
            // position is deliberately untouched — it isn't what just finished.
            mediaController?.pause()
            scope.launch { _playbackStateFlow.emit(MediaConstants.PLAYBACK_PAUSED) }
            stopSeekPositionUpdates()
            return
        }

        // For REPEAT_OFF, ExoPlayer has no repeat so STATE_ENDED means the queue truly finished.
        // Seek to position 0 and pause.
        mediaController?.seekTo(0, 0L)
        mediaController?.pause()
        currentSongPosition = 0
        scope.launch {
            _playbackStateFlow.emit(MediaConstants.PLAYBACK_PAUSED)
            _songPositionFlow.emit(0)
            _songSeekPositionFlow.emit(0L)
        }
        stopSeekPositionUpdates()
    }

    /**
     * Emit seek position periodically while playing to keep UI in sync.
     * Only runs when actually needed to avoid overhead.
     */
    fun startSeekPositionUpdates(intervalMs: Long = 100L) {
        // Don't start multiple jobs - check if already running
        if (seekJob?.isActive == true) {
            return
        }

        seekJob?.cancel()
        seekJob = scope.launch {
            var lastEmittedPosition: Long? = null

            while (isActive) {
                val position = getSeekPosition()

                if (position != lastEmittedPosition) {
                    // If the position drops backward by less than 1000ms, it's likely a pipeline correction.
                    // Ignore it and let the next loop catch up naturally.
                    val isMinorStutter = lastEmittedPosition != null &&
                            position < lastEmittedPosition &&
                            (lastEmittedPosition - position) < 1000L

                    if (!isMinorStutter) {
                        _songSeekPositionFlow.value = position
                        lastEmittedPosition = position
                    }
                }

                delay(intervalMs.milliseconds)
            }
        }
    }

    fun stopSeekPositionUpdates() {
        seekJob?.cancel()
        seekJob = null
    }

    /**
     * Service can push controller state here; we also drive seek updates based on it.
     */
    fun notifyPlaybackState(state: Int) {
        lastKnownPlaybackState = state
        scope.launch {
            _playbackStateFlow.emit(state)
        }
        // Keep seek updates running ONLY for PLAYING state
        // For paused/buffering, stop updates to avoid interfering with ExoPlayer
        when (state) {
            MediaConstants.PLAYBACK_PLAYING -> startSeekPositionUpdates()
            MediaConstants.PLAYBACK_PAUSED -> {
                stopSeekPositionUpdates()
                // Emit final position when paused
                scope.launch {
                    _songSeekPositionFlow.emit(getSeekPosition())
                }
            }

            MediaConstants.PLAYBACK_BUFFERING -> {
                // Don't stop during buffering, but also don't restart if not running
                // ExoPlayer is handling buffer state, we shouldn't interfere
            }

            MediaConstants.PLAYBACK_STOPPED,
            MediaConstants.PLAYBACK_ENDED,
            MediaConstants.PLAYBACK_ERROR -> stopSeekPositionUpdates()

            else -> {
                // No-op
            }
        }
    }

    /**
     * Appends [audio] to the end of the current queue. If the queue is empty, starts playing immediately.
     * The new item is added both to the internal list and to the MediaController.
     */
    fun addToQueue(audio: Audio) {
        val newList = songs.toMutableList()
        newList.add(audio)

        if (songs.isEmpty()) {
            // Queue was empty — start fresh
            setSongs(newList, 0)
        } else {
            songs = newList
            originalQueue = originalQueue + audio
            // Guard the appended position against spurious ExoPlayer transition callbacks
            // that fire when addMediaItem triggers a state change (e.g. from STATE_ENDED).
            val addedAt = newList.size - 1
            pendingSeekPositions.add(addedAt)
            scope.launch {
                val uri = audio.uri.toPlaybackUri()
                val mediaItem = MediaItem.Builder()
                    .setMediaId(audio.id.toString())
                    .setUri(uri)
                    .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(audio.getProperTitle())
                                .setArtist(audio.getProperArtists())
                                .setAlbumTitle(audio.getProperAlbum())
                                .build()
                    )
                    .build()
                mediaController?.addMediaItem(mediaItem)
            }
            scope.launch {
                _songListFlow.emit(songs)
            }
        }
    }

    /**
     * Inserts [audio] immediately after the currently playing song so it plays next.
     * If the song already exists in the queue, it is repositioned (no duplicate is added).
     * If the queue is empty, starts playing immediately.
     */
    fun playNext(audio: Audio) {
        val newList = songs.toMutableList()

        if (newList.isEmpty()) {
            setSongs(mutableListOf(audio), 0)
            return
        }

        val insertAt = (currentSongPosition + 1).coerceAtMost(newList.size)
        val existingIndex = newList.indexOfFirst { it.id == audio.id }

        if (existingIndex != -1) {
            // Song already in queue — move it to the desired position instead of duplicating
            if (existingIndex == currentSongPosition + 1) {
                // Already right after current song, nothing to do
                return
            }
            // When moving an item that comes before the insert point, the target index shifts by -1
            // because the removal happens first. moveQueueItemSilently handles this correctly.
            val targetIndex = if (existingIndex < insertAt) {
                (insertAt - 1).coerceAtMost((newList.size - 1).coerceAtLeast(0))
            } else {
                insertAt.coerceAtMost((newList.size - 1).coerceAtLeast(0))
            }
            moveQueueItemSilently(existingIndex, targetIndex)
        } else {
            newList.add(insertAt, audio)
            songs = newList
            if (originalQueue.none { it.id == audio.id }) {
                originalQueue = originalQueue + audio
            }
            // Guard the inserted position against spurious ExoPlayer transition callbacks
            // that fire when addMediaItem triggers a state change (e.g. from STATE_ENDED).
            pendingSeekPositions.add(insertAt)

            scope.launch {
                val uri = audio.uri.toPlaybackUri()
                val mediaItem = MediaItem.Builder()
                    .setMediaId(audio.id.toString())
                    .setUri(uri)
                    .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(audio.getProperTitle())
                                .setArtist(audio.getProperArtists())
                                .setAlbumTitle(audio.getProperAlbum())
                                .build()
                    )
                    .build()
                mediaController?.addMediaItem(insertAt, mediaItem)
            }
            scope.launch {
                _songListFlow.emit(songs)
            }
        }
    }

    /**
     * Inserts [audio] immediately after the currently playing song, seeks to it, and starts
     * playback. If the song already exists in the queue it is moved to that position instead
     * of being duplicated. If the queue is empty the song becomes the only item and plays
     * from the start.
     *
     * Unlike [playNext], this function immediately seeks and plays the inserted song.
     *
     * @param audio The [Audio] track to insert and play.
     * @author Hamza417
     */
    fun insertAndPlay(audio: Audio) {
        val newList = songs.toMutableList()

        if (newList.isEmpty()) {
            setSongs(mutableListOf(audio), 0, autoPlay = true)
            return
        }

        val insertAt = (currentSongPosition + 1).coerceAtMost(newList.size)
        val existingIndex = newList.indexOfFirst { it.id == audio.id }

        if (existingIndex != -1) {
            // Song already exists in the queue — move it, then seek and play.
            if (existingIndex == currentSongPosition + 1) {
                // Already right after the current song; just seek and play.
                updatePosition(existingIndex, forcePlay = true)
                return
            }
            val targetIndex = if (existingIndex < insertAt) {
                (insertAt - 1).coerceAtMost((newList.size - 1).coerceAtLeast(0))
            } else {
                insertAt.coerceAtMost((newList.size - 1).coerceAtLeast(0))
            }
            moveQueueItemSilently(existingIndex, targetIndex)
            updatePosition(targetIndex, forcePlay = true)
        } else {
            // New song — insert, seek, and play.
            newList.add(insertAt, audio)
            songs = newList
            if (originalQueue.none { it.id == audio.id }) {
                originalQueue = originalQueue + audio
            }
            lastNavigationDirection = true
            currentSongPosition = insertAt
            pendingSeekPositions.add(insertAt)

            scope.launch {
                val uri = audio.uri.toPlaybackUri()
                val mediaItem = MediaItem.Builder()
                    .setMediaId(audio.id.toString())
                    .setUri(uri)
                    .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(audio.getProperTitle())
                                .setArtist(audio.getProperArtists())
                                .setAlbumTitle(audio.getProperAlbum())
                                .build()
                    )
                    .build()
                mediaController?.addMediaItem(insertAt, mediaItem)
                mediaController?.seekTo(insertAt, 0L)
                mediaController?.play()
                startSeekPositionUpdates()
            }
            scope.launch {
                _songListFlow.emit(songs)
            }
        }
    }

    /**
     * Notify the manager that ExoPlayer has moved to [position].
     *
     * User-initiated seeks (via [updatePosition] or [setSongs]) are registered in
     * [pendingSeekPositions]. When the callback arrives for such a position it is
     * treated as a confirmed user action and the always-skip flag is intentionally
     * ignored — the user explicitly chose to play that song.
     *
     * The always-skip check only fires for natural, automatic advances (end-of-track,
     * gapless play, etc.) so that "Always Skip" only applies to the auto-queue, never
     * to deliberate user interaction.
     */
    fun notifyCurrentPosition(rawPosition: Int, mediaId: String? = null) {
        // A queue reorder updates [songs] immediately while ExoPlayer's index catches up
        // asynchronously, so a callback can carry an index that no longer points at the item
        // it was generated for. Trust the media id over the raw index: if they disagree, the
        // index is stale and the song's real position in the current list is used instead.
        var position = rawPosition
        val id = mediaId?.toLongOrNull()
        if (id != null && !isQueueBeingReplaced && songs.getOrNull(rawPosition)?.id != id) {
            val remapped = songs.indexOfFirst { it.id == id }
            if (remapped >= 0) {
                Log.d(TAG, "notifyCurrentPosition: stale index $rawPosition for id=$id, remapped to $remapped")
                position = remapped
            }
        }
        if (isQueueBeingReplaced) {
            if (pendingSeekPositions.contains(position)) {
                // ExoPlayer just confirmed the first item of the new queue.
                // It is now safe to lift the guard and process this position normally.
                isQueueBeingReplaced = false
            } else {
                Log.d(
                        TAG,
                        "notifyCurrentPosition: discarding stale ExoPlayer callback (position=$position) — queue replacement in progress"
                )
                return
            }
        }
        if (position in songs.indices) {
            if (pendingSeekPositions.remove(position)) {
                // ExoPlayer just confirmed a position that was pre-registered as a pending seek.
                // This covers two cases:
                //  1. A real user-initiated seek (updatePosition / setSongs) — the position was
                //     already written to currentSongPosition before the seekTo call, so the setter
                //     won't fire again. No harm done.
                //  2. A guard added by addToQueue / playNext to absorb the spurious STATE_ENDED
                //     callback that ExoPlayer emits when a new item is added to a finished queue.
                //     In this case currentSongPosition was NOT updated yet, so we must sync it now
                //     so the UI correctly shows the newly-playing song.
                if (currentSongPosition != position) {
                    currentSongPosition = position
                }
            } else {
                // Natural ExoPlayer advance (end of track, auto-next, gapless, etc.).
                // Honor the always-skip flag only here, in the auto-queue path.
                val song = songs[position]
                if (song.isAlwaysSkip) {
                    val nextPos = findNextNonSkippedPosition(position)
                    if (nextPos != null) {
                        mediaController?.seekTo(nextPos, 0L)
                        return
                    }
                    // Every song is marked always-skip → play anyway to avoid an infinite loop.
                }
                if (currentSongPosition != position) {
                    currentSongPosition = position
                    scope.launch { _songPositionFlow.emit(position) }
                }
            }
        } else {
            Log.w(
                    TAG,
                    "notifyCurrentPosition: Invalid song position: $position. Must be between 0 and ${songs.size - 1}."
            )
        }
    }

    /**
     * Returns the index of the next song in the queue that does NOT have [Audio.isAlwaysSkip] set,
     * starting from the position after [from]. Returns null when every song in the queue is
     * marked as always-skip (caller should fall back to normal behavior).
     */
    private fun findNextNonSkippedPosition(from: Int): Int? {
        if (songs.isEmpty()) return null
        if (songs.all { it.isAlwaysSkip }) return null
        var pos = (from + 1) % songs.size
        var attempts = 0
        while (attempts < songs.size) {
            if (!songs[pos].isAlwaysSkip) return pos
            pos = (pos + 1) % songs.size
            attempts++
        }
        return null
    }

    /**
     * Re-emits the current position so that all [MediaFragment] observers receive an updated
     * [onAudio] callback. Call this after mutating an [Audio] object in the queue in-place
     * (e.g. after toggling [Audio.isFavorite]).
     */
    fun notifyCurrentSongUpdated() {
        scope.launch { _songPositionFlow.emit(currentSongPosition) }
    }

    /**
     * Replaces the currently playing [Audio] in the internal list with the provided [audio] and
     * emits the updated list so that observers can update their UI. This is useful for in
     * place updates to the currently playing song (e.g. after toggling [Audio.isFavorite]) without
     * needing to trigger a full queue refresh or position change. The [audio] must have the same ID
     * as the currently playing song; otherwise, this function will log a warning and do nothing
     * to avoid accidentally replacing the wrong item.
     */
    fun replaceAndNotifyCurrentAudio(audio: Audio) {
        if (audio.id != getCurrentSongId()) {
            Log.w(
                    TAG, "replaceCurrentAudio: Audio ID ${audio.id} does not " +
                    "match currently playing song ID ${getCurrentSongId()}. Cannot replace."
            )
            return
        }

        if (currentSongPosition in songs.indices) {
            val newList = songs.toMutableList()
            newList[currentSongPosition] = audio
            songs = newList
            scope.launch { _songListFlow.emit(songs) }
        } else {
            Log.w(
                    TAG,
                    "replaceCurrentAudio: Invalid current song position: $currentSongPosition. Cannot replace audio."
            )
        }
    }

    // Keep track of the animator so we can cancel it if the opposite action is triggered
    private var volumeAnimator: ValueAnimator? = null

    fun duck(durationMs: Long = 1000L) {
        fadeVolume(targetVolume = 0.2f, durationMs = durationMs)
    }

    fun unduck(durationMs: Long = 500L) {
        fadeVolume(targetVolume = 1.0f, durationMs = durationMs)
    }

    private fun fadeVolume(targetVolume: Float, durationMs: Long) {
        // Cancel any ongoing fade so they don't fight each other
        volumeAnimator?.cancel()

        // Assume current volume is 1.0f if we can't read it, though
        // ideally, your mediaController has a getter for the current volume.
        val currentVolume = mediaController?.volume ?: 1.0f

        volumeAnimator = ValueAnimator.ofFloat(currentVolume, targetVolume).apply {
            duration = durationMs
            interpolator = LinearOutSlowInInterpolator()
            addUpdateListener { animation ->
                mediaController?.volume = animation.animatedValue as Float
            }
            start()
        }
    }

    fun registerListener(listener: MediaStateListener) {
        listeners.add(listener)
    }

    fun unregisterListener(listener: MediaStateListener) {
        listeners.remove(listener)
    }
}