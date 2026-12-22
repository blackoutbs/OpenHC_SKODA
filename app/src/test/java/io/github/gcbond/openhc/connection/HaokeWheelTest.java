package io.github.gcbond.openhc.connection;

import org.junit.Test;
import static org.junit.Assert.*;

public class HaokeWheelTest {
    @Test public void recentWirelessPhoneOnly(){
        String peer="12:34:56:78:9A:BC";
        assertEquals(peer,HaokeRadio.remembered("11:22:33:44:55:66,"+peer,false,null,true));
        assertNull(HaokeRadio.remembered(peer,true,"CLIENT",true));
        assertNull(HaokeRadio.remembered(peer,false,"OFF",true));
        assertNull(HaokeRadio.remembered(peer,false,null,false));
        assertNull(HaokeRadio.remembered("malformed",false,"AUTO",true));
    }
    @Test public void seekCompletionOnlyRepairsAMissingNext(){
        byte[] end={-1,102,6,1,0,6,0,0,0,-13};
        for(int key:new int[]{0,0x10002,0x10004}){
            HaokeWheel.SeekProgress seek=new HaokeWheel.SeekProgress();
            assertFalse(seek.missingNext(null,0,key,100));
            for(int i=0;i<5;i++){
                byte[] update={-1,102,7,1,0,4,1,(byte)(i==2?3:0),(byte)(88+2*i),0,0};
                for(int k=2;k<10;k++)update[10]-=update[k];
                assertFalse(seek.missingNext(update,11,0,120+i*100));
            }
            assertEquals(key==0,seek.missingNext(end,10,0,610));
            assertFalse(seek.missingNext(end,10,0,680));
        }
    }
    @Test public void duplicateFilterDoesNotSwallowAChangeOfDirection() {
        assertEquals(true, HaokeWheel.duplicate(87,87,419));
        assertEquals(false, HaokeWheel.duplicate(87,87,420));
        assertEquals(false, HaokeWheel.duplicate(88,87,100));
        assertEquals(false, HaokeWheel.duplicate(87,88,100));
    }
    @Test public void skodaRadioSeekStartIsOneTrackChange() {
        byte[] next = {-1,102,6,1,0,6,2,0,0,-15};
        byte[] prev = {-1,102,6,1,0,6,4,0,0,-17};
        byte[] end = {-1,102,6,1,0,6,0,0,0,-13};
        byte[] unrelated = {-1,102,6,1,0,6,0,32,0,-45};
        assertEquals(88,HaokeWheel.map(HaokeWheel.decode(prev,10),0x10004,0x10002));
        assertEquals(87,HaokeWheel.map(HaokeWheel.decode(next,10),0x10004,0x10002));
        assertEquals(0,HaokeWheel.decode(end,10));
        assertEquals(0,HaokeWheel.decode(unrelated,10));
        next[6]=4;
        assertEquals(0,HaokeWheel.decode(next,10));
    }

    @Test public void recordedVolumeFrameIsNotATrackKey() {
        byte[] volume = {(byte)255,102,5,12,0,1,3,(byte)163,72};
        assertEquals(0x3a3,HaokeWheel.decode(volume,9));
        assertEquals(0,HaokeWheel.map(HaokeWheel.decode(volume,9),0,0));
        assertEquals(0,HaokeWheel.map(HaokeWheel.decode(volume,9),0x301,0x302));
    }
    @Test public void rejectsInvalidFrames() {
        byte[] b = {(byte)255,102,5,12,0,1,3,(byte)163,72};
        assertEquals(0,HaokeWheel.decode(null,9));
        assertEquals(0,HaokeWheel.decode(new byte[4],9));
        assertEquals(0,HaokeWheel.decode(b,8));
        for(int i=0;i<9;i++) {
            b[i]^=1;
            assertEquals(0,HaokeWheel.decode(b,9));
            b[i]^=1;
        }
    }
    @Test public void onlyMappedEventAndStateMatch() {
        assertEquals(88,HaokeWheel.map(0x301,0x301,0x302));
        assertEquals(87,HaokeWheel.map(0x302,0x301,0x302));
        assertEquals(0,HaokeWheel.map(0x201,0x301,0x302));
        assertEquals(0,HaokeWheel.map(0x301,0x301,0x301));
        assertEquals(0,HaokeWheel.map(0x301,0x301,0));
    }
}
