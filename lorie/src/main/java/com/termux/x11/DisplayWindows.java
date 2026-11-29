package com.termux.x11;

/**
 * linux.desk: the launcher needs two facts about the X windows without pulling
 * AppCompatActivity into its own classpath, so they are exposed here.
 */
public final class DisplayWindows {
    private DisplayWindows() {}

    /** Closes every live X window, so a restarted server gets a fresh view. */
    public static void finishAll() {
        for (MainActivity a : MainActivity.getInstances())
            a.runOnUiThread(() -> {
                try {
                    a.finish();
                } catch (Throwable ignored) {
                }
            });
    }

    /** How many live windows are actually talking to the X server. */
    public static int connected() {
        int count = 0;
        for (MainActivity a : MainActivity.getInstances()) {
            try {
                if (a.isDisplayConnected()) count++;
            } catch (Throwable ignored) {
            }
        }
        return count;
    }
}
