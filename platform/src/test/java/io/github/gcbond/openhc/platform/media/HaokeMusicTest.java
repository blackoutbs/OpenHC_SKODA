package io.github.gcbond.openhc.platform.media;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static io.github.gcbond.openhc.platform.media.HaokePlayback.MusicPolicy.capacity;

public class HaokeMusicTest {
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
