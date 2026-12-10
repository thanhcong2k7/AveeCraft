package com.daaw.avee.Design;

public class AppDesign {
    private static volatile long trackPositionMs = 0L;
    private static volatile long trackPositionUs = 0L;

    public static void setTrackPositionMs(long ms) {
        long clamped = Math.max(0L, ms);
        trackPositionMs = clamped;
        trackPositionUs = clamped * 1000L;
    }

    public static void setTrackPositionUs(long us) {
        long clamped = Math.max(0L, us);
        trackPositionUs = clamped;
        trackPositionMs = clamped / 1000L;
    }

    public static long getTrackPositionForRendering() {
        return trackPositionMs;
    }

    public static long getTrackPositionUsForRendering() {
        return trackPositionUs;
    }
}
