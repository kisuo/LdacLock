package app.ldaclock;

import android.bluetooth.BluetoothCodecConfig;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** User settings (per-device targets) plus an on-device log. */
final class Prefs {
    static final String TAG = "LdacLock";
    private static final int MAX_LOG_LINES = 80;

    static final class Target {
        final int codecType;
        final int sampleRate;
        final int bits;
        final int quality;

        Target(int codecType, int sampleRate, int bits, int quality) {
            this.codecType = codecType;
            this.sampleRate = sampleRate;
            this.bits = bits;
            this.quality = quality;
        }

        boolean isLdac() {
            return codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC;
        }

        String describe(Context context) {
            if (!isLdac()) {
                return Codec.codecName(context, codecType);
            }
            return "LDAC · " + Codec.rateLabel(context, sampleRate)
                    + " · " + Codec.bitsLabel(context, bits)
                    + " · " + Codec.qualityLabel(context, quality);
        }
    }

    private final SharedPreferences sp;

    Prefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences("ldaclock", Context.MODE_PRIVATE);
    }

    private static String devPrefix(String address) {
        return "dev." + address.toUpperCase(Locale.US) + ".";
    }

    boolean enabled() {
        return sp.getBoolean("enabled", true);
    }

    void setEnabled(boolean value) {
        sp.edit().putBoolean("enabled", value).apply();
    }

    /** Default target for any device without custom settings: LDAC max (96kHz / 32bit / 990kbps). */
    Target defaultTarget() {
        return new Target(
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC,
                BluetoothCodecConfig.SAMPLE_RATE_96000,
                BluetoothCodecConfig.BITS_PER_SAMPLE_32,
                Codec.Q_990);
    }

    boolean hasDeviceTarget(String address) {
        return address != null && sp.getBoolean(devPrefix(address) + "custom", false);
    }

    Target targetFor(String address) {
        Target def = defaultTarget();
        if (!hasDeviceTarget(address)) {
            return def;
        }
        String p = devPrefix(address);
        return new Target(
                sp.getInt(p + "codec", def.codecType),
                sp.getInt(p + "rate", def.sampleRate),
                sp.getInt(p + "bits", def.bits),
                sp.getInt(p + "quality", def.quality));
    }

    void setDeviceTarget(String address, Target target) {
        if (address == null || target == null) {
            return;
        }
        String p = devPrefix(address);
        sp.edit()
                .putBoolean(p + "custom", true)
                .putInt(p + "codec", target.codecType)
                .putInt(p + "rate", target.sampleRate)
                .putInt(p + "bits", target.bits)
                .putInt(p + "quality", target.quality)
                .apply();
    }

    void clearDeviceTarget(String address) {
        if (address == null) {
            return;
        }
        String p = devPrefix(address);
        sp.edit()
                .remove(p + "custom")
                .remove(p + "codec")
                .remove(p + "rate")
                .remove(p + "bits")
                .remove(p + "quality")
                .remove(p + "ldac_discovery_fix")
                .apply();
    }

    /** Keep re-applying for the whole connection instead of only right after connecting. */
    boolean keepWatching() {
        return sp.getBoolean("keep", false);
    }

    void setKeepWatching(boolean value) {
        sp.edit().putBoolean("keep", value).apply();
    }

    /** When enabled, any in-LDAC parameter change detours through another codec (e.g. SBC). */
    boolean ldacCodecDetour() {
        return sp.getBoolean("ldac_codec_detour", false);
    }

    void setLdacCodecDetour(boolean value) {
        sp.edit().putBoolean("ldac_codec_detour", value).apply();
    }

    synchronized void log(String message) {
        Log.i(TAG, message);
        String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        String[] old = sp.getString("log", "").split("\n");
        StringBuilder sb = new StringBuilder(time).append("  ").append(message);
        for (int i = 0; i < old.length && i < MAX_LOG_LINES - 1; i++) {
            if (!old[i].isEmpty()) {
                sb.append('\n').append(old[i]);
            }
        }
        sp.edit().putString("log", sb.toString()).apply();
    }

    String logText() {
        return sp.getString("log", "");
    }

    void clearLog() {
        sp.edit().remove("log").apply();
    }
}
