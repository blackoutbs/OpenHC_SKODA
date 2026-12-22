package io.github.gcbond.openhc.platform.bluetooth;

import org.junit.Test;

import static org.junit.Assert.*;

public class HaokeBluetoothTest {
    @Test public void retryCollisionKeepsControlReserved() throws Exception {
        java.io.Closeable control = new java.io.ByteArrayInputStream(new byte[0]);
        java.io.Closeable auth = new java.io.ByteArrayInputStream(new byte[0]);
        assertTrue(HaokeBluetooth.reserve(control, 5));
        assertFalse(HaokeBluetooth.reserve(auth, 5));
        assertTrue(HaokeBluetooth.reserve(auth, 6));
        HaokeBluetooth.releaseSocket(auth);
        assertFalse(HaokeBluetooth.reserve(auth, 5));
        HaokeBluetooth.releaseSocket(control);
        assertTrue(HaokeBluetooth.reserve(auth, 5));
        HaokeBluetooth.releaseSocket(auth);
    }
    @Test public void failedCloseDoesNotLeakReservation() throws Exception {
        java.io.Closeable failing = new java.io.Closeable() {
            public void close() throws java.io.IOException { throw new java.io.IOException(); }
        };
        assertTrue(HaokeBluetooth.reserve(failing, 20));
        try { HaokeBluetooth.releaseSocket(failing); fail(); } catch (java.io.IOException expected) {}
        java.io.Closeable next = new java.io.ByteArrayInputStream(new byte[0]);
        assertTrue(HaokeBluetooth.reserve(next, 20));
        HaokeBluetooth.releaseSocket(next);
    }
    @Test public void rejectsMtkFailedBindPort() {
        assertFalse(HaokeBluetooth.validChannel(-1));
        assertFalse(HaokeBluetooth.validChannel(0));
        assertTrue(HaokeBluetooth.validChannel(1));
        assertTrue(HaokeBluetooth.validChannel(30));
        assertFalse(HaokeBluetooth.validChannel(31));
    }

    @Test public void platformMatchDoesNotRequireVendorFramework() {
        assertTrue(HaokeBluetooth.matchesDevice("haoke", "AC822X", 17));
        assertTrue(HaokeBluetooth.matchesDevice("Haoke", "ac822x", 17));
        assertFalse(HaokeBluetooth.matchesDevice(null, "AC822X", 17));
        assertFalse(HaokeBluetooth.matchesDevice("unknown", "AC822X", 17));
        assertFalse(HaokeBluetooth.matchesDevice("haoke", "AC8257", 17));
        assertFalse(HaokeBluetooth.matchesDevice("haoke", "AC822X", 18));
    }

    public interface StockApi {
        boolean isBtCalling();
        int getBtEnable();
        boolean isBtConnected();
    }

    @Test public void readsOnlyNamedFlagsRegardlessOfMethodOrder() throws Exception {
        StockApi stock = new StockApi() {
            public boolean isBtCalling() { return false; }
            public int getBtEnable() { return 1; }
            public boolean isBtConnected() { return true; }
        };
        assertEquals(1, HaokeBluetooth.readFlag(StockApi.class, stock, "getBtEnable"));
        assertEquals(1, HaokeBluetooth.readFlag(StockApi.class, stock, "isBtConnected"));
        assertEquals(0, HaokeBluetooth.readFlag(StockApi.class, stock, "isBtCalling"));
        assertEquals(HaokeBluetooth.UNKNOWN, HaokeBluetooth.readFlag(StockApi.class, null, "isBtCalling"));
    }

    public interface OtherApi {
        int getBtEnable();
        int isBtCalling();
        boolean isBtConnected(int device);
        boolean otherOperation();
    }

    @Test public void incompatibleCallsAreNeverInvokedOrReportedAsIdle() throws Exception {
        OtherApi other = new OtherApi() {
            public int getBtEnable() { return 2; }
            public int isBtCalling() { throw new AssertionError(); }
            public boolean isBtConnected(int device) { throw new AssertionError(); }
            public boolean otherOperation() { throw new AssertionError(); }
        };
        for (String name : new String[]{"getBtEnable", "isBtCalling", "isBtConnected", "otherOperation"}) {
            assertEquals(HaokeBluetooth.UNKNOWN, HaokeBluetooth.readFlag(OtherApi.class, other, name));
        }
        assertTrue(HaokeBluetooth.status(HaokeBluetooth.UNKNOWN).contains("USB"));
    }

    @Test public void connectionAndRadioPowerAreDistinct() {
        assertEquals(HaokeBluetooth.CONNECTED, HaokeBluetooth.classify(1, 1));
        assertEquals(HaokeBluetooth.ON, HaokeBluetooth.classify(1, 0));
        assertEquals(HaokeBluetooth.OFF, HaokeBluetooth.classify(0, -1));
        assertTrue(HaokeBluetooth.status(HaokeBluetooth.CONNECTED).contains("已连接设备"));
        assertTrue(HaokeBluetooth.status(HaokeBluetooth.ON).contains("未连接设备"));
        assertFalse(HaokeBluetooth.status(HaokeBluetooth.CONNECTED).contains("HiCar"));
    }

    @Test public void manualAttemptsDoNotEnableAutomaticConnections() {
        assertTrue(HaokeBluetooth.canAttempt("MANUAL", HaokeBluetooth.ON));
        assertTrue(HaokeBluetooth.canAttempt("RECONNECT", HaokeBluetooth.CONNECTED));
        assertFalse(HaokeBluetooth.canAttempt("AUTO", HaokeBluetooth.CONNECTED));
        assertFalse(HaokeBluetooth.canAttempt("MANUAL", HaokeBluetooth.UNKNOWN));
        assertFalse(HaokeBluetooth.canAttempt("RECONNECT", HaokeBluetooth.OFF));
    }

    @Test public void failedReadIsNotDisabled() {
        assertEquals(HaokeBluetooth.UNKNOWN, HaokeBluetooth.classify(2, 1));
        assertEquals(HaokeBluetooth.UNKNOWN, HaokeBluetooth.classify(1, -1));
        assertEquals(HaokeBluetooth.UNKNOWN, HaokeBluetooth.classify(1, 2));
        assertFalse(HaokeBluetooth.status(HaokeBluetooth.UNKNOWN).contains("关闭"));
    }
}
