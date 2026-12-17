package io.github.gcbond.openhc.connection;

import io.github.gcbond.openhc.core.hisight.HiSightEndReason;
import io.github.gcbond.openhc.core.session.EndReason;
import io.github.gcbond.openhc.platform.usb.WiredEndReason;
import org.junit.Test;
import static org.junit.Assert.*;

public class HaokeWiredTest {
    @Test public void waitForStableIdleAndBoundTheWait() {
        HaokeWired.Pending p = new HaokeWired.Pending(null, "usb", 1234, 0);
        assertFalse(p.idle(1, 1000));
        assertFalse(p.idle(0, 1500));
        assertFalse(p.idle(-1, 2800));
        assertFalse(p.idle(0, 3000));
        assertFalse(p.idle(0, 4499));
        assertTrue(p.idle(0, 4500));
        assertFalse(p.idle(1, 5000));
        assertFalse(p.idle(0, 6000));
        assertFalse(p.idle(0, p.expires));
    }
    @Test public void graceOnlyForUsbHandler() {
        assertEquals(12000, HaokeWired.graceFor(true, true, 0));
        assertEquals(12000, HaokeWired.graceFor(true, true, 800));
        assertEquals(0, HaokeWired.graceFor(true, false, 0));
        assertEquals(800, HaokeWired.graceFor(false, true, 800));
    }

    @Test public void resumeRequiresCallAndAuthorizedLink() {
        assertTrue(HaokeWired.canResume(true, true, 1234, 2000, -1));
        assertFalse(HaokeWired.canResume(false, true, 1234, 2000, -1));
        assertFalse(HaokeWired.canResume(true, false, 1234, 2000, -1));
        assertFalse(HaokeWired.canResume(true, true, 0, 2000, -1));
        assertFalse(HaokeWired.canResume(true, true, 65536, 2000, -1));
        assertFalse(HaokeWired.canResume(true, true, 1234, 60000, 1));
        assertTrue(HaokeWired.canResume(true, true, 1234, 60001, 1));
    }

    @Test public void stopDisconnectAndDenialDoNotRestart() {
        assertFalse(HaokeWired.transientFailure(EndCause.UserStop.INSTANCE));
        for (WiredEndReason r : WiredEndReason.values()) {
            assertEquals(r == WiredEndReason.LINK_LOST, HaokeWired.transientFailure(new EndCause.Wired(r, null)));
        }
        assertFalse(HaokeWired.transientFailure(new EndCause.Session(EndReason.LocalStop.INSTANCE)));
        assertFalse(HaokeWired.transientFailure(new EndCause.Session(EndReason.ControlHandshakeTimeout.INSTANCE)));
    }

    @Test public void explicitPhoneTeardownDoesNotRestart() {
        for (HiSightEndReason r : HiSightEndReason.values()) {
            boolean lost = r == HiSightEndReason.VIDEO_CLOSED || r == HiSightEndReason.CONTROL_CLOSED
                    || r == HiSightEndReason.REMOTE_CONTROL_CLOSED;
            assertEquals(lost, HaokeWired.transientFailure(new EndCause.Session(new EndReason.ProjectionEnded(r))));
        }
    }
}
