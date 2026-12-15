package app.ldaclock;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.media.AudioManager;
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
    /** How long a detour through another codec may take before it is abandoned. */
    private static final long DETOUR_TIMEOUT_MS = 15000;
    /** How long a codec switch may take before issuing another request. */
    private static final long RETURN_SETTLE_MS = 3000;
    /** Brief settle delay after entering LDAC before sending the LDAC bitrate confirmation. */
    private static final long QUALITY_SETTLE_AFTER_SWITCH_MS = 600;
    private static final long QUIET_BEFORE_SWITCH_MS = 2000;

    enum Outcome {
        APPLIED, ALREADY, DETOUR, WAITING, PLAYING, RATE_STUCK, UNSUPPORTED, NOT_READY, NO_PERMISSION, GAVE_UP, ERROR
    }

    static final class Result {
        final Outcome outcome;
        final String detail;

        Result(Outcome outcome, String detail) {
            this.outcome = outcome;
            this.detail = detail;
        }

        String message() {
            switch (outcome) {
                case APPLIED:
                    return "설정 적용 → " + detail;
                case ALREADY:
                    return "목표 설정 유지 중 (" + detail + ")";
                case DETOUR:
                    return "샘플링 변경을 위해 " + detail + "로 잠깐 전환";
                case WAITING:
                    return "변경 반영 대기 중";
                case PLAYING:
                    return "음악 재생이 멈추면 샘플링 변경";
                case RATE_STUCK:
                    return "샘플링은 기기가 바꿔 주지 않음 (현재 " + detail + ")";
                case UNSUPPORTED:
                    return detail;
                case NOT_READY:
                    return "코덱 정보가 아직 없음";
                case NO_PERMISSION:
                    return "기기 등록이 필요함";
                case GAVE_UP:
                    return "설정이 계속 되돌아가서 중단 (현재 " + detail + ")";
                default:
                    return "오류: " + detail;
            }
        }
    }

    /** What this app has done to one device during its current connection. */
    private static final class Session {
        int applies;
        int lastQuality;
        boolean needsQualityApply;
        long ldacLandedAt;
        boolean detourUsed;
        boolean detouring;
        long detourAt;
        long returnUntil;
        long quietSince = -1;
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
        s.detourUsed = false;
        s.detouring = false;
        s.returnUntil = 0;
        s.ldacLandedAt = 0;
    }

    static void playbackStarted(String address) {
        session(address).quietSince = -1;
    }

    /** True until the requested switch back to LDAC is observed or times out. */
    static boolean isDetouring(String address) {
        return session(address).detouring;
    }

    /** True while waiting to re-confirm LDAC bitrate after switching from another codec. */
    static boolean needsQualityConfirm(String address) {
        return session(address).needsQualityApply;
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
    static String describeSupported(BluetoothA2dp a2dp, BluetoothDevice device) {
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
                    names.add(codecName(type));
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
    static Result apply(BluetoothA2dp a2dp, BluetoothDevice device, Prefs.Target target,
            AudioManager audioManager) {
        Session s = session(device.getAddress());
        long now = SystemClock.elapsedRealtime();
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null) {
                return new Result(Outcome.NOT_READY, "");
            }

            if (!target.isLdac()) {
                return applyNonLdac(a2dp, device, status, current, target, s, now);
            }
            return applyLdac(a2dp, device, status, current, target, audioManager, s, now);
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

    private static Result applyNonLdac(BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, BluetoothCodecConfig current,
            Prefs.Target target, Session s, long now) throws ReflectiveOperationException {
        s.detouring = false;
        if (current.getCodecType() == target.codecType) {
            s.returnUntil = 0;
            return new Result(Outcome.ALREADY, describe(current, 0));
        }
        if (now < s.returnUntil) {
            return new Result(Outcome.WAITING, "");
        }
        BluetoothCodecConfig cap = selectable(status, target.codecType);
        if (cap == null) {
            return new Result(Outcome.UNSUPPORTED,
                    codecName(target.codecType) + " 미지원 (현재 " + describe(current, s.lastQuality) + ")");
        }
        if (s.applies >= MAX_APPLIES) {
            return new Result(Outcome.GAVE_UP, describe(current, s.lastQuality));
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
        return new Result(Outcome.APPLIED, codecName(target.codecType));
    }

    private static Result applyLdac(BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecStatus status, BluetoothCodecConfig current,
            Prefs.Target target, AudioManager audioManager, Session s, long now)
            throws ReflectiveOperationException {
        BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
        int quality = target.quality;
        boolean detourLive = s.detouring && now - s.detourAt < DETOUR_TIMEOUT_MS;

        if (current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            if (now < s.returnUntil) {
                // Switch to LDAC was already requested and has not landed yet.
                return new Result(Outcome.WAITING, "");
            }
            if (ldac == null) {
                if (detourLive) {
                    return new Result(Outcome.WAITING, "");
                }
                s.detouring = false;
                return new Result(Outcome.UNSUPPORTED,
                        "LDAC 미지원 (현재 " + describe(current, 0) + ")");
            }
            if (s.applies >= MAX_APPLIES) {
                s.detouring = false;
                return new Result(Outcome.GAVE_UP, describe(current, 0));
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
            s.applies++;
            s.lastQuality = 0;
            s.needsQualityApply = true;
            s.ldacLandedAt = 0;
            return new Result(Outcome.APPLIED, describe(req, 0));
        }

        if (detourLive && s.returnUntil == 0) {
            return new Result(Outcome.WAITING, "");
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
        if (rateDiffers && s.detourUsed) {
            // The rate change was already tried this round; keep what the device insists on.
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
                    describe(current, s.lastQuality));
        }
        if (s.applies >= MAX_APPLIES) {
            return new Result(Outcome.GAVE_UP, describe(current, s.lastQuality));
        }

        if (rateDiffers) {
            // Music can already be playing on the phone before A2DP reports it.
            if (a2dp.isA2dpPlaying(device) || audioManager.isMusicActive()) {
                s.quietSince = -1;
                return new Result(Outcome.PLAYING, "");
            }
            if (s.quietSince < 0) {
                s.quietSince = now;
            }
            if (now - s.quietSince < QUIET_BEFORE_SWITCH_MS) {
                return new Result(Outcome.WAITING, "");
            }
            int other = detourCodec(status);
            if (other >= 0) {
                // First half of the detour; the way back sets every value at once.
                setPreference(a2dp, device, new BluetoothCodecConfig.Builder()
                        .setCodecType(other)
                        .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                        .build());
                s.detourUsed = true;
                s.detouring = true;
                s.detourAt = now;
                s.applies++;
                s.lastQuality = 0;
                s.needsQualityApply = false;
                s.ldacLandedAt = 0;
                return new Result(Outcome.DETOUR, codecName(other));
            }
            // No other codec to step onto: ask directly and accept what the stack does.
        }

        boolean confirmingQuality = s.needsQualityApply;
        if (confirmingQuality) {
            if (s.ldacLandedAt == 0) {
                s.ldacLandedAt = now;
            }
            if (now - s.ldacLandedAt < QUALITY_SETTLE_AFTER_SWITCH_MS) {
                return new Result(Outcome.WAITING, "");
            }
        }

        BluetoothCodecConfig req = ldacConfig(rate, bits, channel, quality);
        setPreference(a2dp, device, req);
        s.detourUsed |= rateDiffers;
        s.applies++;
        s.lastQuality = quality;
        s.needsQualityApply = false;
        s.ldacLandedAt = 0;
        String desc = describe(req, 0);
        return new Result(Outcome.APPLIED, confirmingQuality ? desc + " (비트레이트 확정)" : desc);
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

    /** A codec both sides support to step onto briefly, or -1 if there is none. */
    private static int detourCodec(BluetoothCodecStatus status) {
        if (selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC) != null) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC;
        }
        if (selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) != null) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC;
        }
        return -1;
    }

    /** Human-readable current codec for the device list, or null if it cannot be read. */
    static String describeCurrent(BluetoothA2dp a2dp, BluetoothDevice device) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            return current == null ? null : describe(current, session(device.getAddress()).lastQuality);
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
        long reported = current.getCodecSpecific1();
        if (reported != 0) {
            return reported;
        }
        return s.lastQuality != 0 ? s.lastQuality : Q_ABR;
    }

    /** @param knownQuality quality to show when the config itself reports 0, or 0 if unknown */
    static String describe(BluetoothCodecConfig c, int knownQuality) {
        StringBuilder sb = new StringBuilder(codecName(c.getCodecType()));
        sb.append(" · ").append(rateLabel(c.getSampleRate()));
        sb.append(" · ").append(bitsLabel(c.getBitsPerSample()));
        if (c.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            long quality = c.getCodecSpecific1() != 0 ? c.getCodecSpecific1() : knownQuality;
            sb.append(" · ").append(qualityLabel(quality));
        }
        return sb.toString();
    }

    static String codecName(int type) {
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
                return "코덱#" + type;
        }
    }

    static String rateLabel(int rate) {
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
                return "기본 샘플링";
        }
    }

    static String bitsLabel(int bits) {
        switch (bits) {
            case BluetoothCodecConfig.BITS_PER_SAMPLE_16:
                return "16bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_24:
                return "24bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_32:
                return "32bit";
            default:
                return "기본 비트";
        }
    }

    static String qualityLabel(long quality) {
        if (quality == Q_990) {
            return "990kbps";
        } else if (quality == Q_660) {
            return "660kbps";
        } else if (quality == Q_330) {
            return "330kbps";
        }
        return "ABR(가변)";
    }
}
