package com.shilapi.xcertplay

import android.view.KeyEvent
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A media key that reaches DiPlay's media session is in the diagnostic report, not only in logcat (#610). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 28, 33], manifest = Config.NONE)
class MediaKeyReportTest {
    private val zone = TimeZone.getDefault()

    @Before fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        WheelKeyLog.reset()
    }

    @After fun tearDown() {
        TimeZone.setDefault(zone)
        WheelKeyLog.reset()
    }

    @Test fun aMediaKeyWithoutASessionIsReportedAsNotSent() {
        CarPlayMediaKeys.onExternalMediaKey(CarPlayMediaButton.NEXT)
        val report = WheelKeyLog.report(bound = false)
        assertTrue(report.toString(), report.any {
            it.startsWith("Wheel keys: ") && it.endsWith("media key geely-wheel -> CarPlay ${CarPlayMediaButton.NEXT} sent=false")
        })
    }

    @Test fun hostReportIncludesExistingFocusAndMediaKeyEvidence() {
        WheelKeyLog.note("media keys active focusDisabled=false focusGranted=true")
        WheelKeyLog.note("media keys audio focus change=-1")
        CarPlayMediaKeys.onExternalMediaKey(CarPlayMediaButton.NEXT)

        val report = CarPlayHostIntegration.mediaKeyReport()
        assertTrue(report.toString(), report.any { it.contains("focusGranted=true") })
        assertTrue(report.toString(), report.any { it.contains("audio focus change=-1") })
        assertTrue(report.toString(), report.any {
            it.endsWith("media key geely-wheel -> CarPlay ${CarPlayMediaButton.NEXT} sent=false")
        })
    }

    @Test fun hostReportKeepsTheExistingBoundAndPrivacyRules() {
        repeat(WheelKeyLog.ENTRIES * 2) { WheelKeyLog.note("diagnostic $it") }
        WheelKeyLog.press(KeyEvent.KEYCODE_A, 30, 7, false, null, text = true)
        WheelKeyLog.note("phoneName=PRIVATE_PHONE password=PRIVATE_SECRET")
        WheelKeyLog.note("media key peer AA:BB:01:23:45:67 at 192.0.2.5")

        val report = CarPlayHostIntegration.mediaKeyReport()
        val text = report.joinToString("\n")
        assertTrue(report.toString(), report.size <= WheelKeyLog.ENTRIES + 1)
        assertTrue(text, text.contains("textKeysNotListed=1"))
        assertTrue(text, text.contains("diagnostic ${WheelKeyLog.ENTRIES * 2 - 1}"))
        assertTrue(text, text.contains("peer [address] at [ip]"))
        assertFalse(text.contains("  diagnostic 0\n"))
        assertFalse(text.contains("PRIVATE_PHONE"))
        assertFalse(text.contains("PRIVATE_SECRET"))
        assertFalse(text.contains("AA:BB:01:23:45:67"))
        assertFalse(text.contains("192.0.2.5"))
        assertFalse(text.contains("key ${KeyEvent.KEYCODE_A}/30"))
    }
}
