package com.shilapi.xcertplay

import android.media.AudioManager
import android.media.session.MediaSession
import android.os.Looper
import android.view.Surface
import com.shilapi.xcertplay.compat.AudioFocusRequestCompat
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28, 33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayMediaFocusForwardingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<CarPlayController>()
    private val sinks = mutableListOf<AndroidMediaSink>()
    private val observers = mutableListOf<Job>()

    @Before fun enableFocusAndGrantRequests() {
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, false)
        shadowOf(app.getSystemService(AudioManager::class.java))
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    @After fun cleanup() {
        observers.forEach { it.cancel() }
        controllers.forEach(CarPlayMediaKeys::detach)
        sinks.forEach(AndroidMediaSink::close)
        CarPlayBackgroundSession.clear()
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun currentMediaKeyFocusReachesMatchingSinkOutsideOwnerLocks() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        doAnswer {
            assertFalse(Thread.holdsLock(CarPlayMediaKeys))
            assertFalse(Thread.holdsLock(CarPlayBackgroundSession))
            it.callRealMethod()
        }.`when`(sink).onMediaAudioFocusChanged(anyInt())
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun oldControllerAndOldRequestCallbacksCannotAffectReplacementSink() {
        val firstController = mock(CarPlayController::class.java).also(controllers::add)
        val firstSink = spy(AndroidMediaSink()).also(sinks::add)
        val oldListener = start(firstController, firstSink)
        val secondController = mock(CarPlayController::class.java).also(controllers::add)
        val secondSink = spy(AndroidMediaSink()).also(sinks::add)
        val currentListener = start(secondController, secondSink)
        oldListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(firstSink, never()).onMediaAudioFocusChanged(anyInt())
        verify(secondSink, never()).onMediaAudioFocusChanged(anyInt())
        currentListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(secondSink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        CarPlayMediaKeys.detach(secondController)
        val replacement = start(secondController, secondSink)
        clearInvocations(secondSink)
        currentListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(secondSink, never()).onMediaAudioFocusChanged(anyInt())
        replacement.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(secondSink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun backgroundSessionMismatchIsNotForwarded() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        CarPlayBackgroundSession.clear()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(sink, never()).onMediaAudioFocusChanged(anyInt())
    }

    @Test fun immediateStartGrantIsForwardedWithoutWaitingForPlatformGainCallback() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        start(controller, sink, clearInitialGrant = false)
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun immediateRegrantRestoresFocusButRejectedRequestDoesNot() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        clearInvocations(sink)
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun explicitIphonePlaybackResumeRetriesFocusAfterUnreturnedTransientCallLoss() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        clearInvocations(sink)
        // Some Android car firmwares never send AUDIOFOCUS_GAIN after a Bluetooth call.
        // The iPhone's *new* playing event is an appropriate point to retry focus.
        CarPlayMediaKeys::class.java.getDeclaredMethod("onIphonePlaying",
            CarPlayController::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(CarPlayMediaKeys, controller, true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun refusedResumedPlaybackFocusDoesNotUnmuteUntilAndroidGrantsIt() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        clearInvocations(sink)
        CarPlayMediaKeys::class.java.getDeclaredMethod("onIphonePlaying",
            CarPlayController::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(CarPlayMediaKeys, controller, true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        // A later platform gain still restores audio; a rejected retry must not fake one.
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun transientFocusLossDoesNotRetryUntilIphoneActuallyResumesPlaying() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        clearInvocations(sink)
        CarPlayMediaKeys.onMediaAudioChanged(true) // AudioTrack is still present during the call.
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        // Android's own return notification remains sufficient without a new play event.
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        clearInvocations(sink)
        CarPlayMediaKeys::class.java.getDeclaredMethod("onIphonePlaying",
            CarPlayController::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(CarPlayMediaKeys, controller, true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun queuedRealLossInvalidatesEarlierImmediateGrantBeforeItCanRestoreAudio() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        clearInvocations(sink)
        // Deliver a real loss ahead of the synthetic grant by processing it while the successful
        // request dispatch is still pending on the main handler.
        CarPlayMediaKeys::class.java.getDeclaredMethod("regainFocusLocked").apply { isAccessible = true }
            .let { method -> synchronized(CarPlayMediaKeys) { method.invoke(CarPlayMediaKeys) } }
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun queuedImmediateGrantCannotRestoreAReleasedRequest() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        clearInvocations(sink)
        CarPlayMediaKeys::class.java.getDeclaredMethod("regainFocusLocked").apply { isAccessible = true }
            .let { method -> synchronized(CarPlayMediaKeys) { method.invoke(CarPlayMediaKeys) } }
        CarPlayMediaKeys.detach(controller)
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun musicSourceQueriesDoNotCreateAMediaSessionOrRequestFocus() {
        assertNull(CarPlayHostIntegration.musicSourceToken())
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(Any()))
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying(title = "Track", playing = true))
        CarPlayMediaKeys.attach(app, controller)
        shadowOf(Looper.getMainLooper()).idle()
        repeat(3) {
            assertNull(CarPlayHostIntegration.musicSourceToken())
            assertFalse(CarPlayHostIntegration.isCurrentMusicSource(Any()))
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ReflectionHelpers.getField<MediaSession?>(CarPlayMediaKeys, "session"))
        assertNull(ReflectionHelpers.getField<AudioFocusRequestCompat?>(CarPlayMediaKeys, "focusRequest"))
        assertFalse(ReflectionHelpers.getField(CarPlayMediaKeys, "focusHeld"))
    }

    @Test fun confirmedPlayingFocusedMusicReturnsOnlyItsExistingSessionIdentity() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        start(controller, sink)
        publishNowPlaying(controller, CarPlayNowPlaying(title = "Track", elapsedMillis = 1_000, playing = true))
        val session = ReflectionHelpers.getField<MediaSession>(CarPlayMediaKeys, "session")
        val request = ReflectionHelpers.getField<AudioFocusRequestCompat>(CarPlayMediaKeys, "focusRequest")
        repeat(3) {
            assertSame(session, CarPlayHostIntegration.musicSourceToken())
            assertTrue(CarPlayHostIntegration.isCurrentMusicSource(session))
            assertFalse(CarPlayHostIntegration.isCurrentMusicSource(Any()))
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(session, ReflectionHelpers.getField(CarPlayMediaKeys, "session"))
        assertSame(request, ReflectionHelpers.getField(CarPlayMediaKeys, "focusRequest"))
        verify(sink, never()).onMediaAudioFocusChanged(anyInt())
    }

    @Test fun pausedStoppedClosedAndInactiveMusicCannotAuthorizeASourceRequest() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        start(controller, sink)
        val playing = CarPlayNowPlaying(title = "Track", elapsedMillis = 1_000, playing = true)
        publishNowPlaying(controller, playing)
        val token = CarPlayHostIntegration.musicSourceToken()!!
        publishNowPlaying(controller, playing.copy(playing = false))
        assertNull(CarPlayHostIntegration.musicSourceToken())
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(token))
        publishNowPlaying(controller, playing)
        assertSame(token, CarPlayHostIntegration.musicSourceToken())
        CarPlayMediaKeys.onMediaAudioChanged(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(CarPlayHostIntegration.musicSourceToken())
        CarPlayMediaKeys.onMediaAudioChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(token, CarPlayHostIntegration.musicSourceToken())
        `when`(controller.isClosed()).thenReturn(true)
        assertNull(CarPlayHostIntegration.musicSourceToken())
        `when`(controller.isClosed()).thenReturn(false)
        assertSame(token, CarPlayHostIntegration.musicSourceToken())
        (token as MediaSession).isActive = false
        assertNull(CarPlayHostIntegration.musicSourceToken())
    }

    @Test fun unknownOrPausedPlaybackWithoutMetadataCannotUseRendererPresenceAsProofOfMusic() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        start(controller, spy(AndroidMediaSink()).also(sinks::add))
        // The stream/AudioTrack exists, but no iPhone playing state has been received.
        assertTrue(ReflectionHelpers.getField(CarPlayMediaKeys, "mediaAudioActive"))
        assertTrue(ReflectionHelpers.getField(CarPlayMediaKeys, "focusHeld"))
        assertNull(CarPlayHostIntegration.musicSourceToken())
        publishNowPlaying(controller, CarPlayNowPlaying(playing = true))
        val token = CarPlayHostIntegration.musicSourceToken()!!
        publishNowPlaying(controller, CarPlayNowPlaying(playing = false))
        assertNull(CarPlayHostIntegration.musicSourceToken())
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(token))
    }

    @Test fun transientAndPermanentFocusLossRejectTokenWithoutQueryReclaimingFocus() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        publishNowPlaying(controller, CarPlayNowPlaying(title = "Track", playing = true))
        val token = CarPlayHostIntegration.musicSourceToken()!!
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        clearInvocations(sink)
        repeat(3) {
            assertNull(CarPlayHostIntegration.musicSourceToken())
            assertFalse(CarPlayHostIntegration.isCurrentMusicSource(token))
        }
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertSame(token, CarPlayHostIntegration.musicSourceToken())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        clearInvocations(sink)
        assertNull(CarPlayHostIntegration.musicSourceToken())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(token))
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Test fun refusedOrDisabledFocusCannotAuthorizeEvenAnActivePlayingMediaSession() {
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        for (disabled in listOf(false, true)) {
            AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, disabled)
            audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            val controller = mock(CarPlayController::class.java).also(controllers::add)
            `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying(title = "Track", playing = true))
            CarPlayMediaKeys.attach(app, controller)
            CarPlayMediaKeys.onMediaAudioChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            val session = ReflectionHelpers.getField<MediaSession>(CarPlayMediaKeys, "session")
            assertTrue(session.isActive)
            assertNull(CarPlayHostIntegration.musicSourceToken())
            assertFalse(CarPlayHostIntegration.isCurrentMusicSource(session))
            assertFalse(ReflectionHelpers.getField(CarPlayMediaKeys, "focusHeld"))
            CarPlayMediaKeys.detach(controller)
        }
    }

    @Test fun replacedOrDetachedControllerCannotKeepAnOldMusicSourceTokenCurrent() {
        val first = mock(CarPlayController::class.java).also(controllers::add)
        start(first, spy(AndroidMediaSink()).also(sinks::add))
        publishNowPlaying(first, CarPlayNowPlaying(title = "First", playing = true))
        val firstToken = CarPlayHostIntegration.musicSourceToken()!!
        val second = mock(CarPlayController::class.java).also(controllers::add)
        start(second, spy(AndroidMediaSink()).also(sinks::add))
        publishNowPlaying(second, CarPlayNowPlaying(title = "Second", playing = true))
        val secondToken = CarPlayHostIntegration.musicSourceToken()!!
        assertNotSame(firstToken, secondToken)
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(firstToken))
        assertTrue(CarPlayHostIntegration.isCurrentMusicSource(secondToken))
        CarPlayMediaKeys.detach(first)
        assertTrue(CarPlayHostIntegration.isCurrentMusicSource(secondToken))
        CarPlayMediaKeys.detach(second)
        assertNull(CarPlayHostIntegration.musicSourceToken())
        assertFalse(CarPlayHostIntegration.isCurrentMusicSource(secondToken))
    }

    @Test fun observingMusicSourceDoesNotCreateAMediaSessionOrRequestFocus() {
        val events = observeMusicSources()
        assertEquals(listOf<Any?>(null), events)
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying(title = "Track", playing = true))
        CarPlayMediaKeys.attach(app, controller)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<Any?>(null), events)
        assertNull(ReflectionHelpers.getField<MediaSession?>(CarPlayMediaKeys, "session"))
        assertNull(ReflectionHelpers.getField<AudioFocusRequestCompat?>(CarPlayMediaKeys, "focusRequest"))
        assertFalse(ReflectionHelpers.getField(CarPlayMediaKeys, "focusHeld"))
    }

    @Test fun musicSourceObservationFollowsPlaybackFocusAndDetachOutsideOwnerLocks() {
        val events = observeMusicSources()
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        val listener = start(controller, sink)
        assertEquals(listOf<Any?>(null), events) // Active renderer without confirmed music is insufficient.
        val playing = CarPlayNowPlaying(title = "Track", elapsedMillis = 1_000, playing = true)
        publishNowPlaying(controller, playing)
        val token = CarPlayHostIntegration.musicSourceToken()!!
        assertSame(token, events.last())
        publishNowPlaying(controller, playing.copy(playing = false))
        assertNull(events.last())
        publishNowPlaying(controller, playing)
        assertSame(token, events.last())
        CarPlayMediaKeys.onMediaAudioChanged(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(events.last())
        CarPlayMediaKeys.onMediaAudioChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(token, events.last())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(events.last())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(token, events.last())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(events.last())
        clearInvocations(sink)
        repeat(3) { CarPlayHostIntegration.musicSourceChanges() }
        shadowOf(Looper.getMainLooper()).idle()
        verify(sink, never()).onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(token, events.last())
        CarPlayMediaKeys.detach(controller)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(events.last())
        assertNull(ReflectionHelpers.getField<MediaSession?>(CarPlayMediaKeys, "session"))
    }

    @Test fun alreadyPlayingMusicIsReplayedToNewObserversWithoutFocusOrSessionChanges() {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        val sink = spy(AndroidMediaSink()).also(sinks::add)
        start(controller, sink)
        publishNowPlaying(controller, CarPlayNowPlaying(title = "Track", playing = true))
        val token = CarPlayHostIntegration.musicSourceToken()!!
        val request = ReflectionHelpers.getField<AudioFocusRequestCompat>(CarPlayMediaKeys, "focusRequest")
        val signal = CarPlayHostIntegration.musicSourceChanges()
        val events = observeMusicSources()
        assertEquals(listOf(token), events)
        repeat(3) { assertSame(signal, CarPlayHostIntegration.musicSourceChanges()) }
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(token, ReflectionHelpers.getField(CarPlayMediaKeys, "session"))
        assertSame(request, ReflectionHelpers.getField(CarPlayMediaKeys, "focusRequest"))
        verify(sink, never()).onMediaAudioFocusChanged(anyInt())
    }

    @Test fun repeatedElapsedMetadataDoesNotReemitTheSameMusicSource() {
        val events = observeMusicSources()
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        start(controller, spy(AndroidMediaSink()).also(sinks::add))
        val playing = CarPlayNowPlaying(title = "Track", elapsedMillis = 1_000, playing = true)
        publishNowPlaying(controller, playing)
        val token = CarPlayHostIntegration.musicSourceToken()!!
        repeat(5) { publishNowPlaying(controller, playing.copy(elapsedMillis = 2_000L + it)) }
        assertEquals(listOf(null, token), events)
    }

    @Test fun queuedEligibleSourceCannotBePublishedAfterControllerReplacement() {
        val events = observeMusicSources()
        val first = mock(CarPlayController::class.java).also(controllers::add)
        start(first, spy(AndroidMediaSink()).also(sinks::add))
        `when`(first.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying(title = "First", playing = true))
        queueNowPlaying(first)
        shadowOf(Looper.getMainLooper()).runOneTask() // Metadata processed; signal publication is still queued.
        val firstToken = CarPlayHostIntegration.musicSourceToken()!!
        assertEquals(listOf<Any?>(null), events)
        CarPlayMediaKeys.detach(first)
        val second = mock(CarPlayController::class.java).also(controllers::add)
        start(second, spy(AndroidMediaSink()).also(sinks::add))
        publishNowPlaying(second, CarPlayNowPlaying(title = "Second", playing = true))
        val secondToken = CarPlayHostIntegration.musicSourceToken()!!
        assertNotSame(firstToken, secondToken)
        assertEquals(listOf(null, secondToken), events)
    }

    @Test fun controllerClosingBeforeQueuedPublicationCannotAdvertiseAnEligibleSource() {
        val events = observeMusicSources()
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        start(controller, spy(AndroidMediaSink()).also(sinks::add))
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying(title = "Track", playing = true))
        queueNowPlaying(controller)
        shadowOf(Looper.getMainLooper()).runOneTask()
        assertNotNull(CarPlayHostIntegration.musicSourceToken())
        `when`(controller.isClosed()).thenReturn(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<Any?>(null), events)
        assertNull(CarPlayHostIntegration.musicSourceChanges().value)
    }

    private fun observeMusicSources(): MutableList<Any?> {
        val events = mutableListOf<Any?>()
        val parent = Job().also(observers::add)
        CoroutineScope(parent + Dispatchers.Unconfined).launch {
            CarPlayHostIntegration.musicSourceChanges().collect { token ->
                assertFalse(Thread.holdsLock(CarPlayMediaKeys))
                assertFalse(Thread.holdsLock(CarPlayBackgroundSession))
                events += token
            }
        }
        return events
    }

    private fun queueNowPlaying(controller: CarPlayController) {
        CarPlayMediaKeys::class.java.getDeclaredMethod("onNowPlayingChanged", CarPlayController::class.java)
            .apply { isAccessible = true }.invoke(CarPlayMediaKeys, controller)
    }

    private fun publishNowPlaying(controller: CarPlayController, value: CarPlayNowPlaying) {
        `when`(controller.nowPlayingSnapshot()).thenReturn(value)
        queueNowPlaying(controller)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun start(controller: CarPlayController, sink: AndroidMediaSink,
        clearInitialGrant: Boolean = true): AudioManager.OnAudioFocusChangeListener {
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
        CarPlayBackgroundSession.store(controller, sink, 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) {}
        CarPlayMediaKeys.attach(app, controller)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        if (clearInitialGrant) clearInvocations(sink)
        val request = ReflectionHelpers.getField<AudioFocusRequestCompat>(CarPlayMediaKeys, "focusRequest")
        return ReflectionHelpers.getField(request, "listener")
    }
}
