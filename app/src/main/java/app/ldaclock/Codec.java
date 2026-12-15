package app.ldaclock;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.SystemClock;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the active A2DP codec and switches/pins the configured codec parameters
 * (LDAC, AAC, aptX, SBC).
 *
 * getCodecStatus / setCodecConfigPreference are system APIs, so they are called by
 * reflection. The Bluetooth service allows them for a normal app only when the app
 * holds a Companion Device Manager association with that device.
 *
 * Quirks seen on Samsung's Bluetooth stack that shape the LDAC logic here:
 * - A sample-rate change requested while already on LDAC is accepted but not
 *   renegotiated. The rate only takes effect when the codec itself changes, so a
 *   rate change is done by switching to another codec briefly and coming back to LDAC.
 * - Switching from a non-LDAC codec into LDAC often resets codecSpecific1 (bitrate) to
 *   ABR, so the target bitrate is re-confirmed once the device settles on LDAC.
 * - The LDAC quality value is reported back as 0 whatever was set, so the last
 *   confirmed value set during this connection is remembered instead.
 */
final class Codec {
    /** LDAC "playback quality" values carried in codecSpecific1. */
    static final int Q_990 = 1000;
    static final int Q_660 = 1001;
    static final int Q_330 = 1002;
    static final int Q_ABR = 1003;

    /** Bitmask flags returned by {@link #supportedMask(BluetoothA2dp, BluetoothDevice)}. */
    static final int CAP_LDAC = 1;
    static final int CAP_APTX = 1 << 1;
    static final int CAP_AAC = 1 << 2;
    static final int CAP_SBC = 1 << 3;

    /** Stops a tug-of-war if the phone or headset keeps reverting the setting. */
    private static final int MAX_APPLIES = 8;
    /** How long a full detour (off LDAC and back) may take before it is abandoned. */
    private static final long DETOUR_TIMEOUT_MS = 15000;
    /** How long leaving LDAC for a detour codec may take before trying the next fallback codec. */
    private static final long DETOUR_LEAVE_TIMEOUT_MS = 1500;
    /** Minimum time to stay on the detour codec so AVDTP CLOSE + SETCONFIG finishes before returning. */
    private static final long DETOUR_MIN_DWELL_MS = 650;
    /** Delay after requesting a detour codec so AVDTP close/setconfig and AudioHAL settle cleanly. */
    private static final long DETOUR_CHECK_DELAY_MS = 700;
    /** Check-back delay after requesting the return to LDAC before bitrate confirmation settles. */
    private static final long RETURN_CHECK_DELAY_MS = 500;
    /** How long a codec switch may take before issuing another request. */
    private static final long RETURN_SETTLE_MS = 3000;
    /** Brief settle delay after entering LDAC before sending the LDAC bitrate confirmation. */
    private static final long QUALITY_SETTLE_AFTER_SWITCH_MS = 450;

    enum Outcome {
        APPLIED, ALREADY, DETOUR, WAITING, RATE_STUCK, UNSUPPORTED, NOT_READY, NO_PERMISSION, GAVE_UP, ERROR
    }

    static final class Result {
        final Outcome outcome;
        final String detail;
        /** Optional exact retry delay in ms (0 = caller default). */
        final long retryDelayMs;

        Result(Outcome outcome, String detail) {
            this(outcome, detail, 0);
        }

        Result(Outcome outcome, String detail, long retryDelayMs) {
            this.outcome = outcome;
            this.detail = detail;
            this.retryDelayMs = retryDelayMs;
        }

        String message(Context context) {
            switch (outcome) {
                case APPLIED:
                    return context.getString(R.string.outcome_applied, detail);
                case ALREADY:
                    return context.getString(R.string.outcome_already, detail);
                case DETOUR:
                    return context.getString(R.string.outcome_detour, detail);
                case WAITING:
                    return context.getString(R.string.outcome_waiting);
                case RATE_STUCK:
                    return context.getString(R.string.outcome_rate_stuck, detail);
                case UNSUPPORTED:
                    return detail;
                case NOT_READY:
                    return context.getString(R.string.outcome_not_ready);
                case NO_PERMISSION:
                    return context.getString(R.string.outcome_no_permission);
                case GAVE_UP:
                    return context.getString(R.string.outcome_gave_up, detail);
                default:
                    return context.getString(R.string.outcome_error, detail);
            }
        }
    }

