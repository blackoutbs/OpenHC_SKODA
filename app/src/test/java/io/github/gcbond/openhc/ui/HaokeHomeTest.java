package io.github.gcbond.openhc.ui;

import org.junit.Test;
import static org.junit.Assert.*;

public class HaokeHomeTest {
    private static final String CAR = "02:11:22:33:44:55";

    @Test public void phoneAddressMayBePastedWithoutDelimiters() {
        assertEquals("10:20:30:40:50:AB", HaokeHome.phoneAddress("1020304050ab", CAR));
        assertEquals("10:20:30:40:50:AB", HaokeHome.phoneAddress(" 10-20-30-40-50-ab ", CAR));
        assertEquals("10:20:30:40:50:AB", HaokeHome.phoneAddress("10:20:30:40:50:AB", CAR));
    }

    @Test public void noSelfDialOrPlaceholder() {
        for (String s : new String[] {"021122334455", "02:00:00:00:00:00", "FFFFFFFFFFFF", "000000000000", "", "10:20:30:40:50:GG", "10:20"})
            assertNull(HaokeHome.phoneAddress(s, CAR));
    }
}
