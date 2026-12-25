package org.amnezia.awg;

import androidx.annotation.Nullable;

public class GoBackend {
    /**
     * A new descriptor, owned by the caller, for the DNS queries the engine takes out of the tunnel
     * (libwg-go/dnshook), or -1.
     */
    public static native int awgDnsSocket();

    @Nullable
    public static native String awgGetConfig(int handle);

    public static native int awgGetSocketV4(int handle);

    public static native int awgGetSocketV6(int handle);

    public static native void awgTurnOff(int handle);

    public static native int awgTurnOn(String ifName, int tunFd, String settings);

    public static native String awgVersion();
}