    /** What this app has done to one device during its current connection. */
    private static final class Session {
        int applies;
        int lastQuality;
        boolean needsQualityApply;
        long ldacLandedAt;
        int detourTriedMask;
        boolean detourCompleted;
        boolean detouring;
        long detourAt;
        long returnUntil;
    }

    private static final Map<String, Session> SESSIONS = new HashMap<>();

    private Codec() {
    }

    private static synchronized Session session(String address) {
        Session s = SESSIONS.get(address);
        if (s == null) {
            s = new Session();
            SESSIONS.put(address, s);
        }
        return s;
    }

    /** Call when the device connects: the stack starts again from its defaults. */
    static synchronized void resetSession(String address) {
        SESSIONS.remove(address);
    }

    /**
     * Allow a fresh round of attempts. When {@code cancelDetour} is true (e.g. an explicit
     * target change by the user), any in-flight detour or settle wait is cleared immediately.
     */
    static void rearm(String address, boolean cancelDetour) {
        Session s = session(address);
        if (s.detouring && !cancelDetour) {
            return;
        }
        s.applies = 0;
        s.detourTriedMask = 0;
        s.detourCompleted = false;
        s.detouring = false;
        s.detourAt = 0;
        s.returnUntil = 0;
        s.ldacLandedAt = 0;
    }

    /** True until the requested switch back to LDAC is observed or times out. */
    static boolean isDetouring(String address) {
        return session(address).detouring;
    }

    /** True while waiting to re-confirm LDAC bitrate after switching from another codec. */
    static boolean needsQualityConfirm(String address) {
        return session(address).needsQualityApply;
    }

