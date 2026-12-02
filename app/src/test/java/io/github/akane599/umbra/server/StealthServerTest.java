package io.github.akane599.umbra.server;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class StealthServerTest {

    private AtomicLong fakeClock;

    @Before
    public void reset() {
        fakeClock = new AtomicLong(10_000L);
        PanelServer.uptimeClock = fakeClock::get;
        PanelServer.stealthActive = false;
        PanelServer.stealthGhostRun = false;
        PanelServer.stealthSeq = PanelServer.parseStealthPattern("+-+-");
        PanelServer.stealthSeqAlt = PanelServer.invertStealthPattern(PanelServer.stealthSeq);
        PanelServer.stealthSeqPos = 0;
        PanelServer.stealthSeqAltPos = 0;
        PanelServer.stealthSeqLastAt = 0L;
        PanelServer.stealthLastVolUpAt = 0L;
        PanelServer.stealthLastVolDownAt = 0L;
        PanelServer.stealthVolUpDownAt = 0L;
        PanelServer.stealthVolUpHoldGen++;
        PanelServer.volUp = false;
        PanelServer.volDown = false;
        PanelServer.comboFired = false;
    }

    @After
    public void tearDown() {
        PanelServer.uptimeClock = android.os.SystemClock::elapsedRealtime;
    }

    @Test
    public void primaryAlternatingExitsCleanly() {
        PanelServer.stealthActive = true;
        int[] seq = {115, 114, 115, 114};
        for (int k : seq) {
            fakeClock.addAndGet(120);
            PanelServer.onInputEvent(1, k, 1);
            PanelServer.onInputEvent(1, k, 0);
        }
        assertFalse(PanelServer.stealthActive);
    }

    @Test
    public void reverseAlternatingStartingWithVolDownAlsoExitsCleanly() {
        PanelServer.stealthActive = true;
        int[] rev = {114, 115, 114, 115};
        for (int k : rev) {
            fakeClock.addAndGet(120);
            PanelServer.onInputEvent(1, k, 1);
            PanelServer.onInputEvent(1, k, 0);
        }
        assertFalse("Starting with Vol- must also exit cleanly (zero lockout)", PanelServer.stealthActive);
    }

    @Test
    public void independentPerKeyDebounceAllowsFastVolUpToVolDownTransition() {
        PanelServer.stealthActive = true;
        PanelServer.onInputEvent(1, 115, 1); // Vol+
        fakeClock.addAndGet(20); // Only 20ms later, press Vol- (different key — must NOT be debounced!)
        PanelServer.onInputEvent(1, 114, 1);
        assertEquals(2, PanelServer.stealthSeqPos);
        // Same-key mechanical bounce 20ms later must be ignored without resetting pos
        fakeClock.addAndGet(20);
        PanelServer.onInputEvent(1, 114, 1);
        assertEquals(2, PanelServer.stealthSeqPos);
    }

    @Test
    public void volUpLongPressFailsafeIsPocketProofAt3500msAndExitsAt6600ms() {
        PanelServer.stealthActive = true;
        PanelServer.onInputEvent(1, 115, 1); // Vol+ pressed
        assertTrue(PanelServer.stealthActive);
        fakeClock.addAndGet(3500); // 3.5s accidental pocket press must NOT trigger exit!
        PanelServer.onInputEvent(1, 115, 2);
        assertTrue("3.5s pocket hold must NOT accidentally exit Stealth", PanelServer.stealthActive);
        fakeClock.addAndGet(3100); // Total 6.6s intentional continuous hold -> exits cleanly!
        PanelServer.onInputEvent(1, 115, 2);
        assertFalse("6.5s Vol+ hold failsafe must exit Stealth cleanly", PanelServer.stealthActive);
    }

    @Test
    public void fiveTapPatternWorksBothDirections() {
        PanelServer.stealthSeq = PanelServer.parseStealthPattern("+-+-+");
        PanelServer.stealthSeqAlt = PanelServer.invertStealthPattern(PanelServer.stealthSeq);
        PanelServer.stealthActive = true;
        int[] rev5 = {114, 115, 114, 115, 114};
        for (int i = 0; i < 4; i++) {
            fakeClock.addAndGet(120);
            PanelServer.onInputEvent(1, rev5[i], 1);
            PanelServer.onInputEvent(1, rev5[i], 0);
            assertTrue(PanelServer.stealthActive);
        }
        fakeClock.addAndGet(120);
        PanelServer.onInputEvent(1, rev5[4], 1);
        assertFalse(PanelServer.stealthActive);
    }
}
