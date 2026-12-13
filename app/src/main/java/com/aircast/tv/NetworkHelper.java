package com.aircast.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

public final class NetworkHelper {
    private static final String PREFS_NAME = "aircast_prefs";
    private static final String KEY_RECEIVER_NAME = "receiver_name";
    private static final String KEY_MAC_HEX = "mac_hex";

    public static final class Ipv4Info {
        public final int hostOrderInt;
        public final String dotted;

        Ipv4Info(int hostOrderInt, String dotted) {
            this.hostOrderInt = hostOrderInt;
            this.dotted = dotted;
        }
    }

    private final SharedPreferences prefs;
    private WifiManager.MulticastLock multicastLock;

    public NetworkHelper(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getReceiverName() {
        String saved = prefs.getString(KEY_RECEIVER_NAME, null);
        if (saved != null && !saved.trim().isEmpty()) {
            return saved.trim();
        }
        String mfg = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
        String model = Build.MODEL != null ? Build.MODEL : "";
        if (mfg.toLowerCase(Locale.ROOT).contains("sony")) {
            return model.isEmpty() ? "Sony TV" : "Sony " + model;
        }
        if (!model.isEmpty()) {
            return model + " AirCast";
        }
        return "AirCast TV";
    }

    public void setReceiverName(String name) {
        if (name != null) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                prefs.edit().putString(KEY_RECEIVER_NAME, trimmed).apply();
            }
        }
    }

    public byte[] getOrCreateMacBytes() {
        String hex = prefs.getString(KEY_MAC_HEX, null);
        if (hex == null || hex.length() != 12) {
            byte[] mac = new byte[6];
            new SecureRandom().nextBytes(mac);
            // Locally administered, unicast MAC address
            mac[0] = (byte) ((mac[0] & 0xFC) | 0x02);
            StringBuilder sb = new StringBuilder(12);
            for (byte b : mac) {
                sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
            }
            hex = sb.toString();
            prefs.edit().putString(KEY_MAC_HEX, hex).apply();
            return mac;
        }
        byte[] mac = new byte[6];
        for (int i = 0; i < 6; i++) {
            mac[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return mac;
    }

    public static String formatMacColon(byte[] mac) {
        return String.format(Locale.ROOT, "%02X:%02X:%02X:%02X:%02X:%02X",
                mac[0] & 0xFF, mac[1] & 0xFF, mac[2] & 0xFF,
                mac[3] & 0xFF, mac[4] & 0xFF, mac[5] & 0xFF);
    }

    public static Ipv4Info getActiveLanIpv4() {
        Ipv4Info wlanCandidate = null;
        Ipv4Info otherCandidate = null;
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String ifName = nif.getName() != null ? nif.getName() : "";
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        byte[] b = addr.getAddress();
                        int hostOrder = ((b[0] & 0xFF) << 24)
                                | ((b[1] & 0xFF) << 16)
                                | ((b[2] & 0xFF) << 8)
                                | (b[3] & 0xFF);
                        Ipv4Info info = new Ipv4Info(hostOrder, addr.getHostAddress());
                        if (ifName.startsWith("eth")) {
                            return info;
                        } else if (ifName.startsWith("wlan") && wlanCandidate == null) {
                            wlanCandidate = info;
                        } else if (otherCandidate == null) {
                            otherCandidate = info;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (wlanCandidate != null) {
            return wlanCandidate;
        }
        if (otherCandidate != null) {
            return otherCandidate;
        }
        return new Ipv4Info(0, "0.0.0.0");
    }

    public void acquireMulticastLock(Context context) {
        if (multicastLock == null) {
            WifiManager wm = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("AirCastTV-mDNS");
                multicastLock.setReferenceCounted(false);
            }
        }
        if (multicastLock != null && !multicastLock.isHeld()) {
            try {
                multicastLock.acquire();
            } catch (Exception ignored) {
            }
        }
    }

    public void releaseMulticastLock() {
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (Exception ignored) {
            }
        }
    }
}
