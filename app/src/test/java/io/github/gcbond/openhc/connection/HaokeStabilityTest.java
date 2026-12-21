package io.github.gcbond.openhc.connection;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class HaokeStabilityTest {
    @Test public void repeatAckOnlyForPersistentGapWithBoundedBackoff() {
        HaokeFlow.Stats s = new HaokeFlow.Stats(0);
        assertFalse(s.remind(10000,0,true));
        assertFalse(s.remind(11000,4380,true));
        for (long due : new long[]{11250,11750,12750,14750,18750}) {
            assertFalse(s.remind(due - 1,4380,true));
            assertTrue(s.remind(due,4380,true));
        }
        assertFalse(s.remind(93000,4380,true));
        s.data(93001,5840);
        assertFalse(s.remind(93002,4380,true));
        assertTrue(s.remind(93252,4380,true));
        assertFalse(s.remind(94000,4380,false));
        assertFalse(s.remind(95000,4380,true));
        assertFalse(s.remind(95250,0,true));
    }
    @Test public void longestUsbGapIncludesWindowBoundaryButExcludesStartup() {
        HaokeStability.Link link = new HaokeStability.Link();
        link.block(50000);
        assertEquals(-1, link.gapEnd);
        link.block(50300);
        link.block(50310);
        assertEquals(300, link.longestGap);
        assertEquals(50300, link.gapEnd);
        link.resetWindow();
        assertEquals(-1, link.gapEnd);
        link.block(50500);
        assertEquals(190, link.longestGap);
        assertEquals(50500, link.gapEnd);
        assertEquals(1, link.blocks);
    }

    @Test public void failedStreamOnlyReplacedOnceAndOtherStreamsContinue() {
        HaokeStability.Failures failures = new HaokeStability.Failures();
        Object media = new Object(), navigation = new Object();
        assertFalse(failures.pending());
        failures.mark(media, 1000);
        failures.mark(media, 1400);
        assertFalse(failures.take(media, 2499));
        assertFalse(failures.take(navigation, 3000));
        assertTrue(failures.take(media, 3000));
        assertFalse(failures.take(media, 3001));
        assertFalse(failures.pending());
    }

    @Test public void recoveryRearmsOnlyAfterSustainedTraffic() {
        HaokeStability.Link link = new HaokeStability.Link();
        for (int i = 0; i < 100; i++) assertFalse(link.recovered(i * 100L));
        assertTrue(link.recovered(10000));
        for (int i = 0; i < 100; i++) assertFalse(link.recovered(10100L + i * 100L));
        assertFalse(link.recovered(25000));
        for (int i = 1; i <= 12; i++) assertFalse(link.recovered(25000L + i * 1000L));
    }

    @Test public void slowConsumerDoesNotLoseOrReorderFrames() throws Exception {
        final LinkedBlockingQueue<Integer> input = new LinkedBlockingQueue<Integer>();
        final AtomicBoolean running = new AtomicBoolean(true);
        for (int i = 0; i < 256; i++) input.add(i);
        FutureTask<Boolean> read = new FutureTask<Boolean>(() -> HaokeStability.waitForRoom(input, running));
        Thread thread = new Thread(read);
        thread.setDaemon(true);
        thread.start();
        try {
            for (int i = 0; i < 127; i++) assertEquals(i, input.remove().intValue());
            assertFalse(read.isDone());
            assertEquals(127, input.remove().intValue());
            assertTrue(read.get(2, TimeUnit.SECONDS));
            for (int i = 128; i < 256; i++) assertEquals(i, input.remove().intValue());
        } finally { running.set(false); }
    }

    @Test public void stopInterruptsBackpressure() throws Exception {
        final LinkedBlockingQueue<Integer> input = new LinkedBlockingQueue<Integer>();
        for (int i = 0; i < 256; i++) input.add(i);
        final AtomicBoolean running = new AtomicBoolean(true);
        FutureTask<Boolean> read = new FutureTask<Boolean>(() -> HaokeStability.waitForRoom(input, running));
        Thread thread = new Thread(read);
        thread.setDaemon(true);
        thread.start();
        running.set(false);
        assertFalse(read.get(2, TimeUnit.SECONDS));
        assertEquals(256, input.size());
    }
}
