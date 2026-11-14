package com.lastwave.app.data.download

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.MiscSettings
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.playlist.TrackLikeController
import com.lastwave.app.playback.MediaType
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.MusicPlayerState
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.QualitySwitch
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSaveLikedManagerTest {

    private lateinit var testScheduler: TestCoroutineScheduler
    private lateinit var mainDispatcher: kotlinx.coroutines.test.TestDispatcher

    private val playerState = MutableStateFlow(MusicPlayerState())
    private val likedTrackKeys = MutableStateFlow<Set<String>>(emptySet())
    private val settingsFlow = MutableStateFlow(MiscSettings(autoSaveLikedOnPlay = false))

    private val musicPlayer = mockk<MusicPlayer>()
    private val trackLikeController = mockk<TrackLikeController>()
    private val trackDownloadManager = mockk<TrackDownloadManager>()
    private val settingsPreferences = mockk<SettingsPreferences>()

    @Before
    fun setUp() {
        testScheduler = TestCoroutineScheduler()
        mainDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)

        every { musicPlayer.stateWithoutProgress } returns playerState
        every { trackLikeController.likedTrackKeys } returns likedTrackKeys
        every { trackLikeController.isLiked(any(), any()) } answers {
            val track = firstArg<PlayableTrack>()
            val keys = secondArg<Set<String>>()
            likeKeyFor(track) in keys
        }
        every { settingsPreferences.settings } returns settingsFlow
        every { trackDownloadManager.isDownloading(any(), any()) } returns false
        coEvery { trackDownloadManager.isTrackDownloaded(any(), any()) } returns false
        every {
            trackDownloadManager.downloadTrack(
                title = any(),
                artist = any(),
                album = any(),
                artworkUrl = any(),
                year = any(),
                videoId = any(),
                durationMs = any(),
                qualityOverride = any(),
            )
        } just runs
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    @Test
    fun disabledSetting_doesNotDownloadLikedPlayingTrack() = runTest(mainDispatcher) {
        val track = song(id = "vid1")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = false)
        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun enabledSetting_unlikedTrack_doesNotDownload() = runTest(mainDispatcher) {
        val track = song(id = "vid1")
        likedTrackKeys.value = emptySet()
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_MP3_320)

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun enabledSetting_likedTrack_waitsSettleDelayThenDownloadsWithMetadata() = runTest(mainDispatcher) {
        val track = song(
            id = "dQw4w9WgXcQ",
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            artworkUrl = "https://example.test/art.jpg",
            durationMs = null,
        )
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(
            track = track,
            qualityTier = LosslessMusicApi.QUALITY_HI_RES_96,
            durationMs = 243_000L,
        )

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS - 1L)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        advanceTimeBy(1L)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = "Midnight City",
                artist = "M83",
                album = "Hurry Up, We're Dreaming",
                artworkUrl = "https://example.test/art.jpg",
                year = null,
                videoId = "dQw4w9WgXcQ",
                durationMs = 243_000L,
                qualityOverride = LosslessMusicApi.QUALITY_HI_RES_96,
            )
        }
    }

    @Test
    fun enabledSetting_likedTrack_downloadsAtEachPlayingQualityTier() {
        val tiers = listOf(
            LosslessMusicApi.QUALITY_YOUTUBE,
            LosslessMusicApi.QUALITY_DATA_SAVER,
            LosslessMusicApi.QUALITY_MP3_320,
            LosslessMusicApi.QUALITY_CD_LOSSLESS,
            LosslessMusicApi.QUALITY_HI_RES_96,
            LosslessMusicApi.QUALITY_MAX_HI_RES,
            LosslessMusicApi.QUALITY_DOLBY_ATMOS,
        )

        tiers.forEachIndexed { idx, expectedQuality ->
            val scheduler = TestCoroutineScheduler()
            val dispatcher = UnconfinedTestDispatcher(scheduler)
            Dispatchers.setMain(dispatcher)
            try {
                runTest(dispatcher) {
                    val track = song(id = "vidTier$idx", title = "Song $idx")
                    likedTrackKeys.value = setOf(likeKeyFor(track))
                    settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
                    playerState.value = playingState(track, currentIndex = idx, qualityTier = expectedQuality)

                    createManager(backgroundScope).start()
                    advanceTimeBy(SETTLE_DELAY_MS)
                    runCurrent()

                    verify(timeout = 2_000, exactly = 1) {
                        trackDownloadManager.downloadTrack(
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            artworkUrl = track.artworkUrl,
                            year = null,
                            videoId = track.videoId,
                            durationMs = track.durationMs,
                            qualityOverride = expectedQuality,
                        )
                    }
                }
            } finally {
                Dispatchers.setMain(mainDispatcher)
            }
        }
    }

    @Test
    fun enabledSetting_likedTrack_downloadsViaFallbackMetadataInResolvePlayingDownloadQuality() {
        data class MetadataCase(
            val label: String,
            val expectedQuality: Int,
            val stateTransform: (MusicPlayerState) -> MusicPlayerState,
        )

        val cases = listOf(
            MetadataCase("youtube_aac", LosslessMusicApi.QUALITY_YOUTUBE) {
                it.copy(audioCodec = "AAC", bitrateKbps = 128)
            },
            MetadataCase("youtube_opus_high", LosslessMusicApi.QUALITY_YOUTUBE) {
                it.copy(audioCodec = "OPUS", bitrateKbps = 160)
            },
            MetadataCase("data_saver_opus", LosslessMusicApi.QUALITY_DATA_SAVER) {
                it.copy(audioCodec = "OPUS", bitrateKbps = 64)
            },
            MetadataCase("data_saver_bitrate", LosslessMusicApi.QUALITY_DATA_SAVER) {
                it.copy(audioCodec = "AAC", bitrateKbps = 96)
            },
            MetadataCase("mp3_320_codec", LosslessMusicApi.QUALITY_MP3_320) {
                it.copy(audioCodec = "MP3", bitrateKbps = 256)
            },
            MetadataCase("mp3_320_bitrate", LosslessMusicApi.QUALITY_MP3_320) {
                it.copy(audioCodec = "AAC", bitrateKbps = 320)
            },
            MetadataCase("cd_lossless", LosslessMusicApi.QUALITY_CD_LOSSLESS) {
                it.copy(isLossless = true, audioCodec = "FLAC", bitDepth = 16, samplingRateKHz = 44.1)
            },
            MetadataCase("hi_res_96_depth", LosslessMusicApi.QUALITY_HI_RES_96) {
                it.copy(isLossless = true, audioCodec = "FLAC", bitDepth = 24, samplingRateKHz = 48.0)
            },
            MetadataCase("hi_res_96_rate", LosslessMusicApi.QUALITY_HI_RES_96) {
                it.copy(isLossless = false, audioCodec = "FLAC", bitDepth = 16, samplingRateKHz = 96.0)
            },
            MetadataCase("max_hi_res", LosslessMusicApi.QUALITY_MAX_HI_RES) {
                it.copy(isLossless = true, audioCodec = "FLAC", bitDepth = 24, samplingRateKHz = 192.0)
            },
            MetadataCase("dolby_atmos", LosslessMusicApi.QUALITY_DOLBY_ATMOS) {
                it.copy(audioCodec = "EAC3-JOC", bitrateKbps = 768)
            },
        )

        cases.forEachIndexed { idx, case ->
            val track = song(id = "meta$idx", title = "Meta ${case.label}")
            val baseState = playingState(track, currentIndex = idx, qualityTier = null)
            val state = case.stateTransform(baseState)
            assertThat(AutoSaveLikedManager.resolvePlayingDownloadQuality(state))
                .isEqualTo(case.expectedQuality)

            val scheduler = TestCoroutineScheduler()
            val dispatcher = UnconfinedTestDispatcher(scheduler)
            Dispatchers.setMain(dispatcher)
            try {
                runTest(dispatcher) {
                    likedTrackKeys.value = setOf(likeKeyFor(track))
                    settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
                    playerState.value = state

                    createManager(backgroundScope).start()
                    advanceTimeBy(SETTLE_DELAY_MS)
                    runCurrent()

                    verify(timeout = 2_000, exactly = 1) {
                        trackDownloadManager.downloadTrack(
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            artworkUrl = track.artworkUrl,
                            year = null,
                            videoId = track.videoId,
                            durationMs = track.durationMs,
                            qualityOverride = case.expectedQuality,
                        )
                    }
                }
            } finally {
                Dispatchers.setMain(mainDispatcher)
            }
        }
    }

    @Test
    fun resolvePlayingDownloadQuality_handlesUnknownAndInvalidTier() {
        val unknown = MusicPlayerState(current = song(), isPlaying = true)
        assertThat(AutoSaveLikedManager.resolvePlayingDownloadQuality(unknown)).isNull()

        val invalidTierWithFallback = unknown.copy(
            playingQualityTier = 999,
            isLossless = true,
            bitDepth = 16,
            samplingRateKHz = 44.1,
        )
        assertThat(AutoSaveLikedManager.resolvePlayingDownloadQuality(invalidTierWithFallback))
            .isEqualTo(LosslessMusicApi.QUALITY_CD_LOSSLESS)
    }

    @Test
    fun midSongQualityUpgrade_cancelsPendingLowerQualityAndDownloadsUpgradedQuality() = runTest(mainDispatcher) {
        val track = song(id = "upgradeVid")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_YOUTUBE)

        createManager(backgroundScope).start()
        advanceTimeBy(1_000L)
        runCurrent()

        // Mid-song upgrade starts before settle finishes: cancels lower-quality pending job
        playerState.value = playerState.value.copy(
            qualitySwitch = QualitySwitch(upgrade = true, title = "Hi-Res Lossless"),
        )
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        // Upgrade completes and qualitySwitch clears with higher playingQualityTier
        playerState.value = playerState.value.copy(
            qualitySwitch = null,
            playingQualityTier = LosslessMusicApi.QUALITY_MAX_HI_RES,
        )
        advanceTimeBy(SETTLE_DELAY_MS - 1L)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        advanceTimeBy(1L)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_MAX_HI_RES,
            )
        }
        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(
                title = any(),
                artist = any(),
                album = any(),
                artworkUrl = any(),
                year = any(),
                videoId = any(),
                durationMs = any(),
                qualityOverride = LosslessMusicApi.QUALITY_YOUTUBE,
            )
        }
    }

    @Test
    fun quickSkipBeforeSettleDelay_cancelsPendingAndDoesNotDownloadSkippedSong() = runTest(mainDispatcher) {
        val skipped = song(id = "skipVid", title = "Skipped Song")
        val kept = song(id = "keptVid", title = "Kept Song")
        likedTrackKeys.value = setOf(likeKeyFor(skipped), likeKeyFor(kept))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(skipped, currentIndex = 0, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS - 500L)
        runCurrent()

        // Quick skip to next track before settle window elapses
        playerState.value = playingState(kept, currentIndex = 1, qualityTier = LosslessMusicApi.QUALITY_HI_RES_96)
        advanceTimeBy(500L)
        runCurrent()

        // Skipped track must not download, and kept track still needs its full settle window
        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        advanceTimeBy(SETTLE_DELAY_MS - 500L)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = kept.title,
                artist = kept.artist,
                album = kept.album,
                artworkUrl = kept.artworkUrl,
                year = null,
                videoId = kept.videoId,
                durationMs = kept.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_HI_RES_96,
            )
        }
        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(
                title = skipped.title,
                artist = any(),
                album = any(),
                artworkUrl = any(),
                year = any(),
                videoId = any(),
                durationMs = any(),
                qualityOverride = any(),
            )
        }
    }

    @Test
    fun userLikesPlayingSongMidPlayback_triggersDownloadAtPlayingQuality() = runTest(mainDispatcher) {
        val track = song(id = "midLikeVid")
        likedTrackKeys.value = emptySet()
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_MP3_320)

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        likedTrackKeys.value = setOf(likeKeyFor(track))
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_MP3_320,
            )
        }
    }

    @Test
    fun userEnablesToggleWhileLikedSongIsAlreadyPlaying_triggersDownloadAtPlayingQuality() = runTest(mainDispatcher) {
        val track = song(id = "toggleOnVid")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = false)
        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_CD_LOSSLESS,
            )
        }
    }

    @Test
    fun ineligibleTracks_areSkipped() = runTest(mainDispatcher) {
        val ineligible = listOf(
            song(id = "pod1", title = "Episode 1", mediaType = MediaType.PODCAST_EPISODE),
            song(id = "pod2", title = "Episode 2", showId = "MPSPPL123"),
            song(id = "pod3", title = "Episode 3", artist = "Podcast"),
            song(id = "loc1", title = "Local File", playbackUrl = "/storage/emulated/0/Music/a.flac"),
            song(id = "loc2", title = "Content Uri", playbackUrl = "content://media/external/audio/1"),
            song(id = "loc3", title = "File Uri", playbackUrl = "file:///sdcard/Music/b.mp3"),
            song(id = "blank", title = "   "),
        )
        ineligible.forEach { track ->
            assertThat(AutoSaveLikedManager.isEligibleForAutoSave(track)).isFalse()
        }

        likedTrackKeys.value = ineligible.mapTo(mutableSetOf(), ::likeKeyFor)
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)

        createManager(backgroundScope).start()
        ineligible.forEachIndexed { idx, track ->
            playerState.value = playingState(track, currentIndex = idx, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)
            advanceTimeBy(SETTLE_DELAY_MS * 2)
            runCurrent()
        }

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun alreadyDownloadingOrAlreadyDownloaded_skipsDownload() = runTest(mainDispatcher) {
        val downloadingTrack = song(id = "dlActive", title = "Active Download")
        val downloadedTrack = song(id = "dlDone", title = "Finished Download")
        likedTrackKeys.value = setOf(likeKeyFor(downloadingTrack), likeKeyFor(downloadedTrack))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)

        every { trackDownloadManager.isDownloading(downloadingTrack.title, downloadingTrack.artist) } returns true
        coEvery { trackDownloadManager.isTrackDownloaded(downloadedTrack.title, downloadedTrack.artist) } returns true

        createManager(backgroundScope).start()

        playerState.value = playingState(downloadingTrack, currentIndex = 0, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        playerState.value = playingState(downloadedTrack, currentIndex = 1, qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS)
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()
        awaitPendingSettled(backgroundScope)

        verify(timeout = 2_000, atLeast = 1) {
            trackDownloadManager.isDownloading(downloadingTrack.title, downloadingTrack.artist)
        }
        io.mockk.coVerify(timeout = 2_000, atLeast = 1) {
            trackDownloadManager.isTrackDownloaded(downloadedTrack.title, downloadedTrack.artist)
        }
        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun castingAndPendingQualityUpgrade_waitUntilLocalAndSettled() = runTest(mainDispatcher) {
        val track = song(id = "upgradePendingVid")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)

        createManager(backgroundScope).start()

        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_YOUTUBE)
            .copy(isCasting = true)
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_YOUTUBE)
            .copy(isQualityUpgradePending = true)
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        playerState.value = playingState(track, qualityTier = LosslessMusicApi.QUALITY_MAX_HI_RES)
            .copy(isQualityUpgradePending = false)
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_MAX_HI_RES,
            )
        }
    }

    @Test
    fun pauseAndResumeInSameSession_doesNotDuplicateDownload() = runTest(mainDispatcher) {
        val track = song(id = "sessionVid")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(track, currentIndex = 0, qualityTier = LosslessMusicApi.QUALITY_HI_RES_96)

        val manager = createManager(backgroundScope)
        manager.start()
        manager.start() // idempotent

        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_HI_RES_96,
            )
        }
        awaitPendingSettled(backgroundScope)

        // Pause and resume in the same playback session must not trigger a duplicate download
        playerState.value = playerState.value.copy(isPlaying = false)
        runCurrent()
        playerState.value = playerState.value.copy(isPlaying = true)
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 1) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun bufferingDelaysAutoSaveUntilPlaybackIsReadyAndSettled() = runTest(mainDispatcher) {
        val track = song(id = "bufferVid")
        likedTrackKeys.value = setOf(likeKeyFor(track))
        settingsFlow.value = MiscSettings(autoSaveLikedOnPlay = true)
        playerState.value = playingState(
            track = track,
            qualityTier = LosslessMusicApi.QUALITY_CD_LOSSLESS,
            isBuffering = true,
        )

        createManager(backgroundScope).start()
        advanceTimeBy(SETTLE_DELAY_MS * 2)
        runCurrent()

        verify(exactly = 0) {
            trackDownloadManager.downloadTrack(any(), any(), any(), any(), any(), any(), any(), any())
        }

        playerState.value = playerState.value.copy(isBuffering = false)
        advanceTimeBy(SETTLE_DELAY_MS)
        runCurrent()

        verify(timeout = 2_000, exactly = 1) {
            trackDownloadManager.downloadTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                year = null,
                videoId = track.videoId,
                durationMs = track.durationMs,
                qualityOverride = LosslessMusicApi.QUALITY_CD_LOSSLESS,
            )
        }
    }

    private fun createManager(scope: CoroutineScope) = AutoSaveLikedManager(
        musicPlayer = musicPlayer,
        trackLikeController = trackLikeController,
        trackDownloadManager = trackDownloadManager,
        settingsPreferences = settingsPreferences,
        applicationScope = scope,
        settleDelayMs = SETTLE_DELAY_MS,
    )

    private fun song(
        id: String = "video123456",
        title: String = "Test Song",
        artist: String = "Test Artist",
        album: String? = "Test Album",
        artworkUrl: String? = "https://example.test/cover.png",
        playbackUrl: String? = null,
        durationMs: Long? = 180_000L,
        mediaType: MediaType = MediaType.SONG,
        showId: String? = null,
    ) = PlayableTrack(
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl,
        videoId = id,
        playbackUrl = playbackUrl,
        durationMs = durationMs,
        mediaType = mediaType,
        showId = showId,
    )

    private fun playingState(
        track: PlayableTrack,
        currentIndex: Int = 0,
        qualityTier: Int? = null,
        isPlaying: Boolean = true,
        isBuffering: Boolean = false,
        durationMs: Long = track.durationMs ?: 0L,
    ) = MusicPlayerState(
        current = track,
        currentIndex = currentIndex,
        isPlaying = isPlaying,
        isBuffering = isBuffering,
        durationMs = durationMs,
        playingQualityTier = qualityTier,
    )

    private fun likeKeyFor(track: PlayableTrack): String =
        "${track.artist.lowercase()}|${track.title.lowercase()}|${track.videoId.orEmpty()}"

    private fun awaitPendingSettled(scope: CoroutineScope, timeoutMs: Long = 2_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val activeChildren = scope.coroutineContext[Job]?.children?.count { it.isActive } ?: 0
            if (activeChildren <= 1) return
            Thread.yield()
        }
    }

    private companion object {
        const val SETTLE_DELAY_MS = AutoSaveLikedManager.DEFAULT_SETTLE_DELAY_MS
    }
}