    /** True if the next apply step will need a detour off LDAC to change the sample rate. */
    static boolean needsSampleRateDetour(BluetoothA2dp a2dp, BluetoothDevice device, Prefs.Target target) {
        if (a2dp == null || device == null || target == null || !target.isLdac()) {
            return false;
        }
        Session s = session(device.getAddress());
        if (s.detouring || s.detourCompleted) {
            return false;
        }
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null || current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                return false;
            }
            BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
            int capRate = ldac == null ? 0 : ldac.getSampleRate();
            int wantedRate = pick(target.sampleRate, capRate, current.getSampleRate());
            return current.getSampleRate() != wantedRate
                    && detourCodec(status, s.detourTriedMask) >= 0;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** Current LDAC playback quality for UI display, matching {@link #describeCurrent}. */
    static int currentQuality(String address, BluetoothCodecConfig current) {
        return (int) effectiveQuality(current, session(address));
    }

    static BluetoothCodecStatus status(BluetoothA2dp a2dp, BluetoothDevice device)
            throws ReflectiveOperationException {
        return (BluetoothCodecStatus) BluetoothA2dp.class
                .getMethod("getCodecStatus", BluetoothDevice.class)
                .invoke(a2dp, device);
    }

    static BluetoothCodecConfig currentConfig(BluetoothA2dp a2dp, BluetoothDevice device) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            return status == null ? null : status.getCodecConfig();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    static boolean supports(BluetoothA2dp a2dp, BluetoothDevice device, int codecType) {
        return hasCodec(a2dp, device, codecType, true);
    }

    /** Strictly checks whether the codec is currently reported as active or selectable. */
    static boolean isCodecAvailable(BluetoothA2dp a2dp, BluetoothDevice device, int codecType) {
        return hasCodec(a2dp, device, codecType, false);
    }

    private static boolean hasCodec(BluetoothA2dp a2dp, BluetoothDevice device,
            int codecType, boolean fallbackOnUnknown) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            if (status == null) {
                return fallbackOnUnknown;
            }
            BluetoothCodecConfig current = status.getCodecConfig();
            if (current != null && current.getCodecType() == codecType) {
                return true;
            }
            return selectable(status, codecType) != null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return fallbackOnUnknown;
        }
    }

    /** Bitmask of CAP_* codecs currently active or selectable, or 0 if unavailable. */
    static int supportedMask(BluetoothA2dp a2dp, BluetoothDevice device) {
        if (a2dp == null || device == null) {
            return 0;
        }
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            if (status == null) {
                return 0;
            }
            int mask = 0;
            BluetoothCodecConfig current = status.getCodecConfig();
            if (current != null) {
                mask |= capBit(current.getCodecType());
            }
            for (BluetoothCodecConfig c : status.getCodecsSelectableCapabilities()) {
                mask |= capBit(c.getCodecType());
            }
            return mask;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0;
        }
    }

    private static int capBit(int codecType) {
        switch (codecType) {
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC:
                return CAP_LDAC;
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX:
                return CAP_APTX;
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC:
                return CAP_AAC;
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC:
                return CAP_SBC;
            default:
                return 0;
        }
    }

    /** Lists selectable codecs supported by both phone and headset, or null if unavailable. */
    static String describeSupported(Context context, BluetoothA2dp a2dp, BluetoothDevice device) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            if (status == null) {
                return null;
            }
            List<String> names = new ArrayList<>();
            int[] order = {
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC,
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD,
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX,
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC
            };
            for (int type : order) {
                if (selectable(status, type) != null) {
                    names.add(codecName(context, type));
                }
            }
            if (names.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(names.get(i));
            }
            return sb.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static void setPreference(BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecConfig config) throws ReflectiveOperationException {
        BluetoothA2dp.class
                .getMethod("setCodecConfigPreference", BluetoothDevice.class, BluetoothCodecConfig.class)
                .invoke(a2dp, device, config);
    }

    /**
     * One step toward the device's target codec configuration.
     * Switches codec when supported, and pins LDAC rate/bits/quality when target is LDAC.
     */
    static Result apply(Context context, BluetoothA2dp a2dp, BluetoothDevice device,
            Prefs.Target target) {
        Session s = session(device.getAddress());
        long now = SystemClock.elapsedRealtime();
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null) {
                return new Result(Outcome.NOT_READY, "");
            }

            if (!target.isLdac()) {
                return applyNonLdac(context, a2dp, device, status, current, target, s, now);
            }
            return applyLdac(context, a2dp, device, status, current, target, s, now);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof SecurityException) {
                return new Result(Outcome.NO_PERMISSION, String.valueOf(cause.getMessage()));
            }
            return new Result(Outcome.ERROR, cause.toString());
        } catch (SecurityException e) {
            return new Result(Outcome.NO_PERMISSION, String.valueOf(e.getMessage()));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return new Result(Outcome.ERROR, e.toString());
        }
    }

    private static Result applyNonLdac(Context context, BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, BluetoothCodecConfig current,
            Prefs.Target target, Session s, long now) throws ReflectiveOperationException {
        s.detouring = false;
        if (current.getCodecType() == target.codecType) {
            s.returnUntil = 0;
            return new Result(Outcome.ALREADY, describe(context, current, 0));
        }
        if (now < s.returnUntil) {
            return new Result(Outcome.WAITING, "");
        }
        BluetoothCodecConfig cap = selectable(status, target.codecType);
        if (cap == null) {
            return new Result(Outcome.UNSUPPORTED, context.getString(
                    R.string.log_codec_unsupported_current,
                    codecName(context, target.codecType),
                    describe(context, current, s.lastQuality)));
        }
        if (s.applies >= MAX_APPLIES) {
            return new Result(Outcome.GAVE_UP, describe(context, current, s.lastQuality));
        }
        BluetoothCodecConfig req = new BluetoothCodecConfig.Builder()
                .setCodecType(target.codecType)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .build();
        setPreference(a2dp, device, req);
        s.returnUntil = now + RETURN_SETTLE_MS;
        s.applies++;
        s.lastQuality = 0;
        s.needsQualityApply = false;
        s.ldacLandedAt = 0;
        return new Result(Outcome.APPLIED, codecName(context, target.codecType));
    }

    private static Result applyLdac(Context context, BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, BluetoothCodecConfig current,
            Prefs.Target target, Session s, long now)
            throws ReflectiveOperationException {
        BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
        int quality = target.quality;
        boolean detourLive = s.detouring && now - s.detourAt < DETOUR_TIMEOUT_MS;

        if (current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            if (now < s.returnUntil) {
                // Switch to LDAC was already requested and has not landed yet.
                return new Result(Outcome.WAITING, "");
            }
            if (s.detouring) {
                long detourElapsed = now - s.detourAt;
                if (detourElapsed < DETOUR_MIN_DWELL_MS) {
                    // Never send LDAC while the detour codec's AVDTP SETCONFIG is still in flight.
                    return new Result(Outcome.WAITING, "", (DETOUR_MIN_DWELL_MS - detourElapsed) + 50L);
                }
            }
            if (ldac == null) {
                if (detourLive) {
                    return new Result(Outcome.WAITING, "");
                }
                s.detouring = false;
                return new Result(Outcome.UNSUPPORTED, context.getString(
                        R.string.log_codec_unsupported_current,
                        "LDAC",
                        describe(context, current, 0)));
            }
            if (s.applies >= MAX_APPLIES) {
                s.detouring = false;
                return new Result(Outcome.GAVE_UP, describe(context, current, 0));
            }
            // Switch directly to LDAC with the target rate, bits, and quality.
            // Samsung's Bluetooth stack often resets LDAC bitrate (codecSpecific1) to ABR during
            // a codec-type transition, so mark needsQualityApply to re-confirm bitrate once on LDAC.
            BluetoothCodecConfig req = ldacConfig(
                    pick(target.sampleRate, ldac.getSampleRate(), BluetoothCodecConfig.SAMPLE_RATE_NONE),
                    pick(target.bits, ldac.getBitsPerSample(), BluetoothCodecConfig.BITS_PER_SAMPLE_NONE),
                    pick(BluetoothCodecConfig.CHANNEL_MODE_STEREO, ldac.getChannelMode(),
                            BluetoothCodecConfig.CHANNEL_MODE_NONE),
                    quality);
            setPreference(a2dp, device, req);
            s.returnUntil = now + RETURN_SETTLE_MS;
            if (s.detouring) {
                s.detourCompleted = true;
            }
            s.applies++;
            s.lastQuality = 0;
            s.needsQualityApply = true;
            s.ldacLandedAt = 0;
            return new Result(Outcome.APPLIED, describe(context, req, 0), RETURN_CHECK_DELAY_MS);
        }

        if (s.detouring && s.returnUntil == 0) {
            // We requested a detour codec and have not observed leaving LDAC yet.
            // If we're still on LDAC past DETOUR_LEAVE_TIMEOUT_MS, the detour codec was likely
            // rejected and rolled back, so stop waiting and fall back to the next detour codec.
            long leaveElapsed = now - s.detourAt;
            if (leaveElapsed < DETOUR_LEAVE_TIMEOUT_MS) {
                return new Result(Outcome.WAITING, "",
                        Math.min(300L, (DETOUR_LEAVE_TIMEOUT_MS - leaveElapsed) + 50L));
            }
        }
        s.detouring = false;
        s.returnUntil = 0;

        int capRate = ldac == null ? 0 : ldac.getSampleRate();
        int rate = pick(target.sampleRate, capRate, current.getSampleRate());
        int bits = pick(target.bits, ldac == null ? 0 : ldac.getBitsPerSample(), current.getBitsPerSample());
        int channel = pick(BluetoothCodecConfig.CHANNEL_MODE_STEREO,
                ldac == null ? 0 : ldac.getChannelMode(), current.getChannelMode());

        boolean rateDiffers = current.getSampleRate() != rate;
        boolean rateStuck = false;
        if (rateDiffers && s.detourCompleted) {
            // A full detour already returned to LDAC without changing rate; keep what the device insists on.
            rateStuck = true;
            rate = current.getSampleRate();
            rateDiffers = false;
        }
        boolean same = !rateDiffers
                && !s.needsQualityApply
                && current.getBitsPerSample() == bits
                && effectiveQuality(current, s) == quality;
        if (same) {
            return new Result(rateStuck ? Outcome.RATE_STUCK : Outcome.ALREADY,
                    describe(context, current, s.lastQuality));
        }
        if (s.applies >= MAX_APPLIES) {
            return new Result(Outcome.GAVE_UP, describe(context, current, s.lastQuality));
        }

        if (rateDiffers) {
            int other = detourCodec(status, s.detourTriedMask);
            if (other >= 0) {
                // First half of the detour; the way back sets every value at once.
                setPreference(a2dp, device, new BluetoothCodecConfig.Builder()
                        .setCodecType(other)
                        .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                        .build());
                s.detourTriedMask |= capBit(other);
                s.detouring = true;
                s.detourAt = now;
                s.returnUntil = 0;
                s.applies++;
                s.lastQuality = 0;
                s.needsQualityApply = false;
                s.ldacLandedAt = 0;
                return new Result(Outcome.DETOUR, codecName(context, other), DETOUR_CHECK_DELAY_MS);
            }
            // No untried detour codec left: ask directly and accept what the stack does.
        }

        boolean confirmingQuality = s.needsQualityApply;
        if (confirmingQuality) {
            if (s.ldacLandedAt == 0) {
                s.ldacLandedAt = now;
            }
            long landedElapsed = now - s.ldacLandedAt;
            if (landedElapsed < QUALITY_SETTLE_AFTER_SWITCH_MS) {
                return new Result(Outcome.WAITING, "", (QUALITY_SETTLE_AFTER_SWITCH_MS - landedElapsed) + 50L);
            }
        }

        BluetoothCodecConfig req = ldacConfig(rate, bits, channel, quality);
        setPreference(a2dp, device, req);
        s.detourCompleted |= rateDiffers;
        s.applies++;
        s.lastQuality = quality;
        s.needsQualityApply = false;
        s.ldacLandedAt = 0;
        String desc = describe(context, req, 0);
        return new Result(Outcome.APPLIED,
                confirmingQuality ? context.getString(R.string.bitrate_confirmed, desc) : desc);
    }

    private static BluetoothCodecConfig ldacConfig(int rate, int bits, int channel, int quality) {
        return new BluetoothCodecConfig.Builder()
                .setCodecType(BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(rate)
                .setBitsPerSample(bits)
                .setChannelMode(channel)
                .setCodecSpecific1(quality)
                .build();
    }

    private static BluetoothCodecConfig selectable(BluetoothCodecStatus status, int type) {
        for (BluetoothCodecConfig c : status.getCodecsSelectableCapabilities()) {
            if (c.getCodecType() == type) {
                return c;
            }
        }
        return null;
    }

    /**
     * Next untried codec both sides support to step onto briefly, or -1 if none remain.
     * Prefer SBC (mandatory A2DP baseline, least likely to get REJ SETCONFIG), then aptX, then AAC.
     */
    private static int detourCodec(BluetoothCodecStatus status, int triedMask) {
        int[] order = {
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC,
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX,
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC
        };
        for (int type : order) {
            if ((triedMask & capBit(type)) == 0 && selectable(status, type) != null) {
                return type;
            }
        }
        return -1;
    }

    /** Human-readable current codec for the device list, or null if it cannot be read. */
    static String describeCurrent(Context context, BluetoothA2dp a2dp, BluetoothDevice device) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            return current == null ? null : describe(context, current, session(device.getAddress()).lastQuality);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Use the wanted value when the device offers it (or we cannot tell), else the fallback. */
    private static int pick(int wanted, int supportedMask, int fallback) {
        return supportedMask == 0 || (supportedMask & wanted) != 0 ? wanted : fallback;
    }

    /**
     * The quality in force. A reported 0 means either "stack default" (adaptive) or,
     * on stacks that do not report it back, whatever was last set in this connection.
     */
    private static long effectiveQuality(BluetoothCodecConfig current, Session s) {
        long reported = current == null ? 0 : current.getCodecSpecific1();
        if (reported != 0) {
            return reported;
        }
        return s.lastQuality != 0 ? s.lastQuality : Q_ABR;
    }

    /** @param knownQuality quality to show when the config itself reports 0, or 0 if unknown */
    static String describe(Context context, BluetoothCodecConfig c, int knownQuality) {
        StringBuilder sb = new StringBuilder(codecName(context, c.getCodecType()));
        sb.append(" · ").append(rateLabel(context, c.getSampleRate()));
        sb.append(" · ").append(bitsLabel(context, c.getBitsPerSample()));
        if (c.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            long quality = c.getCodecSpecific1() != 0 ? c.getCodecSpecific1() : knownQuality;
            sb.append(" · ").append(qualityLabel(context, quality));
        }
        return sb.toString();
    }

    static String codecName(Context context, int type) {
        switch (type) {
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC:
                return "SBC";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC:
                return "AAC";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX:
                return "aptX";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD:
                return "aptX HD";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC:
                return "LDAC";
            default:
                return context.getString(R.string.codec_unknown_id, type);
        }
    }

    static String rateLabel(Context context, int rate) {
        switch (rate) {
            case BluetoothCodecConfig.SAMPLE_RATE_44100:
                return "44.1kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_48000:
                return "48kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_88200:
                return "88.2kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_96000:
                return "96kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_176400:
                return "176.4kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_192000:
                return "192kHz";
            default:
                return context.getString(R.string.rate_default);
        }
    }

    static String bitsLabel(Context context, int bits) {
        switch (bits) {
            case BluetoothCodecConfig.BITS_PER_SAMPLE_16:
                return "16bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_24:
                return "24bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_32:
                return "32bit";
            default:
                return context.getString(R.string.bits_default);
        }
    }

    static String qualityLabel(Context context, long quality) {
        if (quality == Q_990) {
            return "990kbps";
        } else if (quality == Q_660) {
            return "660kbps";
        } else if (quality == Q_330) {
            return "330kbps";
        }
        return context.getString(R.string.quality_abr_short);
    }
}
