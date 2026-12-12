package app.ldaclock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothLeAudio;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs after a registered device connects (or while keepWatching is enabled) and pins the
 * device's configured A2DP codec parameters. When a device connects over LE Audio (LC3),
 * A2DP codec changes and LDAC Discovery Fix are skipped so they do not conflict with LC3.
 */
public class LockService extends Service {
    static final String ACTION_CONNECTED = "app.ldaclock.CONNECTED";
    static final String ACTION_DISCONNECTED = "app.ldaclock.DISCONNECTED";
    static final String ACTION_LE_AUDIO_CONNECTED = "app.ldaclock.LE_AUDIO_CONNECTED";
    static final String ACTION_LE_AUDIO_DISCONNECTED = "app.ldaclock.LE_AUDIO_DISCONNECTED";
    /** The user asked to apply now to a device that is already connected. */
    static final String ACTION_APPLY = "app.ldaclock.APPLY";
    /** Syncs persistent watch state / notification when keepWatching is toggled in UI. */
    static final String ACTION_SYNC_WATCH = "app.ldaclock.SYNC_WATCH";
    /** Notification quick-switch actions. */
    static final String ACTION_QUICK_AAC = "app.ldaclock.QUICK_AAC";
    static final String ACTION_QUICK_LDAC_ABR = "app.ldaclock.QUICK_LDAC_ABR";
    static final String ACTION_QUICK_LDAC_990 = "app.ldaclock.QUICK_LDAC_990";
    /** Internal broadcast sent when prefs/logs/codec state changes from the service. */
    static final String ACTION_STATE_UPDATED = "app.ldaclock.STATE_UPDATED";

    static final String EXTRA_ADDRESS = "address";
    static final String ACTION_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";

    /** True while the service is alive, so the receiver does not start it only to stop it. */
    static volatile boolean running;

    private static final String CHANNEL = "lock";
    private static final int NOTIFICATION_ID = 1;
    private static final long[] ATTEMPT_DELAYS_MS = {1500, 4000, 8000, 15000, 30000};
    private static final long CODEC_CHANGE_DEBOUNCE_MS = 700;
    private static final long DETOUR_RETURN_DELAY_MS = 200;
    private static final long WAITING_RETRY_MS = 1000;
    private static final long WATCH_MS = 45000;
    /** Right after connecting the phone is still negotiating; acting earlier wastes a change. */
    private static final long SETTLE_AFTER_CONNECT_MS = 1400;

    private static final int DISCOVERY_MAX_ATTEMPTS = 5;
    private static final long DISCOVERY_NOISE_MS = 500;
    private static final long DISCOVERY_WAIT_MS = 500;

    private static final class DiscoveryState {
        boolean active;
        int attempts;
        boolean exhausted;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Watched A2DP address → earliest time (elapsedRealtime) a change may be attempted. */
    private final Map<String, Long> applies = new HashMap<>();
    /** Watched addresses currently connected over LE Audio (LC3). */
    private final Set<String> leAudioWatched = new HashSet<>();
    private final Map<String, String> lastLogged = new HashMap<>();
    private final Map<String, DiscoveryState> discoveries = new HashMap<>();
    private final Runnable stopRunnable = this::stopSelf;

