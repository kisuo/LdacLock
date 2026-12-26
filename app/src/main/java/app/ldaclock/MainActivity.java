package app.ldaclock;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothLeAudio;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_ASSOCIATE = 2;
    /** Boolean launch extra: apply to connected devices as soon as the app opens. */
    private static final String EXTRA_APPLY = "apply";
    /** Short hold window after clicking Apply so detour/settle doesn't flicker top spinners. */
    private static final long APPLY_HOLD_MS = 5500L;

    private static final String[] CODEC_LABELS = {"LDAC", "AAC", "aptX", "SBC"};
    private static final int[] CODEC_VALUES = {
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC,
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX,
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC};

    private static final String[] RATE_LABELS = {"44.1kHz", "48kHz", "88.2kHz", "96kHz"};
    private static final int[] RATE_VALUES = {
            BluetoothCodecConfig.SAMPLE_RATE_44100, BluetoothCodecConfig.SAMPLE_RATE_48000,
            BluetoothCodecConfig.SAMPLE_RATE_88200, BluetoothCodecConfig.SAMPLE_RATE_96000};
    private static final String[] BITS_LABELS = {"16bit", "24bit", "32bit"};
    private static final int[] BITS_VALUES = {
            BluetoothCodecConfig.BITS_PER_SAMPLE_16, BluetoothCodecConfig.BITS_PER_SAMPLE_24,
            BluetoothCodecConfig.BITS_PER_SAMPLE_32};
    private static final int[] QUALITY_VALUES = {Codec.Q_990, Codec.Q_660, Codec.Q_330, Codec.Q_ABR};
    private String[] qualityLabels;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = this::refresh;
    private final Runnable applyingExpiryRunnable = this::refresh;

    private Prefs prefs;
    private BluetoothAdapter adapter;
    private CompanionDeviceManager cdm;
    private BluetoothA2dp a2dp;
    private BluetoothLeAudio leAudio;
    private boolean receiverRegistered;
    /** Set when launched with the "apply" extra, e.g. from an automation app or adb. */
    private boolean applyWhenReady;

    /** Currently selected connected registered device shown in the top editor. */
    private String selectedActiveAddress;
    private String pendingRegisterAddress;
    private Runnable pendingRegisterApply;
    private final List<BluetoothDevice> activeConnectedDevices = new ArrayList<>();
    private String[] activeDevicePickerNames;
    private boolean bindingActiveControls;
    /** Dynamic codec choices currently loaded into the top codec spinner. */
    private int[] activeCodecValues = CODEC_VALUES;
    /** Current active (baseline) values shown in the top editor for selectedActiveAddress. */
    private int baselineCodec;
    private int baselineRate;
    private int baselineBits;
    private int baselineQuality;
    /** True while the user has unapplied spinner edits in the top editor. */
    private boolean draftDirty;
    private String draftAddress;
    /** Pending apply target held briefly while A2DP detour / bitrate confirmation completes. */
    private String applyingAddress;
    private Prefs.Target applyingTarget;
    private long applyingUntilMs;

    private TextView activeDeviceEmpty;
    private View activeControls;
    private View activeDevicePickerRow;
    private Spinner activeDevicePicker;
    private TextView activeDeviceName;
    private TextView activeDeviceStatus;
    private View leAudioBanner;
    private View activeA2dpControls;
    private Button applyButton;
    private Button cancelButton;
    private Spinner codecSpinner;
    private View ldacOptions;
    private Spinner rateSpinner;
    private Spinner bitsSpinner;
    private Spinner qualitySpinner;
    private LinearLayout deviceList;
    private TextView hint;
    private TextView logView;

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = (BluetoothA2dp) proxy;
                refresh();
                if (applyWhenReady) {
                    applyWhenReady = false;
                    applyNow();
                }
            } else if (profile == BluetoothProfile.LE_AUDIO) {
                leAudio = (BluetoothLeAudio) proxy;
                refresh();
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = null;
            } else if (profile == BluetoothProfile.LE_AUDIO) {
                leAudio = null;
            }
            refresh();
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshSoon(500);
        }
    };

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshSoon(150);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);

        prefs = new Prefs(this);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        cdm = getSystemService(CompanionDeviceManager.class);

        activeDeviceEmpty = findViewById(R.id.active_device_empty);
        activeControls = findViewById(R.id.active_controls);
        activeDevicePickerRow = findViewById(R.id.active_device_picker_row);
        activeDevicePicker = findViewById(R.id.active_device_picker);
        activeDeviceName = findViewById(R.id.active_device_name);
        activeDeviceStatus = findViewById(R.id.active_device_status);
        leAudioBanner = findViewById(R.id.le_audio_banner);
        activeA2dpControls = findViewById(R.id.active_a2dp_controls);
        applyButton = findViewById(R.id.apply);
        cancelButton = findViewById(R.id.cancel_changes);
        codecSpinner = findViewById(R.id.codec);
        ldacOptions = findViewById(R.id.ldac_options);
        rateSpinner = findViewById(R.id.rate);
        bitsSpinner = findViewById(R.id.bits);
        qualitySpinner = findViewById(R.id.quality);
        deviceList = findViewById(R.id.devices);
        hint = findViewById(R.id.hint);
        logView = findViewById(R.id.log);

        TextView versionView = findViewById(R.id.version);
        versionView.setText(versionLabel());

        Switch enabled = findViewById(R.id.enabled);
        enabled.setChecked(prefs.enabled());
        enabled.setOnCheckedChangeListener((view, on) -> prefs.setEnabled(on));

        Switch keep = findViewById(R.id.keep);
        keep.setChecked(prefs.keepWatching());
        keep.setOnCheckedChangeListener((view, on) -> {
            prefs.setKeepWatching(on);
            syncKeepWatching(on);
        });

        Switch ldacCodecDetour = findViewById(R.id.ldac_codec_detour);
        ldacCodecDetour.setChecked(prefs.ldacCodecDetour());
        ldacCodecDetour.setOnCheckedChangeListener((view, on) -> prefs.setLdacCodecDetour(on));

        qualityLabels = new String[] {
                getString(R.string.quality_990),
                getString(R.string.quality_660),
                getString(R.string.quality_330),
                getString(R.string.quality_abr)
        };
        setupSpinnerAdapter(codecSpinner, CODEC_LABELS);
        setupSpinnerAdapter(rateSpinner, RATE_LABELS);
        setupSpinnerAdapter(bitsSpinner, BITS_LABELS);
        setupSpinnerAdapter(qualitySpinner, qualityLabels);

        codecSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> onActiveControlChanged(true)));
        rateSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> onActiveControlChanged(false)));
        bitsSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> onActiveControlChanged(false)));
        qualitySpinner.setOnItemSelectedListener(onActiveControlSelected(() -> onActiveControlChanged(false)));

        activeDevicePicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (bindingActiveControls || position < 0 || position >= activeConnectedDevices.size()) {
                    return;
                }
                String chosenAddr = activeConnectedDevices.get(position).getAddress();
                if (!chosenAddr.equals(selectedActiveAddress)) {
                    selectedActiveAddress = chosenAddr;
                    clearDraftState();
                    bindActiveDeviceControls(activeConnectedDevices.get(position));
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        applyButton.setOnClickListener(view -> {
            if (selectedActiveAddress == null) {
                return;
            }
            BluetoothDevice dev = findActiveDevice(selectedActiveAddress);
            if (isLeAudioConnected(dev)) {
                toast(getString(R.string.toast_le_audio_apply_blocked));
                refresh();
                return;
            }
            if (dev == null || !isA2dpConnected(dev)) {
                refresh();
                return;
            }
            Prefs.Target updated = readTopDraftTarget();
            if (updated == null || !hasPendingActiveChanges()) {
                updateActiveActionButtons(false);
                return;
            }
            prefs.setDeviceTarget(selectedActiveAddress, updated);
            String name = Devices.name(dev);
            prefs.log(getString(R.string.log_device_saved, name, updated.describe(this)));

            beginApplyingTarget(selectedActiveAddress, updated);
            baselineCodec = updated.codecType;
            baselineRate = updated.sampleRate;
            baselineBits = updated.bits;
            baselineQuality = updated.quality;
            clearDraftState();
            updateActiveActionButtons(false);

            refreshDeviceListOnly();
            applyDevice(selectedActiveAddress);
        });
        findViewById(R.id.open_bt_settings_banner).setOnClickListener(view -> openBluetoothSettings());
        findViewById(R.id.open_bt_settings).setOnClickListener(view -> openBluetoothSettings());
        cancelButton.setOnClickListener(view -> {
            if (selectedActiveAddress == null) {
                return;
            }
            clearDraftState();
            BluetoothDevice dev = findActiveDevice(selectedActiveAddress);
            if (dev != null) {
                bindActiveDeviceControls(dev);
            } else {
                updateActiveActionButtons(false);
            }
        });
        findViewById(R.id.clear_log).setOnClickListener(view -> {
            prefs.clearLog();
            refresh();
        });

        requestMissingPermissions();
        applyWhenReady = getIntent().getBooleanExtra(EXTRA_APPLY, false);
    }

    private AdapterView.OnItemSelectedListener onActiveControlSelected(Runnable action) {
        return new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long rowId) {
                if (!bindingActiveControls) {
                    action.run();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
    }

    private void setupSpinnerAdapter(Spinner spinner, String[] labels) {
        ArrayAdapter<String> items = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        items.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(items);
    }

    private static int indexOf(int[] values, int target) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfOrZero(int[] values, int target) {
        int idx = indexOf(values, target);
        return idx >= 0 ? idx : 0;
    }

    private static final class CodecChoices {
        final String[] labels;
        final int[] values;

        CodecChoices(String[] labels, int[] values) {
            this.labels = labels;
            this.values = values;
        }
    }

    private CodecChoices codecChoicesFor(BluetoothDevice device, boolean isConnected,
            boolean onLeAudio) {
        if (!isConnected || onLeAudio || a2dp == null || device == null) {
            return new CodecChoices(CODEC_LABELS, CODEC_VALUES);
        }
        int mask = Codec.supportedMask(a2dp, device);
        if (mask == 0) {
            return new CodecChoices(CODEC_LABELS, CODEC_VALUES);
        }
        List<String> labels = new ArrayList<>();
        List<Integer> values = new ArrayList<>();
        int[] capBits = {Codec.CAP_LDAC, Codec.CAP_AAC, Codec.CAP_APTX, Codec.CAP_SBC};
        for (int i = 0; i < CODEC_VALUES.length; i++) {
            if ((mask & capBits[i]) != 0) {
                labels.add(CODEC_LABELS[i]);
                values.add(CODEC_VALUES[i]);
            }
        }
        if (values.isEmpty()) {
            return new CodecChoices(CODEC_LABELS, CODEC_VALUES);
        }
        int[] valArr = new int[values.size()];
        for (int i = 0; i < values.size(); i++) {
            valArr[i] = values.get(i);
        }
        return new CodecChoices(labels.toArray(new String[0]), valArr);
    }

    private int pickDisplayCodec(int[] availableValues, int targetCodec, BluetoothDevice device) {
        if (indexOf(availableValues, targetCodec) >= 0) {
            return targetCodec;
        }
        if (a2dp != null && device != null) {
            BluetoothCodecConfig current = Codec.currentConfig(a2dp, device);
            if (current != null && indexOf(availableValues, current.getCodecType()) >= 0) {
                return current.getCodecType();
            }
        }
        return availableValues[0];
    }

    private void onActiveControlChanged(boolean codecChanged) {
        if (selectedActiveAddress == null || activeA2dpControls.getVisibility() != View.VISIBLE) {
            return;
        }
        int codecPos = codecSpinner.getSelectedItemPosition();
        if (codecPos < 0 || codecPos >= activeCodecValues.length) {
            return;
        }
        if (codecChanged) {
            updateLdacVisibility(ldacOptions, activeCodecValues[codecPos]);
        }
        boolean hasChanges = hasPendingActiveChanges();
        if (hasChanges) {
            clearApplyingState();
            draftDirty = true;
            draftAddress = selectedActiveAddress;
        } else {
            clearDraftState();
        }
        updateActiveActionButtons(hasChanges);
    }

    private Prefs.Target readTopDraftTarget() {
        int codecPos = codecSpinner.getSelectedItemPosition();
        int ratePos = rateSpinner.getSelectedItemPosition();
        int bitsPos = bitsSpinner.getSelectedItemPosition();
        int qualityPos = qualitySpinner.getSelectedItemPosition();
        if (codecPos < 0 || codecPos >= activeCodecValues.length
                || ratePos < 0 || ratePos >= RATE_VALUES.length
                || bitsPos < 0 || bitsPos >= BITS_VALUES.length
                || qualityPos < 0 || qualityPos >= QUALITY_VALUES.length) {
            return null;
        }
        return new Prefs.Target(
                activeCodecValues[codecPos],
                RATE_VALUES[ratePos],
                BITS_VALUES[bitsPos],
                QUALITY_VALUES[qualityPos]);
    }

    private boolean hasPendingActiveChanges() {
        if (selectedActiveAddress == null || activeA2dpControls.getVisibility() != View.VISIBLE) {
            return false;
        }
        Prefs.Target draft = readTopDraftTarget();
        if (draft == null) {
            return false;
        }
        if (draft.codecType != baselineCodec) {
            return true;
        }
        if (!draft.isLdac()) {
            return false;
        }
        return draft.sampleRate != baselineRate
                || draft.bits != baselineBits
                || draft.quality != baselineQuality;
    }

    private void updateActiveActionButtons(boolean enabled) {
        applyButton.setEnabled(enabled);
        cancelButton.setEnabled(enabled);
    }

    private void clearDraftState() {
        draftDirty = false;
        draftAddress = null;
    }

    private void beginApplyingTarget(String address, Prefs.Target target) {
        applyingAddress = address;
        applyingTarget = target;
        applyingUntilMs = SystemClock.elapsedRealtime() + APPLY_HOLD_MS;
        handler.removeCallbacks(applyingExpiryRunnable);
        handler.postDelayed(applyingExpiryRunnable, APPLY_HOLD_MS + 100L);
    }

    private void clearApplyingState() {
        applyingAddress = null;
        applyingTarget = null;
        applyingUntilMs = 0L;
        handler.removeCallbacks(applyingExpiryRunnable);
    }

    private static boolean matchesCurrent(Prefs.Target target, String address,
            BluetoothCodecConfig current) {
        if (current == null || current.getCodecType() != target.codecType) {
            return false;
        }
        if (!target.isLdac()) {
            return true;
        }
        return !Codec.isTransitioning(address)
                && current.getSampleRate() == target.sampleRate
                && current.getBitsPerSample() == target.bits
                && Codec.currentQuality(address, current) == target.quality;
    }

    private Prefs.Target computeBaseline(BluetoothDevice device, int[] availableCodecs) {
        String address = device.getAddress();
        Prefs.Target saved = prefs.targetFor(address);
        long now = SystemClock.elapsedRealtime();
        BluetoothCodecConfig current = a2dp == null ? null : Codec.currentConfig(a2dp, device);

        if (applyingTarget != null && address.equals(applyingAddress)) {
            if (matchesCurrent(applyingTarget, address, current) || now >= applyingUntilMs) {
                clearApplyingState();
            } else {
                int codec = pickDisplayCodec(availableCodecs, applyingTarget.codecType, device);
                return new Prefs.Target(codec, applyingTarget.sampleRate,
                        applyingTarget.bits, applyingTarget.quality);
            }
        }

        if (Codec.isTransitioning(address)) {
            int codec = pickDisplayCodec(availableCodecs, saved.codecType, device);
            return new Prefs.Target(codec, saved.sampleRate, saved.bits, saved.quality);
        }

        if (current != null) {
            int currentCodec = current.getCodecType();
            int codec = indexOf(availableCodecs, currentCodec) >= 0
                    ? currentCodec
                    : pickDisplayCodec(availableCodecs, saved.codecType, device);
            if (codec == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC
                    && currentCodec == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                int rate = indexOf(RATE_VALUES, current.getSampleRate()) >= 0
                        ? current.getSampleRate() : saved.sampleRate;
                int bits = indexOf(BITS_VALUES, current.getBitsPerSample()) >= 0
                        ? current.getBitsPerSample() : saved.bits;
                int activeQuality = Codec.currentQuality(address, current);
                int quality = indexOf(QUALITY_VALUES, activeQuality) >= 0
                        ? activeQuality : saved.quality;
                return new Prefs.Target(codec, rate, bits, quality);
            }
            return new Prefs.Target(codec, saved.sampleRate, saved.bits, saved.quality);
        }

        int codec = pickDisplayCodec(availableCodecs, saved.codecType, device);
        return new Prefs.Target(codec, saved.sampleRate, saved.bits, saved.quality);
    }

    private BluetoothDevice findActiveDevice(String address) {
        for (BluetoothDevice d : activeConnectedDevices) {
            if (d.getAddress().equals(address)) {
                return d;
            }
        }
        return null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_APPLY, false)) {
            if (a2dp != null) {
                applyNow();
            } else {
                applyWhenReady = true;
            }
        }
    }

    private static void updateLdacVisibility(View container, int codecType) {
        container.setVisibility(codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC
                ? View.VISIBLE : View.GONE);
    }

    private void bindSpinner(Spinner spinner, String[] labels, int[] values, int current, IntConsumer onChange) {
        setupSpinnerAdapter(spinner, labels);
        spinner.setSelection(indexOfOrZero(values, current), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long rowId) {
                onChange.accept(values[position]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMissingPermissions() {
        List<String> missing = new ArrayList<>();
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        openProxy();
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter();
        filter.addAction(LockService.ACTION_CODEC_CONFIG_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        registerReceiver(stateReceiver, new IntentFilter(LockService.ACTION_STATE_UPDATED),
                Context.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        openProxy();
        refresh();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(refreshRunnable);
        handler.removeCallbacks(applyingExpiryRunnable);
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            unregisterReceiver(stateReceiver);
            receiverRegistered = false;
        }
        if (adapter != null) {
            if (a2dp != null) {
                adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
                a2dp = null;
            }
            if (leAudio != null) {
                adapter.closeProfileProxy(BluetoothProfile.LE_AUDIO, leAudio);
                leAudio = null;
            }
        }
        super.onStop();
    }

    private void openProxy() {
        if (adapter != null && granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            if (a2dp == null) {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.A2DP);
            }
            if (leAudio == null) {
                try {
                    adapter.getProfileProxy(this, proxyListener, BluetoothProfile.LE_AUDIO);
                } catch (RuntimeException ignored) {
                    // Device or OS build without LE Audio support.
                }
            }
        }
    }

    private boolean isA2dpConnected(BluetoothDevice device) {
        if (device == null || a2dp == null) {
            return false;
        }
        try {
            return a2dp.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isLeAudioConnected(BluetoothDevice device) {
        if (device == null || leAudio == null) {
            return false;
        }
        try {
            return leAudio.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private List<BluetoothDevice> connectedAudioDevices() {
        Map<String, BluetoothDevice> byAddress = new LinkedHashMap<>();
        if (a2dp != null) {
            try {
                for (BluetoothDevice d : a2dp.getConnectedDevices()) {
                    byAddress.put(key(d), d);
                }
            } catch (RuntimeException ignored) {
                // Ignore if A2DP query fails.
            }
        }
        if (leAudio != null) {
            try {
                for (BluetoothDevice d : leAudio.getConnectedDevices()) {
                    byAddress.put(key(d), d);
                }
            } catch (RuntimeException ignored) {
                // Ignore if LE Audio query fails.
            }
        }
        return new ArrayList<>(byAddress.values());
    }

    private void openBluetoothSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (RuntimeException e) {
            toast(getString(R.string.toast_bt_settings_failed));
        }
    }

    private void refreshSoon(long delayMs) {
        handler.removeCallbacks(refreshRunnable);
        handler.postDelayed(refreshRunnable, delayMs);
    }

    private void refresh() {
        logView.setText(prefs.logText().isEmpty() ? getString(R.string.log_empty) : prefs.logText());

        if (adapter == null) {
            deviceList.removeAllViews();
            showNoActiveDevice(getString(R.string.err_no_bluetooth));
            hint.setText(R.string.err_no_bluetooth);
            return;
        }
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            deviceList.removeAllViews();
            showNoActiveDevice(getString(R.string.err_no_bt_permission_active));
            hint.setText(R.string.err_no_bt_permission_list);
            return;
        }
        if (!adapter.isEnabled()) {
            deviceList.removeAllViews();
            showNoActiveDevice(getString(R.string.err_bt_off));
            hint.setText(R.string.err_bt_off);
            return;
        }

        Map<String, Integer> registered = Devices.registered(this);
        List<BluetoothDevice> connected = connectedAudioDevices();

        updateActiveDeviceSection(connected, registered);
        renderDeviceList(connected, registered);
    }

    private void refreshDeviceListOnly() {
        if (adapter == null || !granted(Manifest.permission.BLUETOOTH_CONNECT) || !adapter.isEnabled()) {
            return;
        }
        Map<String, Integer> registered = Devices.registered(this);
        List<BluetoothDevice> connected = connectedAudioDevices();
        renderDeviceList(connected, registered);
    }

    private void showNoActiveDevice(String message) {
        activeConnectedDevices.clear();
        activeDevicePickerNames = null;
        selectedActiveAddress = null;
        clearDraftState();
        clearApplyingState();
        updateActiveActionButtons(false);
        activeControls.setVisibility(View.GONE);
        activeDeviceEmpty.setVisibility(View.VISIBLE);
        activeDeviceEmpty.setText(message);
    }

    private void updateActiveDeviceSection(List<BluetoothDevice> connected, Map<String, Integer> registered) {
        activeConnectedDevices.clear();
        for (BluetoothDevice device : connected) {
            if (registered.containsKey(key(device))) {
                activeConnectedDevices.add(device);
            }
        }

        if (activeConnectedDevices.isEmpty()) {
            String msg = getString(connected.isEmpty()
                    ? R.string.empty_no_connected_registered
                    : R.string.empty_connected_unregistered);
            showNoActiveDevice(msg);
            return;
        }

        activeDeviceEmpty.setVisibility(View.GONE);
        activeControls.setVisibility(View.VISIBLE);

        BluetoothDevice selected = findActiveDevice(selectedActiveAddress);
        if (selected == null) {
            selected = activeConnectedDevices.get(0);
            selectedActiveAddress = selected.getAddress();
            clearDraftState();
        }

        bindingActiveControls = true;
        try {
            if (activeConnectedDevices.size() > 1) {
                activeDevicePickerRow.setVisibility(View.VISIBLE);
                String[] names = new String[activeConnectedDevices.size()];
                int selectedIdx = 0;
                for (int i = 0; i < activeConnectedDevices.size(); i++) {
                    BluetoothDevice d = activeConnectedDevices.get(i);
                    names[i] = Devices.name(d);
                    if (d.getAddress().equals(selectedActiveAddress)) {
                        selectedIdx = i;
                    }
                }
                if (!Arrays.equals(activeDevicePickerNames, names)) {
                    activeDevicePickerNames = names;
                    setupSpinnerAdapter(activeDevicePicker, names);
                }
                setSpinnerIfDifferent(activeDevicePicker, selectedIdx);
            } else {
                activeDevicePickerNames = null;
                activeDevicePickerRow.setVisibility(View.GONE);
            }
        } finally {
            bindingActiveControls = false;
        }

        bindActiveDeviceControls(selected);
    }

    private void bindActiveDeviceControls(BluetoothDevice device) {
        String address = device.getAddress();
        activeDeviceName.setText(Devices.name(device));
        boolean onLeAudio = isLeAudioConnected(device);
        if (onLeAudio) {
            activeDeviceStatus.setText(getString(R.string.status_current, "LE Audio (LC3)"));
            leAudioBanner.setVisibility(View.VISIBLE);
            activeA2dpControls.setVisibility(View.GONE);
            clearDraftState();
            clearApplyingState();
            updateActiveActionButtons(false);
            return;
        }

        String current = a2dp == null ? null : Codec.describeCurrent(this, a2dp, device);
        String supported = a2dp == null ? null : Codec.describeSupported(this, a2dp, device);
        StringBuilder status = new StringBuilder();
        status.append(getString(R.string.status_current,
                current == null ? getString(R.string.codec_unavailable) : current));
        if (supported != null) {
            status.append('\n').append(getString(R.string.status_supported, supported));
        }
        activeDeviceStatus.setText(status.toString());
        leAudioBanner.setVisibility(View.GONE);
        activeA2dpControls.setVisibility(View.VISIBLE);

        CodecChoices choices = codecChoicesFor(device, true, false);
        Prefs.Target baseline = computeBaseline(device, choices.values);
        baselineCodec = baseline.codecType;
        baselineRate = baseline.sampleRate;
        baselineBits = baseline.bits;
        baselineQuality = baseline.quality;

        boolean preserveDraft = draftDirty && address.equals(draftAddress);
        if (!preserveDraft) {
            clearDraftState();
            bindingActiveControls = true;
            try {
                if (!Arrays.equals(activeCodecValues, choices.values)) {
                    activeCodecValues = choices.values;
                    setupSpinnerAdapter(codecSpinner, choices.labels);
                }
                setSpinnerIfDifferent(codecSpinner, indexOfOrZero(activeCodecValues, baselineCodec));
                setSpinnerIfDifferent(rateSpinner, indexOfOrZero(RATE_VALUES, baselineRate));
                setSpinnerIfDifferent(bitsSpinner, indexOfOrZero(BITS_VALUES, baselineBits));
                setSpinnerIfDifferent(qualitySpinner, indexOfOrZero(QUALITY_VALUES, baselineQuality));
                updateLdacVisibility(ldacOptions, baselineCodec);
            } finally {
                bindingActiveControls = false;
            }
            updateActiveActionButtons(false);
            return;
        }

        if (!Arrays.equals(activeCodecValues, choices.values)) {
            int prevPos = codecSpinner.getSelectedItemPosition();
            int prevDraftCodec = (prevPos >= 0 && prevPos < activeCodecValues.length)
                    ? activeCodecValues[prevPos] : baselineCodec;
            bindingActiveControls = true;
            try {
                activeCodecValues = choices.values;
                setupSpinnerAdapter(codecSpinner, choices.labels);
                int keepCodec = indexOf(activeCodecValues, prevDraftCodec) >= 0
                        ? prevDraftCodec : baselineCodec;
                setSpinnerIfDifferent(codecSpinner, indexOfOrZero(activeCodecValues, keepCodec));
                updateLdacVisibility(ldacOptions, keepCodec);
            } finally {
                bindingActiveControls = false;
            }
        }
        boolean hasChanges = hasPendingActiveChanges();
        if (!hasChanges) {
            clearDraftState();
        }
        updateActiveActionButtons(hasChanges);
    }

    private static void setSpinnerIfDifferent(Spinner spinner, int index) {
        if (spinner.getSelectedItemPosition() != index) {
            spinner.setSelection(index, false);
        }
    }

    private void renderDeviceList(List<BluetoothDevice> connected, Map<String, Integer> registered) {
        deviceList.removeAllViews();

        List<BluetoothDevice> shown = new ArrayList<>();
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded != null) {
            for (BluetoothDevice device : bonded) {
                if (connected.contains(device) || registered.containsKey(key(device)) || isAudio(device)) {
                    shown.add(device);
                }
            }
        }
        shown.sort((a, b) -> {
            int byConnected = Boolean.compare(connected.contains(b), connected.contains(a));
            if (byConnected != 0) {
                return byConnected;
            }
            int byRegistered = Boolean.compare(
                    registered.containsKey(key(b)), registered.containsKey(key(a)));
            if (byRegistered != 0) {
                return byRegistered;
            }
            return Devices.name(a).compareToIgnoreCase(Devices.name(b));
        });

        for (BluetoothDevice device : shown) {
            addRow(device, connected.contains(device), registered.get(key(device)));
        }
        hint.setText(shown.isEmpty() ? R.string.hint_no_paired_audio : R.string.hint_per_device);
    }

    private static String key(BluetoothDevice device) {
        return device.getAddress().toUpperCase(Locale.US);
    }

    private static boolean isAudio(BluetoothDevice device) {
        BluetoothClass btClass = device.getBluetoothClass();
        return btClass != null
                && btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO;
    }

    private void addRow(BluetoothDevice device, boolean isConnected, Integer associationId) {
        boolean isRegistered = associationId != null;
        boolean onLeAudio = isLeAudioConnected(device);
        String status;
        if (onLeAudio && isRegistered) {
            status = getString(R.string.row_connected_le_registered);
        } else if (onLeAudio) {
            status = getString(R.string.row_connected_le_unregistered);
        } else if (isConnected && isRegistered) {
            String codec = a2dp == null ? null : Codec.describeCurrent(this, a2dp, device);
            status = getString(R.string.row_connected_a2dp_registered,
                    codec == null ? getString(R.string.codec_unavailable) : codec);
        } else if (isConnected) {
            status = getString(R.string.row_connected_unregistered);
        } else {
            status = getString(isRegistered
                    ? R.string.row_disconnected_registered
                    : R.string.row_disconnected_unregistered);
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        StringBuilder info = new StringBuilder();
        info.append(Devices.name(device)).append('\n');
        info.append(status);
        if (isRegistered) {
            Prefs.Target target = prefs.targetFor(device.getAddress());
            String scope = getString(prefs.hasDeviceTarget(device.getAddress())
                    ? R.string.scope_custom : R.string.scope_default);
            info.append('\n').append(getString(R.string.row_target, scope, target.describe(this)));
        }
        info.append('\n').append(device.getAddress());

        TextView text = new TextView(this);
        text.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        text.setText(info.toString());
        row.addView(text);

        if (isRegistered) {
            Button configBtn = new Button(this);
            configBtn.setText(R.string.btn_settings);
            configBtn.setMinimumWidth(0);
            configBtn.setMinWidth(dp(56));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(4));
            configBtn.setLayoutParams(lp);
            configBtn.setOnClickListener(view -> showDeviceSettingsDialog(device, isConnected));
            row.addView(configBtn);
        }

        Button button = new Button(this);
        button.setText(isRegistered ? R.string.btn_unregister : R.string.btn_register);
        button.setMinimumWidth(0);
        button.setMinWidth(dp(56));
        button.setOnClickListener(view -> {
            if (isRegistered) {
                unregister(associationId, device.getAddress());
            } else {
                register(device);
            }
        });
        row.addView(button);

        deviceList.addView(row);
    }

    private void showDeviceSettingsDialog(BluetoothDevice device, boolean isConnected) {
        String address = device.getAddress();
        Prefs.Target initial = prefs.targetFor(address);
        final int[] chosen = {initial.codecType, initial.sampleRate, initial.bits, initial.quality};

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(12), dp(20), dp(4));

        boolean onLeAudio = isLeAudioConnected(device);
        boolean canApplyNow = isConnected && !onLeAudio;
        if (onLeAudio) {
            TextView leNote = new TextView(this);
            leNote.setText(R.string.le_audio_dialog_note);
            leNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            leNote.setPadding(0, 0, 0, dp(8));
            root.addView(leNote);
        } else if (isConnected && a2dp != null) {
            String supported = Codec.describeSupported(this, a2dp, device);
            if (supported != null) {
                TextView supView = new TextView(this);
                supView.setText(getString(R.string.status_supported, supported));
                supView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                supView.setPadding(0, 0, 0, dp(8));
                root.addView(supView);
            }
        }

        LinearLayout ldacBox = new LinearLayout(this);
        ldacBox.setOrientation(LinearLayout.VERTICAL);

        CodecChoices initialChoices = codecChoicesFor(device, isConnected, onLeAudio);
        chosen[0] = pickDisplayCodec(initialChoices.values, chosen[0], device);
        addDialogSpinnerRow(root, getString(R.string.label_codec),
                initialChoices.labels, initialChoices.values, chosen[0], value -> {
                    chosen[0] = value;
                    updateLdacVisibility(ldacBox, value);
                });
        addDialogSpinnerRow(ldacBox, getString(R.string.label_sample_rate),
                RATE_LABELS, RATE_VALUES, chosen[1], value -> chosen[1] = value);
        addDialogSpinnerRow(ldacBox, getString(R.string.label_bits),
                BITS_LABELS, BITS_VALUES, chosen[2], value -> chosen[2] = value);
        addDialogSpinnerRow(ldacBox, getString(R.string.label_bitrate),
                qualityLabels, QUALITY_VALUES, chosen[3], value -> chosen[3] = value);
        updateLdacVisibility(ldacBox, chosen[0]);
        root.addView(ldacBox);

        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_device_title, Devices.name(device)))
                .setView(root)
                .setPositiveButton(canApplyNow ? R.string.btn_save_and_apply : R.string.btn_save, (d, which) -> {
                    Prefs.Target updated = new Prefs.Target(chosen[0], chosen[1], chosen[2], chosen[3]);
                    prefs.setDeviceTarget(address, updated);
                    prefs.log(getString(R.string.log_device_saved,
                            Devices.name(device), updated.describe(MainActivity.this)));
                    boolean applyLive = canApplyNow && isA2dpConnected(device) && !isLeAudioConnected(device);
                    if (address.equals(selectedActiveAddress)) {
                        clearDraftState();
                        if (applyLive) {
                            beginApplyingTarget(address, updated);
                        }
                    }
                    refresh();
                    if (applyLive) {
                        applyDevice(address);
                    }
                })
                .setNegativeButton(R.string.btn_cancel, null);

        if (prefs.hasDeviceTarget(address)) {
            dialog.setNeutralButton(R.string.btn_restore_default, (d, which) -> {
                prefs.clearDeviceTarget(address);
                prefs.log(getString(R.string.log_device_restored_default, Devices.name(device)));
                boolean applyLive = canApplyNow && isA2dpConnected(device) && !isLeAudioConnected(device);
                if (address.equals(selectedActiveAddress)) {
                    clearDraftState();
                    if (applyLive && Codec.isCodecAvailable(
                            a2dp, device, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)) {
                        beginApplyingTarget(address, prefs.defaultTarget());
                    }
                }
                refresh();
                if (applyLive) {
                    applyDevice(address);
                }
            });
        }

        dialog.show();
    }

    private void addDialogSpinnerRow(LinearLayout parent, String labelText,
            String[] labels, int[] values, int current, IntConsumer onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));

        TextView label = new TextView(this);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        label.setText(labelText);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        row.addView(label);

        Spinner spinner = new Spinner(this);
        spinner.setMinimumHeight(dp(48));
        bindSpinner(spinner, labels, values, current, onChange);
        row.addView(spinner);

        parent.addView(row);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Asks the system to associate the device with this app; the user confirms in a system dialog. */
    private void register(BluetoothDevice device) {
        if (cdm == null) {
            toast(getString(R.string.toast_no_cdm));
            return;
        }
        pendingRegisterAddress = device.getAddress();
        BluetoothDeviceFilter filter = new BluetoothDeviceFilter.Builder()
                .setAddress(device.getAddress())
                .build();
        AssociationRequest request = new AssociationRequest.Builder()
                .addDeviceFilter(filter)
                .setSingleDevice(true)
                .build();
        cdm.associate(request, getMainExecutor(), new CompanionDeviceManager.Callback() {
            @Override
            public void onAssociationPending(IntentSender chooser) {
                try {
                    startIntentSenderForResult(chooser, REQ_ASSOCIATE, null, 0, 0, 0);
                } catch (IntentSender.SendIntentException e) {
                    pendingRegisterAddress = null;
                    toast(getString(R.string.toast_register_dialog_failed));
                }
            }

            @Override
            public void onAssociationCreated(AssociationInfo info) {
                pendingRegisterAddress = null;
                prefs.log(getString(R.string.log_device_registered, Devices.name(device)));
                refresh();
                // Give the Bluetooth stack a moment to see the new association, then run discovery/apply.
                scheduleNewlyRegisteredApply(device.getAddress());
            }

            @Override
            public void onFailure(CharSequence error) {
                pendingRegisterAddress = null;
                toast(getString(R.string.toast_register_failed, String.valueOf(error)));
            }
        });
    }

    private void scheduleNewlyRegisteredApply(String address) {
        if (pendingRegisterApply != null) {
            handler.removeCallbacks(pendingRegisterApply);
        }
        pendingRegisterApply = () -> {
            pendingRegisterApply = null;
            if (Devices.isRegistered(MainActivity.this, address)) {
                applyNewlyRegistered(address);
            }
        };
        handler.postDelayed(pendingRegisterApply, 800);
    }

    private void applyNewlyRegistered(String address) {
        if (address == null || !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            return;
        }
        BluetoothDevice dev = adapter == null ? null : adapter.getRemoteDevice(address);
        if (isLeAudioConnected(dev)) {
            if (prefs.keepWatching()) {
                Intent service = new Intent(this, LockService.class)
                        .setAction(LockService.ACTION_SYNC_WATCH)
                        .putExtra(LockService.EXTRA_ADDRESS, address)
                        .putExtra(LockService.EXTRA_IS_LE_AUDIO, true);
                try {
                    startForegroundService(service);
                } catch (RuntimeException e) {
                    prefs.log(getString(R.string.log_watch_start_failed, e.toString()));
                }
            }
            return;
        }
        if (a2dp != null && dev != null
                && a2dp.getConnectionState(dev) != BluetoothProfile.STATE_CONNECTED) {
            return;
        }
        applyDevice(address);
    }

    private void unregister(int associationId, String address) {
        try {
            cdm.disassociate(associationId);
            prefs.clearDeviceTarget(address);
            if (LockService.running) {
                Intent service = new Intent(this, LockService.class)
                        .setAction(LockService.ACTION_UNREGISTERED)
                        .putExtra(LockService.EXTRA_ADDRESS, address);
                try {
                    startService(service);
                } catch (RuntimeException ignored) {
                    // Service already stopped.
                }
            }
        } catch (RuntimeException e) {
            toast(getString(R.string.toast_unregister_failed, String.valueOf(e.getMessage())));
        }
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ASSOCIATE) {
            String addr = pendingRegisterAddress;
            pendingRegisterAddress = null;
            if (resultCode == RESULT_OK && addr != null) {
                scheduleNewlyRegisteredApply(addr);
            }
            refreshSoon(300);
        }
    }

    @Override
    protected void onDestroy() {
        if (pendingRegisterApply != null) {
            handler.removeCallbacks(pendingRegisterApply);
            pendingRegisterApply = null;
        }
        super.onDestroy();
    }

    private void syncKeepWatching(boolean on) {
        if (on) {
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                return;
            }
            Map<String, Integer> registered = Devices.registered(this);
            for (BluetoothDevice device : connectedAudioDevices()) {
                if (!registered.containsKey(key(device))) {
                    continue;
                }
                Intent service = new Intent(this, LockService.class)
                        .setAction(LockService.ACTION_SYNC_WATCH)
                        .putExtra(LockService.EXTRA_ADDRESS, device.getAddress())
                        .putExtra(LockService.EXTRA_IS_LE_AUDIO, isLeAudioConnected(device));
                try {
                    startForegroundService(service);
                } catch (RuntimeException e) {
                    prefs.log(getString(R.string.log_watch_start_failed, e.toString()));
                }
            }
        } else if (LockService.running) {
            Intent service = new Intent(this, LockService.class)
                    .setAction(LockService.ACTION_SYNC_WATCH);
            try {
                startService(service);
            } catch (RuntimeException e) {
                // Service already stopped.
            }
        }
    }

    private void applyDevice(String address) {
        Intent service = new Intent(this, LockService.class)
                .setAction(LockService.ACTION_APPLY)
                .putExtra(LockService.EXTRA_ADDRESS, address);
        try {
            startForegroundService(service);
            refreshSoon(1500);
        } catch (RuntimeException e) {
            prefs.log(getString(R.string.log_service_start_failed, e.toString()));
        }
    }

    /** Applies each device's target settings to every connected, registered device right now. */
    private void applyNow() {
        if (a2dp == null || !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            toast(getString(R.string.toast_a2dp_not_ready));
            return;
        }
        Map<String, Integer> registered = Devices.registered(this);
        int handled = 0;
        int skippedLeAudio = 0;
        for (BluetoothDevice device : connectedAudioDevices()) {
            if (!registered.containsKey(key(device))) {
                continue;
            }
            if (isLeAudioConnected(device)) {
                skippedLeAudio++;
                continue;
            }
            // The service does the work: a change can take several steps and retries.
            Intent service = new Intent(this, LockService.class)
                    .setAction(LockService.ACTION_APPLY)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                startForegroundService(service);
                handled++;
            } catch (RuntimeException e) {
                prefs.log(getString(R.string.log_service_start_failed, e.toString()));
            }
        }
        if (handled == 0) {
            toast(getString(skippedLeAudio > 0
                    ? R.string.toast_skipped_le_audio
                    : R.string.toast_no_connected_registered));
        }
        refreshSoon(2000);
    }

    private String versionLabel() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(
                    getPackageName(), PackageManager.PackageInfoFlags.of(0));
            return info.versionName == null ? "" : "v" + info.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
