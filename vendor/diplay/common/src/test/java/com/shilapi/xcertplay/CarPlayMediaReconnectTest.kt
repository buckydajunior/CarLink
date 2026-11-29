package com.shilapi.xcertplay

import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Replugging a paused iPhone must not depend on another music AudioTrack starting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 27, 33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayMediaReconnectTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<CarPlayController>()

    @Before fun enableFocus() {
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, false)
    }

    @After fun cleanup() {
        controllers.forEach(CarPlayMediaKeys::detach)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun usbHandshakeDoesNotClaimKeysOrAudioFocus() {
        attach()
        idle()
        assertNull(currentSession())
        assertNoFocusRequest()
    }

    @Test fun pausedReconnectRegistersKeysForReplacementWithoutTakingAudioFocus() {
        val (first, firstSource) = attach()
        CarPlayMediaKeys.onSessionActive(first)
        CarPlayMediaKeys.onMediaAudioChanged(firstSource, true)
        idle()
        val oldSession = currentSession()!!
        CarPlayMediaKeys.detach(first)

        val (second, _) = attach()
        CarPlayMediaKeys.onSessionActive(second)
        idle()
        val session = currentSession()!!
        assertFalse(oldSession.isActive)
        assertNotSame(oldSession, session)
        assertTrue(session.isActive)
        assertEquals(PlaybackState.STATE_PAUSED, playbackState(session).state)
        assertNoFocusRequest()

        val callback = registeredCallback(session)
        callback.onSkipToNext()
        callback.onSkipToPrevious()
        idle()
        verify(second).sendMediaButton(CarPlayMediaButton.NEXT)
        verify(second).sendMediaButton(CarPlayMediaButton.PREVIOUS)
        verify(first, never()).sendMediaButton(anyInt())
    }

    @Test fun delayedOldAudioStartCannotTakeFocusForPausedReplacement() {
        val (first, oldSource) = attach()
        CarPlayMediaKeys.onMediaAudioChanged(oldSource, true) // Still queued on the main handler.
        CarPlayMediaKeys.detach(first)
        val (second, _) = attach()
        CarPlayMediaKeys.onSessionActive(second)
        idle()
        assertEquals(PlaybackState.STATE_PAUSED, playbackState(currentSession()!!).state)
        assertNoFocusRequest()
    }

    @Test fun oldSinkClosingAfterReplacementStartsCannotPauseItsPlaybackState() {
        val (_, oldSource) = attach()
        val (second, currentSource) = attach()
        CarPlayMediaKeys.onSessionActive(second)
        CarPlayMediaKeys.onMediaAudioChanged(currentSource, true)
        idle()
        val session = currentSession()!!
        CarPlayMediaKeys.onMediaAudioChanged(oldSource, false) // A late close from the previous sink.
        idle()
        assertSame(session, currentSession())
        assertEquals(PlaybackState.STATE_PLAYING, playbackState(session).state)
    }

    @Test fun musicStartingAfterPausedConnectionRequestsFocusWithoutReplacingKeySession() {
        val (controller, source) = attach()
        CarPlayMediaKeys.onSessionActive(controller)
        idle()
        val session = currentSession()!!
        assertNoFocusRequest()
        CarPlayMediaKeys.onMediaAudioChanged(source, true)
        idle()
        assertSame(session, currentSession())
        assertNotNull(ReflectionHelpers.getField<Any?>(CarPlayMediaKeys, "focusRequest"))
        assertEquals(PlaybackState.STATE_PLAYING, playbackState(session).state)
    }

    @Test fun staleSessionActiveCannotRegisterKeysDuringReplacementHandshake() {
        val (first, _) = attach()
        CarPlayMediaKeys.onSessionActive(first)
        attach()
        idle()
        assertNull(currentSession())
        assertNoFocusRequest()
    }

    private fun attach(): Pair<CarPlayController, CarPlayMediaKeys.AudioSource> {
        val controller = mock(CarPlayController::class.java).also(controllers::add)
        `when`(controller.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
        val source = CarPlayMediaKeys.AudioSource()
        CarPlayMediaKeys.attach(app, controller, source)
        return controller to source
    }

    // Robolectric does not connect MediaSession's binder to its MediaController shadow.
    // Inspect Android's retained state and invoke the callback registered on the actual session.
    private fun playbackState(session: MediaSession): PlaybackState =
        ReflectionHelpers.getField(session, "mPlaybackState")
    private fun registeredCallback(session: MediaSession): MediaSession.Callback {
        val handler = ReflectionHelpers.getField<Any>(session, "mCallback")
        return ReflectionHelpers.getField(handler, "mCallback")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun currentSession(): MediaSession? = ReflectionHelpers.getField(CarPlayMediaKeys, "session")
    private fun assertNoFocusRequest() {
        assertNull(ReflectionHelpers.getField<Any?>(CarPlayMediaKeys, "focusRequest"))
        assertNull(ReflectionHelpers.getField<Any?>(CarPlayMediaKeys, "focusOwner"))
    }
}
