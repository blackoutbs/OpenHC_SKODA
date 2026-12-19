package io.github.gcbond.openhc.platform.media;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static io.github.gcbond.openhc.platform.media.HaokePlayback.MusicPolicy.capacity;

public class HaokeMusicTest {
    private HaokePlayback.VideoWatch playing(long end) {
        HaokePlayback.VideoWatch w = new HaokePlayback.VideoWatch(this);
        for (long t=0; t<=end; t+=250)
            assertEquals(0, w.sample(t, 1 + t/50, t, 1, true));
        return w;
    }

    @Test public void motionStopsAfterTwentyMinutesMusicContinues() {
        long end = 23 * 60000L, frames = 1 + end/50;
        HaokePlayback.VideoWatch w = playing(end);
        for (long t=250; t<20000; t+=250)
            assertEquals(0,w.sample(end+t,frames,end,1,true));
        assertEquals(HaokePlayback.VideoWatch.PLAY, w.sample(end+20000,frames,end,1,true));
        w.attempted(end+20000);
        for (long t=20250; t<=7*60000; t+=250)
            assertEquals(0,w.sample(end+t,frames,end,1,true));
    }
    @Test public void liveInputButNoOutputRequiresSurfaceNotPlay() {
        HaokePlayback.VideoWatch w = playing(10000);
        for (long t=10250; t<18000; t+=250)
            assertEquals(0,w.sample(t,1+t/50,10000,1,true));
        assertEquals(HaokePlayback.VideoWatch.SURFACE, w.sample(18000,361,10000,1,true));
        assertEquals(0,w.sample(18250,366,18250,1,true));
    }
    @Test public void videoRecoveryNeedsBothNewInputAndSubmission() {
        HaokePlayback.VideoWatch w = playing(10000);
        w.attempted(10000);
        assertEquals(0,w.outcome(11000,201,11000,1));
        assertEquals(0,w.outcome(11000,230,10000,1));
        assertEquals(-1,w.outcome(20000,230,10000,1));
        assertEquals(1,w.outcome(20000,230,19999,1));
        assertEquals(0,w.outcome(20000,230,19999,2));
        assertEquals(-1,w.requestedAt);
    }
    @Test public void inactiveMusicBackgroundAndNewSessionDisarmWatch() {
        for (int i=0; i<4; i++) {
            HaokePlayback.VideoWatch w = playing(10000);
            for (long t=10250; t<=45000; t+=250) {
                if (i==3 && t<13500) continue;
                assertEquals(0,w.sample(t,i==2?1:201,10000,i==1?2:1,i!=0 || t>13000));
            }
        }
    }
    @Test public void noActionForStaticStartupOrShortGapsAndCooldown() {
        HaokePlayback.VideoWatch w = new HaokePlayback.VideoWatch(this);
        for (long t=0; t<=60000; t+=250)
            assertEquals(0,w.sample(t,1,0,1,true));
        w = playing(10000);
        w.attempted(10000);
        for (long t=10250; t<=120000; t+=250) {
            long latest = Math.min(t,40000);
            assertEquals(0,w.sample(t,1+latest/50,latest,1,true));
        }
    }
    @Test public void navigationPreservesBurstAndFirstSyllable() {
        AudioTuning t = HaokePlayback.MusicPolicy.tune(true, AudioUsage.NAVIGATION, new AudioTuning());
        assertEquals(80, t.getStartMillis());
        assertEquals(30720, t.trackBytes(48000,4,17832));
        AudioJitterQueue q = new AudioJitterQueue(t.startFrames(48000), t.targetFrames(48000),
                t.maxFrames(48000), t.getTrimHoldMillis(), t.getTrimSpacingMillis(),
                t.trimStepFrames(48000), t.getStartWindowMillis(), () -> 0L);
        // 343 logged a 300 ms full queue and 421 ms lost in a single burst.
        for (int i=0; i<136; i++) q.offer(new byte[]{(byte)i},256);
        for (int i=0; i<136; i++) assertEquals((byte)i, q.take(0).getData()[0]);
        assertEquals(0, q.getDroppedFrames() + q.getStartTrimmedFrames());
        for (int i=0; i<200; i++) q.offer(new byte[1],256);
        assertTrue(q.getDroppedFrames() > 0);
        assertTrue(q.getBufferedFrames() <= 800 * 48);
        q.close();
    }
    @Test public void navigationKeepsRoutingAndLargerOverrides() {
        AudioTuning t = new AudioTuning(80,400,950,2000,200,20,1000,200,50,10,false,3,9);
        for (AudioUsage u : AudioUsage.values())
            if (u != AudioUsage.NAVIGATION) assertTrue(t == HaokePlayback.MusicPolicy.tune(true,u,t));
        assertTrue(t == HaokePlayback.MusicPolicy.tune(false,AudioUsage.NAVIGATION,t));
        AudioTuning n = HaokePlayback.MusicPolicy.tune(true, AudioUsage.NAVIGATION,t);
        assertEquals(460 * 48, n.targetFrames(48000));
        assertEquals(1010 * 48, n.maxFrames(48000));
        assertEquals(200, n.getTrackMillis());
        assertEquals(9, n.getNavigationStream());
        assertFalse(n.getLowLatency());
    }
    @Test public void callRecoveryRequiresStalledFramesAndRecentFocus() {
        HaokePlayback.PostCall w = new HaokePlayback.PostCall(this,1000);
        assertFalse(w.due(10,1100));
        assertFalse(w.due(10,6099));
        assertTrue(w.due(10,6100));
        assertFalse(w.ready(6100));
        w.focusedAt=6101;
        assertTrue(w.ready(6102));
        assertFalse(w.ready(6700));
        assertFalse(w.due(11,6800));
        assertTrue(w.cancelled);
    }
    @Test public void noRecoveryAfterNormalVideoStartupOrExpiry() {
        HaokePlayback.PostCall w = new HaokePlayback.PostCall(this,1000);
        assertFalse(w.due(0,1000));
        assertTrue(w.cancelled);
        w = new HaokePlayback.PostCall(this,1000);
        w.due(123,1001);
        assertFalse(w.due(123,26001));
        assertTrue(w.cancelled);
        w = new HaokePlayback.PostCall(this,1000);
        w.due(5,1001);
        assertFalse(w.due(6,1500));
        assertFalse(w.due(6,8000));
    }
    @Test public void wifiSnapshotSeparatesPacketAndPlaybackAndDoesNotCountAsInput() {
        HaokePlayback.MusicProgress p = new HaokePlayback.MusicProgress();
        p.sample(0, true, 0);
        assertTrue(p.snapshot(0).contains("packetAgeMs=-1 headAgeMs=-1"));
        p.packet(100);
        p.sample(10, true, 250);
        p.sample(10, true, 500);
        assertTrue(p.snapshot(600).contains("sampleAgeMs=100 packetAgeMs=500 headAgeMs=350"));
        assertTrue(p.sample(10,true,5100));
    }

