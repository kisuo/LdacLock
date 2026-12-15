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
import android.content.res.Configuration;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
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
 * A2DP codec changes and automatic LDAC discovery are skipped so they do not conflict with LC3.
 */
public class LockService extends Service {
    static final String ACTION_CONNECTED = "app.ldaclock.CONNECTED";
    static final String ACTION_DISCONNECTED = "app.ldaclock.DISCONNECTED";
    static final String ACTION_LE_AUDIO_CONNECTED = "app.ldaclock.LE_AUDIO_CONNECTED";
    static final String ACTION_LE_AUDIO_DISCONNECTED = "app.ldaclock.LE_AUDIO_DISCONNECTED";
    static final String ACTION_UNREGISTERED = "app.ldaclock.UNREGISTERED";
    /** The user asked to apply now to a device that is already connected. */
    static final String ACTION_APPLY = "app.ldaclock.APPLY";
    /** Syncs persistent watch state / notification when keepWatching is toggled in UI. */
    static final String ACTION_SYNC_WATCH = "app.ldaclock.SYNC_WATCH";
    /** Notification quick-switch actions. */
    static final String ACTION_QUICK_AAC = "app.ldaclock.QUICK_AAC";
    static final String ACTION_QUICK_APTX = "app.ldaclock.QUICK_APTX";
    static final String ACTION_QUICK_SBC = "app.ldaclock.QUICK_SBC";
    static final String ACTION_QUICK_LDAC_ABR = "app.ldaclock.QUICK_LDAC_ABR";
    static final String ACTION_QUICK_LDAC_990 = "app.ldaclock.QUICK_LDAC_990";
    /** Internal broadcast sent when prefs/logs/codec state changes from the service. */
    static final String ACTION_STATE_UPDATED = "app.ldaclock.STATE_UPDATED";

    static final String EXTRA_ADDRESS = "address";
    static final String EXTRA_IS_LE_AUDIO = "is_le_audio";
    static final String ACTION_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";

    /** True while the service is alive, so the receiver does not start it only to stop it. */
    static volatile boolean running;

    private static final String[] LEGACY_CHANNELS = {"lock", "lock_v2"};
    private static final String CHANNEL = "codec_info";
    private static final int NOTIFICATION_ID = 1;
    private static final long[] ATTEMPT_DELAYS_MS = {1500, 4000, 8000, 15000, 30000};
    private static final long CODEC_CHANGE_DEBOUNCE_MS = 700;
    private static final long DETOUR_RETURN_DELAY_MS = 600;
    private static final long WAITING_RETRY_MS = 1000;
    private static final long WATCH_MS = 45000;
    /** Right after connecting the phone is still negotiating; acting earlier wastes a change. */
    private static final long SETTLE_AFTER_CONNECT_MS = 1400;

    private static final int DISCOVERY_MAX_ATTEMPTS = 2;
    private static final long DISCOVERY_NOISE_MS = 500;
    private static final long DISCOVERY_WAIT_MS = 500;

    /** Transient audio focus timings used to pause playback cleanly during an LDAC sample-rate detour. */
    private static final long DETOUR_PAUSE_INITIAL_MS = 350;
    private static final long DETOUR_PAUSE_POLL_MS = 200;
    private static final long DETOUR_PAUSE_MAX_WAIT_MS = 1200;
    private static final long DETOUR_DEFERRED_POLL_MS = 2000;
    private static final long DETOUR_RESUME_DELAY_MS = 400;
    private static final long DETOUR_FOCUS_TIMEOUT_MS = 8000;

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
    private final Set<String> connectProbePending = new HashSet<>();
    /** Devices whose sample-rate detour was deferred because a playing app ignored audio focus loss. */
    private final Set<String> detourDeferredAddresses = new HashSet<>();
    private final Map<String, Object> retryTokens = new HashMap<>();
    private final Map<String, Runnable> pendingRetries = new HashMap<>();
    private final Runnable updateNotificationRunnable = this::updateNotification;
    private final Runnable releaseDetourFocusRunnable = this::releaseDetourAudioFocus;
    private final Runnable stopRunnable = this::stopSelf;

