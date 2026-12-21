package io.github.gcbond.openhc.platform.net;

/** Count only exceptional checksum results. Never retain addresses or payloads. */
public final class HaokeTcp {
    private HaokeTcp() {}
    private static final ThreadLocal<int[]> counts = new ThreadLocal<int[]>();

    public static boolean validTcpSum(int received, int computed) {
        if (received == computed) return true;
        // RFC 1071: the folded sum INCLUDING the field must be all ones.
        // For an all-ones sum before insertion, adding 0xffff still folds to 0xffff.
        // A zero checksum on arbitrary TCP segments must still be rejected.
        boolean alternateZero = computed == 0 && received == 0xffff;
        int[] c = counts.get();
        if (c == null) {
            c = new int[2];
            counts.set(c);
        }
        c[alternateZero ? 0 : 1]++;
        return alternateZero;
    }

    public static int[] takeTcpCounts() {
        int[] c = counts.get();
        if (c != null) counts.remove();
        return c;
    }
}