    private Prefs prefs;
    private NotificationManager notificationManager;
    private AudioManager audioManager;
    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private BluetoothLeAudio leAudio;
    private boolean receiverRegistered;
    private String pendingQuickAction;

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = (BluetoothA2dp) proxy;
                if (pendingQuickAction != null) {
                    String action = pendingQuickAction;
                    pendingQuickAction = null;
                    handleQuickAction(action);
                } else {
                    for (String address : new ArrayList<>(applies.keySet())) {
                        attempt(address);
                    }
                }
            } else if (profile == BluetoothProfile.LE_AUDIO) {
                leAudio = (BluetoothLeAudio) proxy;
                syncLeAudioStates();
            }
            updateNotification();
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = null;
            } else if (profile == BluetoothProfile.LE_AUDIO) {
                leAudio = null;
            }
        }
    };

    private final BroadcastReceiver a2dpReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);

            if (BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED.equals(action)) {
                if (device != null) {
                    int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                    String address = device.getAddress();
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        cancelDiscovery(address);
                        if (Devices.isRegistered(LockService.this, address)) {
                            leAudioWatched.add(address);
                            logOnce(address, device, "LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                        }
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        leAudioWatched.remove(address);
                    }
                    notifyUiUpdated();
                    updateNotification();
                }
                return;
            }

            if (BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED.equals(action)
                    && intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothA2dp.STATE_PLAYING) {
                if (device != null && applies.containsKey(device.getAddress())) {
                    Codec.playbackStarted(device.getAddress());
                }
                return;
            }
            for (String address : new ArrayList<>(applies.keySet())) {
                if (device == null || address.equals(device.getAddress())) {
                    // Mid-detour the device is off LDAC, so finish the way back quickly.
                    handler.postDelayed(() -> attempt(address), Codec.isDetouring(address)
                            ? DETOUR_RETURN_DELAY_MS : CODEC_CHANGE_DEBOUNCE_MS);
                }
            }
            handler.postDelayed(LockService.this::updateNotification, 300);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        prefs = new Prefs(this);
        notificationManager = getSystemService(NotificationManager.class);
        audioManager = getSystemService(AudioManager.class);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();

        notificationManager.createNotificationChannel(new NotificationChannel(
                CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW));

        IntentFilter filter = new IntentFilter(ACTION_CODEC_CONFIG_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
        filter.addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED);
        registerReceiver(a2dpReceiver, filter, Context.RECEIVER_EXPORTED);
        receiverRegistered = true;

        if (adapter != null) {
            try {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.A2DP);
            } catch (SecurityException e) {
                prefs.log("블루투스 권한이 없어 중단");
            }
            try {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.LE_AUDIO);
            } catch (RuntimeException e) {
                // Device or OS build without LE Audio support.
            }
        }
    }

    private void syncLeAudioStates() {
        if (leAudio == null || adapter == null) {
            return;
        }
        for (String address : new ArrayList<>(applies.keySet())) {
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                if (isLeAudioConnected(device)) {
                    cancelDiscovery(address);
                    leAudioWatched.add(address);
                    logOnce(address, device, "LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                }
            } catch (RuntimeException ignored) {
                // Ignore invalid address or permission failure.
            }
        }
    }

    private boolean isLeAudioConnected(BluetoothDevice device) {
        if (device == null) {
            return false;
        }
        if (leAudio != null) {
            try {
                if (leAudio.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Fall back to tracked set.
            }
        }
        return leAudioWatched.contains(device.getAddress());
    }

    private boolean hasAnyA2dpActive() {
        if (adapter == null) {
            return !applies.isEmpty() && leAudioWatched.isEmpty();
        }
        for (String address : new ArrayList<>(applies.keySet())) {
            if (!leAudioWatched.contains(address)) {
                try {
                    BluetoothDevice device = adapter.getRemoteDevice(address);
                    if (!isLeAudioConnected(device)) {
                        return true;
                    }
                } catch (RuntimeException e) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        enterForeground();
        String action = intent == null ? null : intent.getAction();
        String address = intent == null ? null : intent.getStringExtra(EXTRA_ADDRESS);

        boolean connected = ACTION_CONNECTED.equals(action);
        if ((connected || ACTION_APPLY.equals(action)) && address != null) {
            cancelDiscovery(address);
            if (connected) {
                Codec.resetSession(address);
            } else {
                Codec.rearm(address, true);
            }
            applies.put(address, SystemClock.elapsedRealtime()
                    + (connected ? SETTLE_AFTER_CONNECT_MS : 0));
            lastLogged.remove(address);
            if (!connected) {
                handler.post(() -> attempt(address));
            }
            scheduleRetries(address);
            updateWatchTimer();
        } else if (ACTION_LE_AUDIO_CONNECTED.equals(action) && address != null) {
            cancelDiscovery(address);
            leAudioWatched.add(address);
            lastLogged.remove(address);
            if (adapter != null) {
                try {
                    BluetoothDevice device = adapter.getRemoteDevice(address);
                    logOnce(address, device, "LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                } catch (RuntimeException ignored) {
                    prefs.log("LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                }
            }
            notifyUiUpdated();
            if (prefs.keepWatching()) {
                handler.removeCallbacks(stopRunnable);
            } else if (applies.isEmpty()) {
                // Not watching persistently and no A2DP work needed: stop cleanly.
                stopSelf();
                return START_NOT_STICKY;
            }
        } else if (ACTION_DISCONNECTED.equals(action) && address != null) {
            cancelDiscovery(address);
            applies.remove(address);
            lastLogged.remove(address);
        } else if (ACTION_LE_AUDIO_DISCONNECTED.equals(action) && address != null) {
            leAudioWatched.remove(address);
            lastLogged.remove(address);
            notifyUiUpdated();
        } else if (ACTION_SYNC_WATCH.equals(action)) {
            if (prefs.keepWatching()) {
                if (address != null) {
                    boolean isLe = false;
                    if (adapter != null) {
                        try {
                            isLe = isLeAudioConnected(adapter.getRemoteDevice(address));
                        } catch (RuntimeException ignored) {
                            // Ignore.
                        }
                    }
                    if (isLe) {
                        leAudioWatched.add(address);
                    } else if (!applies.containsKey(address)) {
                        applies.put(address, SystemClock.elapsedRealtime());
                    }
                }
                handler.removeCallbacks(stopRunnable);
                updateNotification();
            } else {
                stopSelf();
                return START_NOT_STICKY;
            }
        } else if (isQuickAction(action)) {
            if (a2dp == null) {
                pendingQuickAction = action;
            } else {
                handleQuickAction(action);
            }
            updateWatchTimer();
            updateNotification();
            return START_NOT_STICKY;
        }

        updateNotification();
        if (applies.isEmpty() && (!prefs.keepWatching() || leAudioWatched.isEmpty())) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private static boolean isQuickAction(String action) {
        return ACTION_QUICK_AAC.equals(action)
                || ACTION_QUICK_LDAC_ABR.equals(action)
                || ACTION_QUICK_LDAC_990.equals(action);
    }

    private void scheduleRetries(String address) {
        for (long delay : ATTEMPT_DELAYS_MS) {
            handler.postDelayed(() -> attempt(address), delay);
        }
    }

    private void updateWatchTimer() {
        handler.removeCallbacks(stopRunnable);
        if (!prefs.keepWatching()) {
            handler.postDelayed(stopRunnable, WATCH_MS);
        }
    }

    private void cancelDiscovery(String address) {
        DiscoveryState ds = discoveries.remove(address);
        if (ds != null) {
            ds.cancelled.set(true);
            ds.active = false;
        }
    }

    private void cancelAllDiscoveries() {
        for (DiscoveryState ds : discoveries.values()) {
            ds.cancelled.set(true);
            ds.active = false;
        }
        discoveries.clear();
    }

    private void logOnce(String address, BluetoothDevice device, String message) {
        if (!message.equals(lastLogged.get(address))) {
            lastLogged.put(address, message);
            prefs.log(Devices.name(device) + ": " + message);
            notifyUiUpdated();
        }
    }

    private void handleQuickAction(String action) {
        List<BluetoothDevice> targets = resolveQuickTargets();
        if (targets.isEmpty()) {
            if (!leAudioWatched.isEmpty()) {
                prefs.log("빠른 전환: LE Audio (LC3) 연결 중에는 블루투스 설정에서 LE 오디오를 꺼 주세요");
            } else {
                prefs.log("빠른 전환: 연결된 등록 기기가 없음");
            }
            notifyUiUpdated();
            return;
        }

        for (BluetoothDevice device : targets) {
            String address = device.getAddress();
            if (isLeAudioConnected(device)) {
                prefs.log(Devices.name(device) + ": LE Audio (LC3) 연결 중이라 A2DP 전환 건너뜀");
                continue;
            }
            Prefs.Target oldTarget = prefs.targetFor(address);
            int wantedCodec = ACTION_QUICK_AAC.equals(action)
                    ? BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC
                    : BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC;

            boolean allowViaDiscovery = wantedCodec == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC
                    && oldTarget.ldacDiscoveryFix;
            if (!allowViaDiscovery && !Codec.supports(a2dp, device, wantedCodec)) {
                prefs.log(Devices.name(device) + ": " + Codec.codecName(wantedCodec) + " 미지원");
                continue;
            }

            Prefs.Target newTarget;
            if (ACTION_QUICK_AAC.equals(action)) {
                // Keep the device's saved LDAC rate/bits and discovery-fix preference.
                newTarget = new Prefs.Target(
                        BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
                        oldTarget.sampleRate,
                        oldTarget.bits,
                        oldTarget.quality,
                        oldTarget.ldacDiscoveryFix);
            } else {
                int quality = ACTION_QUICK_LDAC_ABR.equals(action) ? Codec.Q_ABR : Codec.Q_990;
                int rate = oldTarget.sampleRate;
                int bits = oldTarget.bits;
                BluetoothCodecConfig current = Codec.currentConfig(a2dp, device);
                if (current != null && current.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                    if (current.getSampleRate() != BluetoothCodecConfig.SAMPLE_RATE_NONE) {
                        rate = current.getSampleRate();
                    }
                    if (current.getBitsPerSample() != BluetoothCodecConfig.BITS_PER_SAMPLE_NONE) {
                        bits = current.getBitsPerSample();
                    }
                }
                newTarget = new Prefs.Target(
                        BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC,
                        rate,
                        bits,
                        quality,
                        oldTarget.ldacDiscoveryFix);
            }

            cancelDiscovery(address);
            prefs.setDeviceTarget(address, newTarget);
            Codec.rearm(address, true);
            applies.put(address, SystemClock.elapsedRealtime());
            lastLogged.remove(address);
            attempt(address);
            scheduleRetries(address);
        }
        notifyUiUpdated();
        updateNotification();
    }

    private List<BluetoothDevice> resolveQuickTargets() {
        List<BluetoothDevice> out = new ArrayList<>();
        if (a2dp == null) {
            return out;
        }
        Map<String, Integer> registered = Devices.registered(this);
        try {
            for (BluetoothDevice device : a2dp.getConnectedDevices()) {
                if (registered.containsKey(device.getAddress().toUpperCase(Locale.US))) {
                    out.add(device);
                }
            }
        } catch (SecurityException e) {
            prefs.log("블루투스 권한이 없어 빠른 전환 불가");
        }
        return out;
    }

    private void enterForeground() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (RuntimeException e) {
            // Without foreground status the work below still runs while the process lives.
            prefs.log("포그라운드 전환 실패: " + e);
        }
    }

    private void updateNotification() {
        if (!running || notificationManager == null) {
            return;
        }
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification());
        } catch (RuntimeException e) {
            // Ignore notification update errors when POST_NOTIFICATIONS is revoked.
        }
    }

    private Notification buildNotification() {
        Intent launch = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notification_title))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);

        String summary = buildStatusSummary();
        if (summary != null) {
            builder.setContentText(summary);
        }

        if (prefs != null && prefs.keepWatching()) {
            if (!hasAnyA2dpActive() && !leAudioWatched.isEmpty()) {
                Intent btSettings = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent btIntent = PendingIntent.getActivity(
                        this, 4, btSettings, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                builder.addAction(new Notification.Action.Builder(
                        (Icon) null, "블루투스 설정", btIntent).build());
            } else {
                builder.addAction(new Notification.Action.Builder(
                        (Icon) null, "AAC", quickPendingIntent(ACTION_QUICK_AAC, 1)).build());
                builder.addAction(new Notification.Action.Builder(
                        (Icon) null, "LDAC ABR", quickPendingIntent(ACTION_QUICK_LDAC_ABR, 2)).build());
                builder.addAction(new Notification.Action.Builder(
                        (Icon) null, "LDAC 990K", quickPendingIntent(ACTION_QUICK_LDAC_990, 3)).build());
            }
        }

        return builder.build();
    }

    private PendingIntent quickPendingIntent(String action, int requestCode) {
        Intent intent = new Intent(this, LockService.class).setAction(action);
        return PendingIntent.getForegroundService(
                this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private String buildStatusSummary() {
        if (adapter == null) {
            return null;
        }
        if (a2dp != null) {
            for (String address : new ArrayList<>(applies.keySet())) {
                try {
                    BluetoothDevice device = adapter.getRemoteDevice(address);
                    if (isLeAudioConnected(device)) {
                        return Devices.name(device) + " · LE Audio (LC3)";
                    }
                    if (a2dp.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                        String current = Codec.describeCurrent(a2dp, device);
                        return Devices.name(device) + " · "
                                + (current != null ? current : prefs.targetFor(address).describe());
                    }
                } catch (RuntimeException e) {
                    // Fall through to next device.
                }
            }
        }
        for (String address : new ArrayList<>(leAudioWatched)) {
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                return Devices.name(device) + " · LE Audio (LC3)";
            } catch (RuntimeException e) {
                return "LE Audio (LC3)";
            }
        }
        for (String address : new ArrayList<>(applies.keySet())) {
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                return Devices.name(device) + " · " + prefs.targetFor(address).describe();
            } catch (RuntimeException e) {
                return prefs.targetFor(address).describe();
            }
        }
        return null;
    }

    private void attempt(String address) {
        DiscoveryState ds = discoveries.get(address);
        if (ds != null && ds.active) {
            return;
        }
        Long readyAt = applies.get(address);
        if (readyAt == null || a2dp == null || adapter == null
                || SystemClock.elapsedRealtime() < readyAt) {
            return;
        }
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
            if (isLeAudioConnected(device)) {
                cancelDiscovery(address);
                logOnce(address, device, "LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                updateNotification();
                return;
            }
            if (a2dp.getConnectionState(device) != BluetoothProfile.STATE_CONNECTED) {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }

        Prefs.Target target = prefs.targetFor(address);
        Codec.Result result = Codec.apply(a2dp, device, target, audioManager);
        if (result.outcome == Codec.Outcome.UNSUPPORTED
                && target.isLdac()
                && target.ldacDiscoveryFix) {
            if (ds == null) {
                ds = new DiscoveryState();
                discoveries.put(address, ds);
            }
            if (!ds.exhausted) {
                startDiscoveryAttempt(address, device, ds);
            }
            return;
        }

        if (result.outcome == Codec.Outcome.WAITING || result.outcome == Codec.Outcome.DETOUR
                || result.outcome == Codec.Outcome.PLAYING
                || (result.outcome == Codec.Outcome.APPLIED
                        && (Codec.isDetouring(address) || Codec.needsQualityConfirm(address)))) {
            handler.postDelayed(() -> attempt(address), WAITING_RETRY_MS);
            if (result.outcome == Codec.Outcome.WAITING) {
                return;
            }
        }
        logOnce(address, device, result.message());
        updateNotification();
    }

    private void startDiscoveryAttempt(String address, BluetoothDevice device, DiscoveryState ds) {
        ds.active = true;
        ds.attempts++;
        final int attemptNo = ds.attempts;
        final String devName = Devices.name(device);

        prefs.log(devName + ": LDAC Discovery Fix (" + attemptNo + "/" + DISCOVERY_MAX_ATTEMPTS
                + ") - 저볼륨 화이트 노이즈 " + DISCOVERY_NOISE_MS + "ms 재생");
        notifyUiUpdated();
        updateWatchTimer();

        new Thread(() -> {
            boolean played = NoiseProbe.playWhiteNoise(DISCOVERY_NOISE_MS, ds.cancelled);
            handler.post(() -> {
                if (ds.cancelled.get() || !running || !applies.containsKey(address)) {
                    ds.active = false;
                    return;
                }
                if (!played) {
                    prefs.log(devName + ": LDAC Discovery Fix (" + attemptNo + "/" + DISCOVERY_MAX_ATTEMPTS
                            + ") - 화이트 노이즈 재생 실패");
                    notifyUiUpdated();
                }
                handler.postDelayed(
                        () -> onDiscoveryWaitDone(address, ds, attemptNo), DISCOVERY_WAIT_MS);
            });
        }, "ldac-discovery").start();
    }

    private void onDiscoveryWaitDone(String address, DiscoveryState ds, int attemptNo) {
        if (ds.cancelled.get() || !running || !applies.containsKey(address)
                || a2dp == null || adapter == null) {
            ds.active = false;
            return;
        }
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
            if (isLeAudioConnected(device)) {
                ds.active = false;
                discoveries.remove(address);
                logOnce(address, device, "LE Audio (LC3) 연결 중 — A2DP 설정 건너뜀");
                updateNotification();
                return;
            }
            if (a2dp.getConnectionState(device) != BluetoothProfile.STATE_CONNECTED) {
                ds.active = false;
                return;
            }
        } catch (RuntimeException e) {
            ds.active = false;
            return;
        }

        Prefs.Target target = prefs.targetFor(address);
        if (!target.isLdac() || !target.ldacDiscoveryFix) {
            ds.active = false;
            return;
        }

        String devName = Devices.name(device);
        if (Codec.isCodecAvailable(a2dp, device, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)) {
            ds.active = false;
            discoveries.remove(address);
            prefs.log(devName + ": LDAC Discovery Fix (" + attemptNo + "/" + DISCOVERY_MAX_ATTEMPTS
                    + ") - LDAC 지원 확인됨, 설정 적용 시도");
            notifyUiUpdated();
            Codec.rearm(address, true);
            lastLogged.remove(address);
            attempt(address);
            scheduleRetries(address);
            return;
        }

        String current = Codec.describeCurrent(a2dp, device);
        String currentText = current == null ? "코덱 확인 불가" : current;
        if (attemptNo < DISCOVERY_MAX_ATTEMPTS) {
            prefs.log(devName + ": LDAC Discovery Fix (" + attemptNo + "/" + DISCOVERY_MAX_ATTEMPTS
                    + ") - " + DISCOVERY_WAIT_MS + "ms 대기 후에도 LDAC 미지원 (" + currentText + "), 재시도");
            notifyUiUpdated();
            startDiscoveryAttempt(address, device, ds);
        } else {
            ds.active = false;
            ds.exhausted = true;
            prefs.log(devName + ": LDAC Discovery Fix (" + DISCOVERY_MAX_ATTEMPTS + "/"
                    + DISCOVERY_MAX_ATTEMPTS + ") - LDAC 미지원으로 포기 (" + currentText + ")");
            notifyUiUpdated();
            updateNotification();
        }
    }

    private void notifyUiUpdated() {
        sendBroadcast(new Intent(ACTION_STATE_UPDATED).setPackage(getPackageName()));
    }

    @Override
    public void onDestroy() {
        running = false;
        cancelAllDiscoveries();
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            unregisterReceiver(a2dpReceiver);
        }
        if (adapter != null) {
            if (a2dp != null) {
                adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
            }
            if (leAudio != null) {
                adapter.closeProfileProxy(BluetoothProfile.LE_AUDIO, leAudio);
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
