/*
 * SPDX-License-Identifier: Apache-2.0
 */
package android.util;

/**
 * Stands in for the class of the SDK's android.jar, which throws in JVM tests: code that logs can be
 * tested. Prints nothing.
 */
public final class Log {
    private Log() {
    }

    public static int d(final String tag, final String message) {
        return 0;
    }

    public static int i(final String tag, final String message) {
        return 0;
    }

    public static int w(final String tag, final String message) {
        return 0;
    }

    public static int w(final String tag, final String message, final Throwable error) {
        return 0;
    }

    public static int e(final String tag, final String message) {
        return 0;
    }

    public static int e(final String tag, final String message, final Throwable error) {
        return 0;
    }

    public static String getStackTraceString(final Throwable error) {
        return String.valueOf(error);
    }
}
