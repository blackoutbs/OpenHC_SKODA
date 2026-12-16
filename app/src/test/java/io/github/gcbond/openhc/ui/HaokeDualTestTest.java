package io.github.gcbond.openhc.ui;

import java.io.IOException;
import java.util.UUID;
import org.junit.Test;
import static org.junit.Assert.*;

public class HaokeDualTestTest {
    private static final class TestRadio implements HaokeDualTest.Radio {
        final int control, auth;
        int count;
        boolean firstOpen;
        boolean secondOpen;
        boolean failClose;
        String closed = "";
        TestRadio(int control, int auth) { this.control=control; this.auth=auth; }

        @Override public HaokeDualTest.Binding bind(String name, UUID uuid) throws Exception {
            final boolean first = count++ == 0;
            if (!first) assertTrue(firstOpen);
            assertEquals(first ? "OpenHC" : "OpenHC-Auth", name);
            assertEquals(UUID.fromString((first ? "0000fe35" : "0000fe36")+"-0000-1000-8000-00805f9b34fb"),uuid);
            final int port=first?control:auth;
            if(port==-1) throw new IOException("拒绝");
            if (first) firstOpen=true;
            else secondOpen=true;
            return new HaokeDualTest.Binding() {
                @Override public int port() { return port; }
                @Override public void close() throws Exception {
                    if (first) { assertFalse(secondOpen); firstOpen=false; closed+="C"; }
                    else { secondOpen=false; closed+="A"; if (failClose) throw new IOException(); }
                }
            };
        }
    }

    @Test public void firstRefused() {
        TestRadio r = new TestRadio(-1,8);
        assertTrue(HaokeDualTest.probe(r).contains("FE35 控制监听失败"));
        assertEquals(1,r.count);
        assertEquals("",r.closed);
    }
    @Test public void secondRefused() {
        TestRadio r = new TestRadio(4,-1);
        assertTrue(HaokeDualTest.probe(r).contains("FE36 默认认证监听失败"));
        assertEquals("C",r.closed);
    }
    @Test public void separateChannelsOnly() {
        for(int q:new int[]{0,31,4}) {
            TestRadio r = new TestRadio(4,q);
            assertFalse(HaokeDualTest.probe(r).contains("通过"));
            assertEquals("AC",r.closed);
        }
    }
    @Test public void simultaneousAndThenClosed() {
        TestRadio r = new TestRadio(4,6);
        String outcome=HaokeDualTest.probe(r);
        assertTrue(outcome.contains("双监听通过"));
        assertTrue(outcome.contains("认证仍需实测"));
        assertEquals("AC",r.closed);
    }
    @Test public void independentCleanup() {
        TestRadio r = new TestRadio(4,6);
        r.failClose=true;
        assertTrue(HaokeDualTest.probe(r).contains("撤销监听异常"));
        assertEquals("AC",r.closed);
    }
}
