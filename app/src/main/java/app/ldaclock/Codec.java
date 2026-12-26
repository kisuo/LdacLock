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
 * - Changing LDAC bitrate (codecSpecific1) alone while already on LDAC with identical rate
 *   and bit depth is dropped by A2dpCodecConfig ("codec not changed.") without updating the
 *   native LDAC encoder. In default (direct) mode, a bitrate-only change briefly nudges sample
 *   rate (or bit depth if only one sample rate is supported) with the target bitrate and then
 *   restores it once confirmed so the encoder updates cleanly without AVDTP CLOSE.
 * - Changing sample rate or bit depth while already on LDAC works directly via AVDT_Reconfig
 *   or input restart on modern stacks; if direct sample-rate reconfig is ignored by a legacy
 *   stack/headset, or when the user enables codec detour mode, LDAC parameter changes detour
 *   briefly through another codec (SBC -> aptX -> AAC) and return to LDAC.
 * - On stacks that do not report codecSpecific1 back (reporting 0), the target bitrate is
 *   re-confirmed once after settling on LDAC and remembered for this connection.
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

    /** Bitmask flags tracking which in-LDAC nudge dimensions have been tried for bitrate changes. */
    private static final int NUDGE_KIND_BITS = 1;
    private static final int NUDGE_KIND_RATE = 1 << 1;

    /** Stops a tug-of-war if the phone or headset keeps reverting the setting. */
    private static final int MAX_APPLIES = 8;
    /** How long a full detour (off LDAC and back) may take before it is abandoned. */
    private static final long DETOUR_TIMEOUT_MS = 15000;
    /** How long leaving LDAC for a detour codec may take before trying the next fallback codec. */
    private static final long DETOUR_LEAVE_TIMEOUT_MS = 2000;
    /** Minimum time to stay on the detour codec so slow SUSPEND+CLOSE+SETCONFIG+OPEN finishes without ABORT. */
    private static final long DETOUR_MIN_DWELL_MS = 1200;
    /** Delay after requesting a detour codec so AVDTP close/setconfig/open and AudioHAL settle cleanly. */
    private static final long DETOUR_CHECK_DELAY_MS = 1250;
    /** Check-back delay after requesting the return to LDAC before bitrate confirmation settles. */
    private static final long RETURN_CHECK_DELAY_MS = 500;
    /** How long a codec switch may take before issuing another request. */
    private static final long RETURN_SETTLE_MS = 3000;
    /** Brief settle delay after entering LDAC before sending the LDAC bitrate confirmation. */
    private static final long QUALITY_SETTLE_AFTER_SWITCH_MS = 450;
    /** Dwell time on an alternate sample rate during a bitrate-only nudge before restoring original rate. */
    private static final long NUDGE_RATE_DWELL_MS = 850;
    /** Dwell time on an alternate bit depth during a bitrate-only nudge (fallback if only 1 sample rate). */
    private static final long NUDGE_BIT_DWELL_MS = 550;
    /** How long a nudge step may take to leave the original parameter before trying the next fallback. */
    private static final long NUDGE_LEAVE_TIMEOUT_MS = 1200;
    /** Settle window for a direct in-LDAC rate/bit change before verifying or falling back to codec detour. */
    private static final long DIRECT_SETTLE_MS = 950;
    /** Check-back delay after a direct in-LDAC bit/restore change. */
    private static final long DIRECT_BIT_CHECK_DELAY_MS = 650;

    enum Outcome {
        APPLIED, ALREADY, DETOUR, NUDGE, WAITING, RATE_STUCK, UNSUPPORTED, NOT_READY, NO_PERMISSION, GAVE_UP, ERROR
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
                case NUDGE:
                    return context.getString(R.string.outcome_nudge, detail);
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
        boolean directPending;
        long directAt;
        boolean directTried;
        boolean nudging;
        long nudgeAt;
        boolean nudgeIsRate;
        int nudgeStepBits;
        int nudgeStepRate;
        int nudgeTriedKinds;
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

    /** Allow a fresh round of attempts, clearing any in-flight detour, nudge, or settle wait. */
    static void rearm(String address) {
        Session s = session(address);
        s.applies = 0;
        s.detourTriedMask = 0;
        s.detourCompleted = false;
        s.detouring = false;
        s.detourAt = 0;
        s.returnUntil = 0;
        s.ldacLandedAt = 0;
        s.directPending = false;
        s.directAt = 0;
        s.directTried = false;
        s.nudging = false;
        s.nudgeAt = 0;
        s.nudgeIsRate = false;
        s.nudgeStepBits = 0;
        s.nudgeStepRate = 0;
        s.nudgeTriedKinds = 0;
    }

    /** True until the requested switch back to LDAC is observed or times out. */
    static boolean isDetouring(String address) {
        return session(address).detouring;
    }

    /** True while mid-way through a brief bit-depth/sample-rate nudge to apply LDAC bitrate. */
    static boolean isNudging(String address) {
        return session(address).nudging;
    }

    /** True while any multi-step LDAC transition (codec detour, nudge, direct settle, quality confirm) is active. */
    static boolean isTransitioning(String address) {
        Session s = session(address);
        if (s.detouring || s.nudging || s.needsQualityApply) {
            return true;
        }
        if (s.directPending) {
            if (SystemClock.elapsedRealtime() - s.directAt < DIRECT_SETTLE_MS) {
                return true;
            }
            s.directPending = false;
        }
        return false;
    }

    /**
     * True if the next apply step will need a codec detour (leaving LDAC to SBC/aptX/AAC and
     * returning), so the caller can grab transient AudioFocus to pause playback cleanly first.
     */
    static boolean needsCodecDetour(BluetoothA2dp a2dp, BluetoothDevice device,
            Prefs.Target target, boolean useCodecDetour) {
        if (a2dp == null || device == null || target == null || !target.isLdac()) {
            return false;
        }
        Session s = session(device.getAddress());
        if (s.detouring || s.detourCompleted || s.nudging) {
            return false;
        }
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null || current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                return false;
            }
            if (detourCodec(status, s.detourTriedMask) < 0) {
                return false;
            }
            BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
            int capRate = ldac == null ? 0 : ldac.getSampleRate();
            int capBits = ldac == null ? 0 : ldac.getBitsPerSample();
            int wantedRate = pick(target.sampleRate, capRate, current.getSampleRate());
            int wantedBits = pick(target.bits, capBits, current.getBitsPerSample());
            boolean rateDiffers = current.getSampleRate() != wantedRate;
            boolean bitsDiffers = current.getBitsPerSample() != wantedBits;
            boolean qualityDiffers = effectiveQuality(current, s) != target.quality;

            if (useCodecDetour) {
                return rateDiffers || bitsDiffers || qualityDiffers;
            }

            long now = SystemClock.elapsedRealtime();
            if (s.directPending && now - s.directAt < DIRECT_SETTLE_MS) {
                return false;
            }
            // Direct mode only falls back to codec detour when direct rate/bit reconfig failed,
            // or when a bitrate-only change has no available sample-rate or bit-depth nudge option.
            if ((rateDiffers || bitsDiffers) && s.directTried) {
                return true;
            }
            if (!rateDiffers && !bitsDiffers && qualityDiffers) {
                return nextNudgeStep(ldac, current, s.nudgeTriedKinds) == null;
            }
            return false;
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
            Prefs.Target target, boolean useCodecDetour) {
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
            return applyLdac(context, a2dp, device, status, current, target, useCodecDetour, s, now);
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
        s.detourTriedMask = 0;
        s.detourCompleted = false;
        s.detourAt = 0;
        s.nudging = false;
        s.directPending = false;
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

    private static final class NudgeStep {
        final int kind;
        final int rate;
        final int bits;

        NudgeStep(int kind, int rate, int bits) {
            this.kind = kind;
            this.rate = rate;
            this.bits = bits;
        }
    }

    /**
     * Picks an in-LDAC alternate sample rate (preferred: clean AVDT_Suspend + AVDT_Reconfig with
     * minimal audio noise) or alternate bit depth (fallback if only one sample rate is supported)
     * to briefly step onto so Samsung's A2dpCodecConfig forwards codecSpecific1 to native.
     */
    private static NudgeStep nextNudgeStep(BluetoothCodecConfig ldac,
            BluetoothCodecConfig current, int triedKinds) {
        if (ldac == null || current == null) {
            return null;
        }
        int curRate = current.getSampleRate();
        int curBits = current.getBitsPerSample();

        if ((triedKinds & NUDGE_KIND_RATE) == 0) {
            int altRate = alternateRate(ldac.getSampleRate(), curRate);
            if (altRate != 0) {
                return new NudgeStep(NUDGE_KIND_RATE, altRate, curBits);
            }
        }
        if ((triedKinds & NUDGE_KIND_BITS) == 0) {
            int altBits = alternateBits(ldac.getBitsPerSample(), curBits);
            if (altBits != 0) {
                return new NudgeStep(NUDGE_KIND_BITS, curRate, altBits);
            }
        }
        return null;
    }

    private static int alternateBits(int supportedMask, int currentBits) {
        int[] candidates;
        if (currentBits == BluetoothCodecConfig.BITS_PER_SAMPLE_32) {
            candidates = new int[] {
                    BluetoothCodecConfig.BITS_PER_SAMPLE_24,
                    BluetoothCodecConfig.BITS_PER_SAMPLE_16
            };
        } else if (currentBits == BluetoothCodecConfig.BITS_PER_SAMPLE_24) {
            candidates = new int[] {
                    BluetoothCodecConfig.BITS_PER_SAMPLE_32,
                    BluetoothCodecConfig.BITS_PER_SAMPLE_16
            };
        } else {
            candidates = new int[] {
                    BluetoothCodecConfig.BITS_PER_SAMPLE_24,
                    BluetoothCodecConfig.BITS_PER_SAMPLE_32
            };
        }
        for (int bits : candidates) {
            if (bits != currentBits && (supportedMask & bits) != 0) {
                return bits;
            }
        }
        return 0;
    }

    private static int alternateRate(int supportedMask, int currentRate) {
        int[] candidates;
        if (currentRate == BluetoothCodecConfig.SAMPLE_RATE_48000) {
            candidates = new int[] {
                    BluetoothCodecConfig.SAMPLE_RATE_96000,
                    BluetoothCodecConfig.SAMPLE_RATE_44100,
                    BluetoothCodecConfig.SAMPLE_RATE_88200
            };
        } else if (currentRate == BluetoothCodecConfig.SAMPLE_RATE_44100) {
            candidates = new int[] {
                    BluetoothCodecConfig.SAMPLE_RATE_88200,
                    BluetoothCodecConfig.SAMPLE_RATE_48000,
                    BluetoothCodecConfig.SAMPLE_RATE_96000
            };
        } else if (currentRate == BluetoothCodecConfig.SAMPLE_RATE_88200) {
            candidates = new int[] {
                    BluetoothCodecConfig.SAMPLE_RATE_44100,
                    BluetoothCodecConfig.SAMPLE_RATE_48000,
                    BluetoothCodecConfig.SAMPLE_RATE_96000
            };
        } else {
            candidates = new int[] {
                    BluetoothCodecConfig.SAMPLE_RATE_48000,
                    BluetoothCodecConfig.SAMPLE_RATE_44100,
                    BluetoothCodecConfig.SAMPLE_RATE_88200
            };
        }
        for (int rate : candidates) {
            if (rate != currentRate && (supportedMask & rate) != 0) {
                return rate;
            }
        }
        return 0;
    }

    private static Result applyLdac(Context context, BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, BluetoothCodecConfig current,
            Prefs.Target target, boolean useCodecDetour, Session s, long now)
            throws ReflectiveOperationException {
        BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
        int quality = target.quality;
        boolean detourLive = s.detouring && now - s.detourAt < DETOUR_TIMEOUT_MS;

        if (current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            s.nudging = false;
            s.directPending = false;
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
            // If the stack reports codecSpecific1 == 0 after landing (legacy behavior),
            // needsQualityApply re-confirms bitrate once LDAC settles.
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
        int capBits = ldac == null ? 0 : ldac.getBitsPerSample();
        int rate = pick(target.sampleRate, capRate, current.getSampleRate());
        int bits = pick(target.bits, capBits, current.getBitsPerSample());
        int channel = pick(BluetoothCodecConfig.CHANNEL_MODE_STEREO,
                ldac == null ? 0 : ldac.getChannelMode(), current.getChannelMode());

        // When returning to LDAC on stacks that already report the requested codecSpecific1,
        // skip the extra 450ms bitrate confirmation call. If it still reports 0 or a stale value,
        // keep needsQualityApply true so one confirmation call syncs Samsung's Java cache too.
        if (s.needsQualityApply && current.getCodecSpecific1() == quality) {
            s.lastQuality = quality;
            s.needsQualityApply = false;
            s.ldacLandedAt = 0;
        }

        // Complete step 2 of an in-LDAC bitrate nudge: confirm the alternate sample rate (or
        // bit depth) actually took effect and settled before restoring the target rate/bits.
        if (s.nudging) {
            boolean rateNudge = s.nudgeIsRate;
            long minDwell = rateNudge ? NUDGE_RATE_DWELL_MS : NUDGE_BIT_DWELL_MS;
            long nudgeElapsed = now - s.nudgeAt;
            boolean arrivedAtNudge = rateNudge
                    ? current.getSampleRate() == s.nudgeStepRate
                    : current.getBitsPerSample() == s.nudgeStepBits;
            if (!arrivedAtNudge) {
                if (nudgeElapsed < NUDGE_LEAVE_TIMEOUT_MS) {
                    return new Result(Outcome.WAITING, "",
                            Math.min(300L, (NUDGE_LEAVE_TIMEOUT_MS - nudgeElapsed) + 50L));
                }
                // Alternate parameter was ignored; abandon this nudge kind and try the next fallback.
                s.nudging = false;
                s.nudgeAt = 0;
                if (nextNudgeStep(ldac, current, s.nudgeTriedKinds) == null) {
                    // Next fallback is a full codec detour: yield once so LockService can grab
                    // transient AudioFocus before leaving LDAC.
                    return new Result(Outcome.WAITING, "", 50L);
                }
            } else {
                if (nudgeElapsed < minDwell) {
                    return new Result(Outcome.WAITING, "", (minDwell - nudgeElapsed) + 50L);
                }
                if (s.applies >= MAX_APPLIES) {
                    s.nudging = false;
                    return new Result(Outcome.GAVE_UP, describe(context, current, s.lastQuality));
                }
                BluetoothCodecConfig restoreReq = ldacConfig(rate, bits, channel, quality);
                setPreference(a2dp, device, restoreReq);
                s.nudging = false;
                s.nudgeAt = 0;
                s.directPending = true;
                s.directAt = now;
                s.applies++;
                s.lastQuality = quality;
                s.needsQualityApply = false;
                s.ldacLandedAt = 0;
                return new Result(Outcome.APPLIED, describe(context, restoreReq, 0),
                        rateNudge ? (DIRECT_SETTLE_MS + 50L) : DIRECT_BIT_CHECK_DELAY_MS);
            }
        }

        boolean rateDiffers = current.getSampleRate() != rate;
        boolean bitsDiffers = current.getBitsPerSample() != bits;
        boolean qualityDiffers = effectiveQuality(current, s) != quality;

        if (s.directPending) {
            if (!rateDiffers && !bitsDiffers && !qualityDiffers) {
                s.directPending = false;
            } else {
                long directElapsed = now - s.directAt;
                if (directElapsed < DIRECT_SETTLE_MS) {
                    return new Result(Outcome.WAITING, "", (DIRECT_SETTLE_MS - directElapsed) + 50L);
                }
                s.directPending = false;
            }
        }

        boolean rateStuck = false;
        if (rateDiffers && s.detourCompleted) {
            // A full detour already returned to LDAC without changing rate; keep what the device insists on.
            rateStuck = true;
            rate = current.getSampleRate();
            rateDiffers = false;
        }
        boolean anyParamDiffers = rateDiffers || bitsDiffers || qualityDiffers;
        boolean same = !anyParamDiffers && !s.needsQualityApply;
        if (same) {
            return new Result(rateStuck ? Outcome.RATE_STUCK : Outcome.ALREADY,
                    describe(context, current, s.lastQuality));
        }
        if (s.applies >= MAX_APPLIES) {
            return new Result(Outcome.GAVE_UP, describe(context, current, s.lastQuality));
        }

        // Mode 1: Codec detour mode enabled — any LDAC change (rate, bits, or bitrate) detours
        // through another codec (SBC -> aptX -> AAC) and returns with all target values at once.
        if (useCodecDetour && anyParamDiffers && !s.detourCompleted) {
            Result detour = startCodecDetour(context, a2dp, device, status, s, now);
            if (detour != null) {
                return detour;
            }
        }

        // Mode 2: Default direct mode — sample rate and bit depth apply directly in-place on LDAC
        // (with automatic codec detour fallback if a legacy device ignores direct sample-rate reconfig).
        // A bitrate-only change nudges bit depth (or sample rate) briefly so Samsung's A2dpCodecConfig
        // forwards codecSpecific1 to the native LDAC encoder instead of dropping it as "codec not changed."
        if (!useCodecDetour && anyParamDiffers) {
            if ((rateDiffers || bitsDiffers) && s.directTried && !s.detourCompleted) {
                Result detour = startCodecDetour(context, a2dp, device, status, s, now);
                if (detour != null) {
                    return detour;
                }
            }
            if (!rateDiffers && !bitsDiffers && qualityDiffers) {
                NudgeStep step = nextNudgeStep(ldac, current, s.nudgeTriedKinds);
                if (step != null) {
                    // Sync Samsung's Java-side LDAC CodecSpecific1 cache first (1ms no-op on native),
                    // then nudge sample rate (or bit depth) so native updates the encoder AND Java
                    // reports the new codecSpecific1 instead of overwriting it with the stale cached value.
                    syncSamsungQualityCache(a2dp, device, current, quality);
                    BluetoothCodecConfig nudgeReq = ldacConfig(step.rate, step.bits, channel, quality);
                    setPreference(a2dp, device, nudgeReq);
                    boolean rateNudge = step.kind == NUDGE_KIND_RATE;
                    s.nudging = true;
                    s.nudgeAt = now;
                    s.nudgeIsRate = rateNudge;
                    s.nudgeStepBits = step.bits;
                    s.nudgeStepRate = step.rate;
                    s.nudgeTriedKinds |= step.kind;
                    s.applies++;
                    s.lastQuality = quality;
                    s.needsQualityApply = false;
                    s.ldacLandedAt = 0;
                    String stepLabel = rateNudge ? rateLabel(context, step.rate) : bitsLabel(context, step.bits);
                    long delayMs = (rateNudge ? NUDGE_RATE_DWELL_MS : NUDGE_BIT_DWELL_MS) + 50L;
                    return new Result(Outcome.NUDGE, stepLabel, delayMs);
                }
                if (!s.detourCompleted) {
                    Result detour = startCodecDetour(context, a2dp, device, status, s, now);
                    if (detour != null) {
                        return detour;
                    }
                }
            }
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

        if ((rateDiffers || bitsDiffers) && qualityDiffers) {
            // Sync Samsung's Java-side LDAC CodecSpecific1 cache before the in-place rate/bits
            // change so getCodecStatus() reports the new quality alongside the new rate/bits.
            syncSamsungQualityCache(a2dp, device, current, quality);
        }
        BluetoothCodecConfig req = ldacConfig(rate, bits, channel, quality);
        setPreference(a2dp, device, req);
        if (useCodecDetour) {
            s.detourCompleted |= anyParamDiffers;
        } else {
            s.directPending = rateDiffers || bitsDiffers;
            s.directAt = now;
            s.directTried |= (rateDiffers || bitsDiffers);
        }
        s.applies++;
        s.lastQuality = quality;
        s.needsQualityApply = false;
        s.ldacLandedAt = 0;
        String desc = describe(context, req, 0);
        long checkDelay = rateDiffers ? (DIRECT_SETTLE_MS + 50L)
                : (bitsDiffers ? DIRECT_BIT_CHECK_DELAY_MS : 0L);
        return new Result(Outcome.APPLIED,
                confirmingQuality ? context.getString(R.string.bitrate_confirmed, desc) : desc,
                checkDelay);
    }

    private static Result startCodecDetour(Context context, BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, Session s, long now) throws ReflectiveOperationException {
        int other = detourCodec(status, s.detourTriedMask);
        if (other < 0) {
            return null;
        }
        // First half of the detour; the way back sets every target value at once.
        setPreference(a2dp, device, new BluetoothCodecConfig.Builder()
                .setCodecType(other)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .build());
        s.detourTriedMask |= capBit(other);
        s.detouring = true;
        s.detourAt = now;
        s.returnUntil = 0;
        s.nudging = false;
        s.directPending = false;
        s.applies++;
        s.lastQuality = 0;
        s.needsQualityApply = false;
        s.ldacLandedAt = 0;
        return new Result(Outcome.DETOUR, codecName(context, other), DETOUR_CHECK_DELAY_MS);
    }

    /**
     * Samsung's A2dpCodecConfig only updates its Java-side LDAC codecSpecific1 cache when
     * rate/bits match the current config (even though it returns "codec not changed." without
     * calling native). Sending that same-rate/bits call right before a bit/rate change keeps
     * getCodecStatus() in sync with the real native LDAC encoder.
     */
    private static void syncSamsungQualityCache(BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecConfig current, int quality) throws ReflectiveOperationException {
        if (current == null || current.getCodecSpecific1() == quality) {
            return;
        }
        BluetoothCodecConfig syncReq = ldacConfig(
                current.getSampleRate(),
                current.getBitsPerSample(),
                current.getChannelMode(),
                quality);
        setPreference(a2dp, device, syncReq);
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