    @Test public void frozenPlayingHeadRequiresFourSecondsOfContinuousInput() {
        HaokePlayback.MusicProgress m = new HaokePlayback.MusicProgress();
        m.sample(10, true, 0);
        m.packet(0);
        for (int t=250;t<4250;t+=250) {
            m.sample(20, true, t);
            assertFalse(m.packet(t));
        }
        m.sample(20,true,4250);
        assertTrue(m.packet(4250));
        m.sample(30,true,4500);
        assertFalse(m.packet(4500));
    }
    @Test public void silenceIsReportedOnceAndDoesNotRebuildOnResume() {
        HaokePlayback.MusicProgress m = new HaokePlayback.MusicProgress();
        m.sample(1,true,0);
        m.sample(2,true,250);
        m.packet(250);
        for (int t=500;t<5250;t+=250) assertFalse(m.sample(2,true,t));
        assertTrue(m.sample(2,true,5250));
        assertFalse(m.sample(2,true,5500));
        assertFalse(m.packet(5500));
        assertFalse(m.packet(5750));
    }
    @Test public void mutePauseAndUnknownPlaybackHeadAreNotStalls() {
        HaokePlayback.MusicProgress m = new HaokePlayback.MusicProgress();
        for (int t=0;t<=15000;t+=250) {
            m.sample(t<5000 ? 0 : 10, t<5250 || t>=10000,t);
            assertFalse(m.packet(t));
        }
        for (int t=15250;t<22000;t+=250) assertFalse(m.packet(t));
    }
    @Test public void stereoMusicGetsHeadroom() {
        assertEquals(41472, capacity(true, AudioUsage.MEDIA, 48000, 4, 17832));
        assertEquals(48000, capacity(true, AudioUsage.MEDIA, 48000, 4, 48000));
    }
    @Test public void leaveOtherTracksAlone() {
        for (AudioUsage u : AudioUsage.values()) {
            if (u != AudioUsage.MEDIA) assertEquals(17832, capacity(true, u, 48000, 4, 17832));
        }
        assertEquals(17832, capacity(false, AudioUsage.MEDIA, 48000, 4, 17832));
        assertEquals(17832, capacity(true, AudioUsage.MEDIA, 44100, 4, 17832));
        assertEquals(17832, capacity(true, AudioUsage.MEDIA, 48000, 2, 17832));
    }
}