    private Prefs prefs;
    private NotificationManager notificationManager;
    private AudioManager audioManager;
    private AudioFocusRequest detourFocusRequest;
    private String detourFocusAddress;
    private long detourFocusRequestedAt;
    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private BluetoothLeAudio leAudio;
    private boolean receiverRegistered;
    private String pendingQuickAction;
    private String lastNotificationKey;

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = (BluetoothA2dp) proxy;
                if (pendingQuickAction != null) {
                    String action = pendingQuickAction;
                    pendingQuickAction = null;
                    handleQuickAction(action);
                    stopIfIdle();
                } else {
                    for (String address : new ArrayList<>(applies.keySet())) {
                        attempt(address);
                    }
                }
            } else if (profile == BluetoothProfile.LE_AUDIO) {
                leAudio = (BluetoothLeAudio) proxy;
                syncLeAudioStates();
                stopIfIdle();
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
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                    cancelAllDiscoveries();
                    cancelAllRetries();
                    releaseDetourAudioFocus();
                    detourDeferredAddresses.clear();
                    connectProbePending.clear();
                    applies.clear();
                    leAudioWatched.clear();
                    lastLogged.clear();
                    stopSelf();
                }
                return;
            }

            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);

            if (BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED.equals(action)) {
                if (device != null) {
                    int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                    String address = device.getAddress();
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        cancelDiscovery(address);
                        cancelRetries(address);
                        releaseDetourAudioFocusFor(address);
                        detourDeferredAddresses.remove(address);
                        connectProbePending.remove(address);
                        applies.remove(address);
                        if (Devices.isRegistered(LockService.this, address)) {
                            leAudioWatched.add(address);
                            logOnce(address, device, getString(R.string.log_le_audio_skip));
                        }
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        leAudioWatched.remove(address);
                    }
                    notifyUiUpdated();
                    updateNotification();
                    stopIfIdle();
                }
                return;
            }

            for (String address : new ArrayList<>(applies.keySet())) {
                if (device == null || address.equals(device.getAddress())) {
                    if (Codec.isDetouring(address)) {
                        // Do not keep pushing the detour return timer back on duplicate codec broadcasts.
                        if (!pendingRetries.containsKey(address)) {
                            scheduleSingleRetry(address, DETOUR_RETURN_DELAY_MS);
                        }
                    } else {
                        scheduleSingleRetry(address, CODEC_CHANGE_DEBOUNCE_MS);
                    }
                }
            }
            handler.removeCallbacks(updateNotificationRunnable);
            handler.postDelayed(updateNotificationRunnable, 300);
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

        ensureNotificationChannel();

        IntentFilter filter = new IntentFilter(ACTION_CODEC_CONFIG_CHANGED);
        filter.addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        registerReceiver(a2dpReceiver, filter, Context.RECEIVER_EXPORTED);
        receiverRegistered = true;

        if (adapter != null) {
            try {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.A2DP);
            } catch (SecurityException e) {
                prefs.log(getString(R.string.log_no_bt_permission_stop));
            }
            try {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.LE_AUDIO);
            } catch (RuntimeException e) {
                // Device or OS build without LE Audio support.
            }
        }
    }

    private void ensureNotificationChannel() {
        for (String legacy : LEGACY_CHANNELS) {
            notificationManager.deleteNotificationChannel(legacy);
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (notificationManager != null) {
            ensureNotificationChannel();
        }
        lastNotificationKey = null;
        updateNotification();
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
                    cancelRetries(address);
                    releaseDetourAudioFocusFor(address);
                    detourDeferredAddresses.remove(address);
                    connectProbePending.remove(address);
                    applies.remove(address);
                    leAudioWatched.add(address);
                    logOnce(address, device, getString(R.string.log_le_audio_skip));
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
                boolean connected = leAudio.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED;
                if (!connected) {
                    leAudioWatched.remove(device.getAddress());
                }
                return connected;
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
            detourDeferredAddresses.remove(address);
            if (connected) {
                cancelDiscovery(address);
                connectProbePending.add(address);
                leAudioWatched.remove(address);
                Codec.resetSession(address);
            } else {
                connectProbePending.remove(address);
                DiscoveryState existing = discoveries.get(address);
                // Re-run discovery on manual Apply if target is LDAC, or interrupt any active probe
                // so switching to an already-available non-LDAC codec happens immediately.
                if (prefs.targetFor(address).isLdac() || (existing != null && existing.active)) {
                    cancelDiscovery(address);
                }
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
            cancelRetries(address);
            releaseDetourAudioFocusFor(address);
            detourDeferredAddresses.remove(address);
            connectProbePending.remove(address);
            applies.remove(address);
            leAudioWatched.add(address);
            lastLogged.remove(address);
            if (adapter != null) {
                try {
                    BluetoothDevice device = adapter.getRemoteDevice(address);
                    logOnce(address, device, getString(R.string.log_le_audio_skip));
                } catch (RuntimeException ignored) {
                    prefs.log(getString(R.string.log_le_audio_skip));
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
            cancelRetries(address);
            releaseDetourAudioFocusFor(address);
            detourDeferredAddresses.remove(address);
            connectProbePending.remove(address);
            applies.remove(address);
            lastLogged.remove(address);
        } else if (ACTION_LE_AUDIO_DISCONNECTED.equals(action) && address != null) {
            leAudioWatched.remove(address);
            lastLogged.remove(address);
            notifyUiUpdated();
        } else if (ACTION_UNREGISTERED.equals(action) && address != null) {
            cancelDiscovery(address);
            cancelRetries(address);
            releaseDetourAudioFocusFor(address);
            detourDeferredAddresses.remove(address);
            connectProbePending.remove(address);
            applies.remove(address);
            leAudioWatched.remove(address);
            lastLogged.remove(address);
            Codec.resetSession(address);
        } else if (ACTION_SYNC_WATCH.equals(action)) {
            if (prefs.keepWatching()) {
                if (address != null) {
                    boolean isLe = intent.getBooleanExtra(EXTRA_IS_LE_AUDIO, false);
                    if (!isLe && adapter != null) {
                        try {
                            isLe = isLeAudioConnected(adapter.getRemoteDevice(address));
                        } catch (RuntimeException ignored) {
                            // Ignore.
                        }
                    }
                    if (isLe) {
                        applies.remove(address);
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
                updateWatchTimer();
                updateNotification();
                return START_NOT_STICKY;
            }
            handleQuickAction(action);
            updateWatchTimer();
        }

        updateNotification();
        stopIfIdle();
        return START_NOT_STICKY;
    }

    private void stopIfIdle() {
        if (applies.isEmpty() && (!prefs.keepWatching() || leAudioWatched.isEmpty())) {
            stopSelf();
        }
    }

    private static boolean isQuickAction(String action) {
        return ACTION_QUICK_AAC.equals(action)
                || ACTION_QUICK_APTX.equals(action)
                || ACTION_QUICK_SBC.equals(action)
                || ACTION_QUICK_LDAC_ABR.equals(action)
                || ACTION_QUICK_LDAC_990.equals(action);
    }

    private static int codecForQuickAction(String action) {
        if (ACTION_QUICK_AAC.equals(action)) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC;
        }
        if (ACTION_QUICK_APTX.equals(action)) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX;
        }
        if (ACTION_QUICK_SBC.equals(action)) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC;
        }
        return BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC;
    }

    private Object retryToken(String address) {
        Object token = retryTokens.get(address);
        if (token == null) {
            token = new Object();
            retryTokens.put(address, token);
        }
        return token;
    }

    private void scheduleRetries(String address) {
        cancelScheduledRetries(address);
        Object token = retryToken(address);
        for (long delay : ATTEMPT_DELAYS_MS) {
            handler.postDelayed(() -> attempt(address), token, delay);
        }
    }

    private void cancelScheduledRetries(String address) {
        Object token = retryTokens.get(address);
        if (token != null) {
            handler.removeCallbacksAndMessages(token);
        }
    }

    private void scheduleSingleRetry(String address, long delayMs) {
        cancelPendingRetry(address);
        Runnable task = () -> {
            pendingRetries.remove(address);
            attempt(address);
        };
        pendingRetries.put(address, task);
        handler.postDelayed(task, delayMs);
    }

    private void cancelPendingRetry(String address) {
        Runnable prev = pendingRetries.remove(address);
        if (prev != null) {
            handler.removeCallbacks(prev);
        }
    }

    private void cancelRetries(String address) {
        cancelPendingRetry(address);
        Object token = retryTokens.remove(address);
        if (token != null) {
            handler.removeCallbacksAndMessages(token);
        }
    }

    private void cancelAllRetries() {
        for (Runnable prev : pendingRetries.values()) {
            handler.removeCallbacks(prev);
        }
        pendingRetries.clear();
        for (Object token : retryTokens.values()) {
            handler.removeCallbacksAndMessages(token);
        }
        retryTokens.clear();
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
                prefs.log(getString(R.string.log_quick_le_audio_hint));
            } else {
                prefs.log(getString(R.string.log_quick_no_device));
            }
            notifyUiUpdated();
            return;
        }

        for (BluetoothDevice device : targets) {
            String address = device.getAddress();
            if (isLeAudioConnected(device)) {
                prefs.log(getString(R.string.log_quick_le_audio_skip, Devices.name(device)));
                continue;
            }
            Prefs.Target oldTarget = prefs.targetFor(address);
            int wantedCodec = codecForQuickAction(action);

            if (!Codec.supports(a2dp, device, wantedCodec)) {
                prefs.log(getString(R.string.log_codec_unsupported_short,
                        Devices.name(device), Codec.codecName(this, wantedCodec)));
                continue;
            }

            Prefs.Target newTarget;
            if (wantedCodec != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                // Keep the device's saved LDAC rate/bits so switching back restores them.
                newTarget = new Prefs.Target(
                        wantedCodec,
                        oldTarget.sampleRate,
                        oldTarget.bits,
                        oldTarget.quality);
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
                        quality);
            }

            prefs.setDeviceTarget(address, newTarget);
            detourDeferredAddresses.remove(address);
            connectProbePending.remove(address);
            DiscoveryState existing = discoveries.get(address);
            if (existing != null && existing.active) {
                cancelDiscovery(address);
            }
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
            prefs.log(getString(R.string.log_no_bt_permission_quick));
        }
        return out;
    }

    private void enterForeground() {
        NotificationSpec spec = buildNotificationSpec();
        try {
            startForeground(NOTIFICATION_ID, buildNotification(spec),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            lastNotificationKey = spec.key;
        } catch (RuntimeException e) {
            // Without foreground status the work below still runs while the process lives.
            prefs.log(getString(R.string.log_foreground_failed, e.toString()));
        }
    }

    private void updateNotification() {
        if (!running || notificationManager == null) {
            return;
        }
        NotificationSpec spec = buildNotificationSpec();
        if (spec.key.equals(lastNotificationKey)) {
            return;
        }
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(spec));
            lastNotificationKey = spec.key;
        } catch (RuntimeException e) {
            // Ignore notification update errors when POST_NOTIFICATIONS is revoked.
        }
    }

    private static final class QuickButton {
        final String label;
        final String action;
        final int requestCode;
        final boolean opensBluetoothSettings;

        QuickButton(String label, String action, int requestCode, boolean opensBluetoothSettings) {
            this.label = label;
            this.action = action;
            this.requestCode = requestCode;
            this.opensBluetoothSettings = opensBluetoothSettings;
        }
    }

    private static final class NotificationSpec {
        final String title;
        final String text;
        final List<QuickButton> buttons;
        final String key;

        NotificationSpec(String title, String text, List<QuickButton> buttons) {
            this.title = title;
            this.text = text;
            this.buttons = buttons;
            StringBuilder sb = new StringBuilder();
            sb.append(title).append('\n').append(text == null ? "" : text);
            for (QuickButton b : buttons) {
                sb.append('|').append(b.action).append(':').append(b.label);
            }
            this.key = sb.toString();
        }
    }

    private NotificationSpec buildNotificationSpec() {
        NotificationStatus status = buildNotificationStatus();
        String title = status != null ? status.deviceName : getString(R.string.notification_title);
        String text = status != null ? status.codecInfo : null;
        List<QuickButton> buttons = buildNotificationButtons(status);
        return new NotificationSpec(title, text, buttons);
    }

    private List<QuickButton> buildNotificationButtons(NotificationStatus status) {
        List<QuickButton> out = new ArrayList<>();
        if (prefs == null || !prefs.keepWatching()) {
            return out;
        }
        if (!hasAnyA2dpActive() && !leAudioWatched.isEmpty()) {
            out.add(new QuickButton(getString(R.string.btn_bt_settings), Settings.ACTION_BLUETOOTH_SETTINGS, 4, true));
            return out;
        }

        int mask = status != null ? Codec.supportedMask(a2dp, status.device) : 0;
        if (mask == 0) {
            // Capabilities not yet available: show default LDAC quick buttons until proxy settles.
            out.add(new QuickButton("AAC", ACTION_QUICK_AAC, 1, false));
            out.add(new QuickButton("LDAC ABR", ACTION_QUICK_LDAC_ABR, 2, false));
            out.add(new QuickButton("LDAC 990K", ACTION_QUICK_LDAC_990, 3, false));
            return out;
        }

        DiscoveryState ds = status.address != null ? discoveries.get(status.address) : null;
        boolean probingLdac = ds != null && ds.active;
        boolean hasLdac = (mask & Codec.CAP_LDAC) != 0 || probingLdac;
        boolean hasAac = (mask & Codec.CAP_AAC) != 0;
        boolean hasAptx = (mask & Codec.CAP_APTX) != 0;
        boolean hasSbc = (mask & Codec.CAP_SBC) != 0;

        if (hasLdac) {
            if (hasAac) {
                out.add(new QuickButton("AAC", ACTION_QUICK_AAC, 1, false));
            } else if (hasAptx) {
                out.add(new QuickButton("aptX", ACTION_QUICK_APTX, 5, false));
            } else if (hasSbc) {
                out.add(new QuickButton("SBC", ACTION_QUICK_SBC, 6, false));
            }
            out.add(new QuickButton("LDAC ABR", ACTION_QUICK_LDAC_ABR, 2, false));
            out.add(new QuickButton("LDAC 990K", ACTION_QUICK_LDAC_990, 3, false));
            return out;
        }

        // Non-LDAC device: offer only the codecs the device actually supports (if >= 2 to switch between).
        List<QuickButton> candidates = new ArrayList<>();
        if (hasAptx) {
            candidates.add(new QuickButton("aptX", ACTION_QUICK_APTX, 5, false));
        }
        if (hasAac) {
            candidates.add(new QuickButton("AAC", ACTION_QUICK_AAC, 1, false));
        }
        if (hasSbc) {
            candidates.add(new QuickButton("SBC", ACTION_QUICK_SBC, 6, false));
        }
        if (candidates.size() >= 2) {
            out.addAll(candidates);
        }
        return out;
    }

    private Notification buildNotification(NotificationSpec spec) {
        Intent launch = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(spec.title)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);

        if (spec.text != null) {
            builder.setContentText(spec.text);
        }

        for (QuickButton b : spec.buttons) {
            PendingIntent pi;
            if (b.opensBluetoothSettings) {
                Intent btSettings = new Intent(b.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                pi = PendingIntent.getActivity(
                        this, b.requestCode, btSettings, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            } else {
                pi = quickPendingIntent(b.action, b.requestCode);
            }
            builder.addAction(new Notification.Action.Builder((Icon) null, b.label, pi).build());
        }

        return builder.build();
    }

    private PendingIntent quickPendingIntent(String action, int requestCode) {
        Intent intent = new Intent(this, LockService.class).setAction(action);
        return PendingIntent.getForegroundService(
                this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static final class NotificationStatus {
        final BluetoothDevice device;
        final String address;
        final String deviceName;
        final String codecInfo;

        NotificationStatus(BluetoothDevice device, String address, String deviceName, String codecInfo) {
            this.device = device;
            this.address = address;
            this.deviceName = deviceName;
            this.codecInfo = codecInfo;
        }
    }

    private NotificationStatus buildNotificationStatus() {
        if (adapter == null) {
            return null;
        }
        if (a2dp != null) {
            for (String address : new ArrayList<>(applies.keySet())) {
                try {
                    BluetoothDevice device = adapter.getRemoteDevice(address);
                    if (isLeAudioConnected(device)) {
                        return new NotificationStatus(device, address, Devices.name(device), "LE Audio (LC3)");
                    }
                    if (a2dp.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                        String current = Codec.describeCurrent(this, a2dp, device);
                        return new NotificationStatus(
                                device,
                                address,
                                Devices.name(device),
                                current != null ? current : prefs.targetFor(address).describe(this));
                    }
                } catch (RuntimeException e) {
                    // Fall through to next device.
                }
            }
        }
        for (String address : new ArrayList<>(leAudioWatched)) {
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                return new NotificationStatus(device, address, Devices.name(device), "LE Audio (LC3)");
            } catch (RuntimeException e) {
                return new NotificationStatus(null, address, getString(R.string.notification_title), "LE Audio (LC3)");
            }
        }
        for (String address : new ArrayList<>(applies.keySet())) {
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                return new NotificationStatus(device, address, Devices.name(device), prefs.targetFor(address).describe(this));
            } catch (RuntimeException e) {
                return new NotificationStatus(
                        null, address, getString(R.string.notification_title), prefs.targetFor(address).describe(this));
            }
        }
        return null;
    }

    private boolean isMusicActive() {
        try {
            return audioManager != null && audioManager.isMusicActive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isAudioPlaying(BluetoothDevice device) {
        try {
            return (a2dp != null && device != null && a2dp.isA2dpPlaying(device))
                    || isMusicActive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void requestDetourAudioFocus(String address) {
        if (audioManager == null) {
            return;
        }
        handler.removeCallbacks(releaseDetourFocusRunnable);
        if (detourFocusRequest == null) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            detourFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusChange -> { }, handler)
                    .build();
            try {
                audioManager.requestAudioFocus(detourFocusRequest);
            } catch (RuntimeException ignored) {
                detourFocusRequest = null;
                return;
            }
        }
        detourFocusAddress = address;
        detourFocusRequestedAt = SystemClock.elapsedRealtime();
        handler.postDelayed(releaseDetourFocusRunnable, DETOUR_FOCUS_TIMEOUT_MS);
    }

    private void scheduleReleaseDetourAudioFocusFor(String address, long delayMs) {
        if (detourFocusRequest == null || !address.equals(detourFocusAddress)) {
            return;
        }
        handler.removeCallbacks(releaseDetourFocusRunnable);
        handler.postDelayed(releaseDetourFocusRunnable, delayMs);
    }

    private void releaseDetourAudioFocusFor(String address) {
        if (address != null && address.equals(detourFocusAddress)) {
            releaseDetourAudioFocus();
        }
    }

    private void releaseDetourAudioFocus() {
        handler.removeCallbacks(releaseDetourFocusRunnable);
        AudioFocusRequest req = detourFocusRequest;
        detourFocusRequest = null;
        detourFocusAddress = null;
        detourFocusRequestedAt = 0L;
        if (req != null && audioManager != null) {
            try {
                audioManager.abandonAudioFocusRequest(req);
            } catch (RuntimeException ignored) {
                // Ignore focus release errors.
            }
        }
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
                releaseDetourAudioFocusFor(address);
                detourDeferredAddresses.remove(address);
                logOnce(address, device, getString(R.string.log_le_audio_skip));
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

        // On connect (or whenever the requested codec / LDAC is absent), run auto discovery
        // (up to 2 attempts) so devices that reveal LDAC / AAC / SBC only after audio starts
        // expose all codecs first. Skip probing when manually applying an already-available non-LDAC codec.
        BluetoothCodecConfig current = Codec.currentConfig(a2dp, device);
        boolean shouldProbe = connectProbePending.contains(address)
                || target.isLdac()
                || !Codec.isCodecAvailable(a2dp, device, target.codecType);
        if (shouldProbe
                && !Codec.isDetouring(address)
                && current != null
                && !Codec.isCodecAvailable(a2dp, device, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)) {
            if (ds == null) {
                ds = new DiscoveryState();
                discoveries.put(address, ds);
            }
            if (!ds.exhausted) {
                startDiscoveryAttempt(address, device, ds);
                return;
            }
        }
        if (current != null) {
            connectProbePending.remove(address);
        }

        // Before an LDAC sample-rate detour while audio is actively playing, temporarily grab
        // exclusive transient audio focus so the media player pauses cleanly (preventing AudioHAL
        // StartStream retries from colliding with A2DP RECONFIG) and resumes once the switch settles.
        // If an app ignores focus loss (e.g. games or multi-sound), defer the detour safely instead
        // of risking an A2DP timeout disconnect, and auto-apply as soon as playback stops.
        if (Codec.needsSampleRateDetour(a2dp, device, target)) {
            boolean holdingHere = detourFocusRequest != null && address.equals(detourFocusAddress);
            if (!holdingHere && isAudioPlaying(device)) {
                if (detourDeferredAddresses.contains(address)) {
                    if (isMusicActive()) {
                        scheduleSingleRetry(address, DETOUR_DEFERRED_POLL_MS);
                        return;
                    }
                    detourDeferredAddresses.remove(address);
                } else {
                    requestDetourAudioFocus(address);
                    scheduleSingleRetry(address, DETOUR_PAUSE_INITIAL_MS);
                    return;
                }
            }
            if (holdingHere) {
                long elapsed = SystemClock.elapsedRealtime() - detourFocusRequestedAt;
                if (elapsed < DETOUR_PAUSE_INITIAL_MS
                        || (isMusicActive() && elapsed < DETOUR_PAUSE_MAX_WAIT_MS)) {
                    scheduleSingleRetry(address, DETOUR_PAUSE_POLL_MS);
                    return;
                }
                if (isMusicActive()) {
                    releaseDetourAudioFocusFor(address);
                    detourDeferredAddresses.add(address);
                    logOnce(address, device, getString(R.string.log_detour_deferred_playing));
                    scheduleSingleRetry(address, DETOUR_DEFERRED_POLL_MS);
                    updateNotification();
                    return;
                }
            }
        } else {
            detourDeferredAddresses.remove(address);
        }

        detourDeferredAddresses.remove(address);
        Codec.Result result = Codec.apply(this, a2dp, device, target);
        if (result.outcome == Codec.Outcome.UNSUPPORTED
                && target.isLdac()
                && ds != null
                && ds.exhausted) {
            releaseDetourAudioFocusFor(address);
            updateNotification();
            return;
        }

        boolean inFlight = Codec.isDetouring(address) || Codec.needsQualityConfirm(address);
        if (!inFlight) {
            scheduleReleaseDetourAudioFocusFor(address, DETOUR_RESUME_DELAY_MS);
        }

        if (result.outcome == Codec.Outcome.WAITING || result.outcome == Codec.Outcome.DETOUR
                || (result.outcome == Codec.Outcome.APPLIED && inFlight)) {
            long delay = result.retryDelayMs > 0 ? result.retryDelayMs : WAITING_RETRY_MS;
            scheduleSingleRetry(address, delay);
            if (result.outcome == Codec.Outcome.WAITING) {
                return;
            }
        }
        logOnce(address, device, result.message(this));
        updateNotification();
    }

    private void startDiscoveryAttempt(String address, BluetoothDevice device, DiscoveryState ds) {
        ds.active = true;
        ds.attempts++;
        final int attemptNo = ds.attempts;
        final String devName = Devices.name(device);

        boolean playing = isAudioPlaying(device);

        updateWatchTimer();
        if (playing) {
            prefs.log(getString(R.string.log_discovery_skip_playing,
                    devName, attemptNo, DISCOVERY_MAX_ATTEMPTS, DISCOVERY_WAIT_MS));
            notifyUiUpdated();
            handler.postDelayed(
                    () -> onDiscoveryWaitDone(address, ds, attemptNo), DISCOVERY_WAIT_MS);
            return;
        }

        prefs.log(getString(R.string.log_discovery_play_noise,
                devName, attemptNo, DISCOVERY_MAX_ATTEMPTS, DISCOVERY_NOISE_MS));
        notifyUiUpdated();

        new Thread(() -> {
            boolean played = NoiseProbe.playWhiteNoise(DISCOVERY_NOISE_MS, ds.cancelled);
            handler.post(() -> {
                if (ds.cancelled.get() || !running || !applies.containsKey(address)) {
                    ds.active = false;
                    return;
                }
                if (!played) {
                    prefs.log(getString(R.string.log_discovery_noise_failed,
                            devName, attemptNo, DISCOVERY_MAX_ATTEMPTS));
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
                logOnce(address, device, getString(R.string.log_le_audio_skip));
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

        String devName = Devices.name(device);
        if (Codec.isCodecAvailable(a2dp, device, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)) {
            ds.active = false;
            discoveries.remove(address);
            connectProbePending.remove(address);
            prefs.log(getString(R.string.log_discovery_found,
                    devName, attemptNo, DISCOVERY_MAX_ATTEMPTS));
            notifyUiUpdated();
            Codec.rearm(address, true);
            lastLogged.remove(address);
            attempt(address);
            scheduleRetries(address);
            return;
        }

        String current = Codec.describeCurrent(this, a2dp, device);
        String currentText = current == null ? getString(R.string.codec_unavailable) : current;
        String supported = Codec.describeSupported(this, a2dp, device);
        String supSuffix = supported != null ? getString(R.string.log_discovery_supported_suffix, supported) : "";
        if (attemptNo < DISCOVERY_MAX_ATTEMPTS) {
            prefs.log(getString(R.string.log_discovery_retry,
                    devName, attemptNo, DISCOVERY_MAX_ATTEMPTS, DISCOVERY_WAIT_MS, currentText, supSuffix));
            notifyUiUpdated();
            updateNotification();
            startDiscoveryAttempt(address, device, ds);
        } else {
            ds.active = false;
            ds.exhausted = true;
            connectProbePending.remove(address);
            prefs.log(getString(R.string.log_discovery_done,
                    devName, DISCOVERY_MAX_ATTEMPTS, DISCOVERY_MAX_ATTEMPTS, currentText, supSuffix));
            notifyUiUpdated();
            updateNotification();
            // Proceed to apply any non-LDAC target codec discovered during probing.
            if (!prefs.targetFor(address).isLdac()) {
                Codec.rearm(address, true);
                lastLogged.remove(address);
                attempt(address);
                scheduleRetries(address);
            }
        }
    }

    private void notifyUiUpdated() {
        sendBroadcast(new Intent(ACTION_STATE_UPDATED).setPackage(getPackageName()));
    }

    @Override
    public void onDestroy() {
        running = false;
        cancelAllDiscoveries();
        cancelAllRetries();
        releaseDetourAudioFocus();
        detourDeferredAddresses.clear();
        connectProbePending.clear();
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
