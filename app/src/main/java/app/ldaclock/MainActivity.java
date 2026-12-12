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
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntConsumer;

public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_ASSOCIATE = 2;
    /** Boolean launch extra: apply to connected devices as soon as the app opens. */
    private static final String EXTRA_APPLY = "apply";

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
    private static final String[] QUALITY_LABELS = {
            "990kbps (음질 우선)", "660kbps (표준)", "330kbps (연결 우선)", "ABR (자동 가변)"};
    private static final int[] QUALITY_VALUES = {Codec.Q_990, Codec.Q_660, Codec.Q_330, Codec.Q_ABR};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = this::refresh;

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
    private final List<BluetoothDevice> activeConnectedDevices = new ArrayList<>();
    private boolean bindingActiveControls;

    private TextView activeDeviceEmpty;
    private View activeControls;
    private View activeDevicePickerRow;
    private Spinner activeDevicePicker;
    private TextView activeDeviceName;
    private TextView activeDeviceStatus;
    private View leAudioBanner;
    private Button applyButton;
    private Spinner codecSpinner;
    private View ldacOptions;
    private Spinner rateSpinner;
    private Spinner bitsSpinner;
    private Spinner qualitySpinner;
    private CheckBox discoveryFixBox;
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
        applyButton = findViewById(R.id.apply);
        codecSpinner = findViewById(R.id.codec);
        ldacOptions = findViewById(R.id.ldac_options);
        rateSpinner = findViewById(R.id.rate);
        bitsSpinner = findViewById(R.id.bits);
        qualitySpinner = findViewById(R.id.quality);
        discoveryFixBox = findViewById(R.id.discovery_fix);
        deviceList = findViewById(R.id.devices);
        hint = findViewById(R.id.hint);
        logView = findViewById(R.id.log);

        TextView versionView = findViewById(R.id.version);
        versionView.setText(versionLabel());

        Switch enabled = findViewById(R.id.enabled);
        enabled.setChecked(prefs.enabled());
        enabled.setOnCheckedChangeListener((view, on) -> prefs.setEnabled(on));

        CheckBox keep = findViewById(R.id.keep);
        keep.setChecked(prefs.keepWatching());
        keep.setOnCheckedChangeListener((view, on) -> {
            prefs.setKeepWatching(on);
            syncKeepWatching(on);
        });

        setupSpinnerAdapter(codecSpinner, CODEC_LABELS);
        setupSpinnerAdapter(rateSpinner, RATE_LABELS);
        setupSpinnerAdapter(bitsSpinner, BITS_LABELS);
        setupSpinnerAdapter(qualitySpinner, QUALITY_LABELS);

        codecSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> saveActiveDeviceFromTop(true)));
        rateSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> saveActiveDeviceFromTop(false)));
        bitsSpinner.setOnItemSelectedListener(onActiveControlSelected(() -> saveActiveDeviceFromTop(false)));
        qualitySpinner.setOnItemSelectedListener(onActiveControlSelected(() -> saveActiveDeviceFromTop(false)));
        discoveryFixBox.setOnCheckedChangeListener((view, checked) -> {
            if (!bindingActiveControls) {
                saveActiveDeviceFromTop(false);
            }
        });

        activeDevicePicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (bindingActiveControls || position < 0 || position >= activeConnectedDevices.size()) {
                    return;
                }
                String chosenAddr = activeConnectedDevices.get(position).getAddress();
                if (!chosenAddr.equals(selectedActiveAddress)) {
                    selectedActiveAddress = chosenAddr;
                    bindActiveDeviceControls(activeConnectedDevices.get(position));
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        applyButton.setOnClickListener(view -> {
            if (selectedActiveAddress != null) {
                BluetoothDevice dev = findActiveDevice(selectedActiveAddress);
                if (isLeAudioConnected(dev)) {
                    toast("LE Audio (LC3) 연결 중에는 블루투스 설정에서 LE 오디오를 끈 뒤 적용할 수 있어요.");
                    return;
                }
                applyDevice(selectedActiveAddress);
            } else {
                applyNow();
            }
        });
        findViewById(R.id.open_bt_settings_banner).setOnClickListener(view -> openBluetoothSettings());
        findViewById(R.id.open_bt_settings).setOnClickListener(view -> openBluetoothSettings());
        findViewById(R.id.reset_default).setOnClickListener(view -> {
            if (selectedActiveAddress == null) {
                return;
            }
            prefs.clearDeviceTarget(selectedActiveAddress);
            BluetoothDevice dev = findActiveDevice(selectedActiveAddress);
            String name = dev != null ? Devices.name(dev) : selectedActiveAddress;
            prefs.log(name + ": 기본값(LDAC · 96kHz · 32bit · 990kbps)으로 복원");
            refresh();
            if (!isLeAudioConnected(dev)) {
                applyDevice(selectedActiveAddress);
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
        return 0;
    }

    private void saveActiveDeviceFromTop(boolean updateVisibility) {
        if (selectedActiveAddress == null) {
            return;
        }
        int codec = CODEC_VALUES[codecSpinner.getSelectedItemPosition()];
        int rate = RATE_VALUES[rateSpinner.getSelectedItemPosition()];
        int bits = BITS_VALUES[bitsSpinner.getSelectedItemPosition()];
        int quality = QUALITY_VALUES[qualitySpinner.getSelectedItemPosition()];
        boolean discoveryFix = discoveryFixBox.isChecked();

        if (updateVisibility) {
            updateLdacVisibility(ldacOptions, codec);
        }

        Prefs.Target existing = prefs.targetFor(selectedActiveAddress);
        boolean changed = existing.codecType != codec
                || existing.sampleRate != rate
                || existing.bits != bits
                || existing.quality != quality
                || existing.ldacDiscoveryFix != discoveryFix;
        if (!changed) {
            return;
        }

        Prefs.Target updated = new Prefs.Target(codec, rate, bits, quality, discoveryFix);
        prefs.setDeviceTarget(selectedActiveAddress, updated);
        refreshDeviceListOnly();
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
        spinner.setSelection(indexOf(values, current), false);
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
            for (BluetoothDevice d : a2dp.getConnectedDevices()) {
                byAddress.put(key(d), d);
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
            toast("블루투스 설정을 열지 못했어요.");
        }
    }

    private void refreshSoon(long delayMs) {
        handler.removeCallbacks(refreshRunnable);
        handler.postDelayed(refreshRunnable, delayMs);
    }

    private void refresh() {
        logView.setText(prefs.logText().isEmpty() ? "아직 기록이 없어요." : prefs.logText());

        if (adapter == null) {
            deviceList.removeAllViews();
            showNoActiveDevice("이 기기는 블루투스를 지원하지 않아요.");
            hint.setText("이 기기는 블루투스를 지원하지 않아요.");
            return;
        }
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            deviceList.removeAllViews();
            showNoActiveDevice("'근처 기기' 권한을 허용해야 현재 연결 기기를 확인할 수 있어요.");
            hint.setText("'근처 기기' 권한을 허용해야 기기 목록을 볼 수 있어요.");
            return;
        }
        if (!adapter.isEnabled()) {
            deviceList.removeAllViews();
            showNoActiveDevice("블루투스가 꺼져 있어요.");
            hint.setText("블루투스가 꺼져 있어요.");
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
        selectedActiveAddress = null;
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
            String msg = connected.isEmpty()
                    ? "연결된 등록 기기가 없어요.\n기기를 연결하거나 아래 목록의 '설정' 버튼으로 미리 설정할 수 있어요.\n(기본값: LDAC · 96kHz · 32bit · 990kbps)"
                    : "현재 연결된 기기가 아직 등록되지 않았어요.\n아래 기기 목록에서 '등록'을 누르면 여기에서 바로 설정할 수 있어요.\n(기본값: LDAC · 96kHz · 32bit · 990kbps)";
            showNoActiveDevice(msg);
            return;
        }

        activeDeviceEmpty.setVisibility(View.GONE);
        activeControls.setVisibility(View.VISIBLE);

        BluetoothDevice selected = findActiveDevice(selectedActiveAddress);
        if (selected == null) {
            selected = activeConnectedDevices.get(0);
            selectedActiveAddress = selected.getAddress();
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
                setupSpinnerAdapter(activeDevicePicker, names);
                activeDevicePicker.setSelection(selectedIdx, false);
            } else {
                activeDevicePickerRow.setVisibility(View.GONE);
            }
        } finally {
            bindingActiveControls = false;
        }

        bindActiveDeviceControls(selected);
    }

    private void bindActiveDeviceControls(BluetoothDevice device) {
        String address = device.getAddress();
        Prefs.Target target = prefs.targetFor(address);

        activeDeviceName.setText(Devices.name(device));
        boolean onLeAudio = isLeAudioConnected(device);
        if (onLeAudio) {
            activeDeviceStatus.setText("현재: LE Audio (LC3)");
            leAudioBanner.setVisibility(View.VISIBLE);
            applyButton.setEnabled(false);
            applyButton.setText("LE Audio (LC3) 연결 중");
        } else {
            String current = a2dp == null ? null : Codec.describeCurrent(a2dp, device);
            String supported = a2dp == null ? null : Codec.describeSupported(a2dp, device);
            StringBuilder status = new StringBuilder();
            status.append("현재: ").append(current == null ? "코덱 확인 불가" : current);
            if (supported != null) {
                status.append("\n지원 코덱: ").append(supported);
            }
            activeDeviceStatus.setText(status.toString());
            leAudioBanner.setVisibility(View.GONE);
            applyButton.setEnabled(true);
            applyButton.setText("지금 적용");
        }

        bindingActiveControls = true;
        try {
            setSpinnerIfDifferent(codecSpinner, indexOf(CODEC_VALUES, target.codecType));
            setSpinnerIfDifferent(rateSpinner, indexOf(RATE_VALUES, target.sampleRate));
            setSpinnerIfDifferent(bitsSpinner, indexOf(BITS_VALUES, target.bits));
            setSpinnerIfDifferent(qualitySpinner, indexOf(QUALITY_VALUES, target.quality));
            if (discoveryFixBox.isChecked() != target.ldacDiscoveryFix) {
                discoveryFixBox.setChecked(target.ldacDiscoveryFix);
            }
            updateLdacVisibility(ldacOptions, target.codecType);
        } finally {
            bindingActiveControls = false;
        }
    }

    private static void setSpinnerIfDifferent(Spinner spinner, int index) {
        if (spinner.getSelectedItemPosition() != index) {
            spinner.setSelection(index, false);
        }
    }

    private void renderDeviceList(List<BluetoothDevice> connected, Map<String, Integer> registered) {
        deviceList.removeAllViews();

        List<BluetoothDevice> shown = new ArrayList<>();
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (connected.contains(device) || registered.containsKey(key(device)) || isAudio(device)) {
                shown.add(device);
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
        hint.setText(shown.isEmpty()
                ? "페어링된 오디오 기기가 없어요."
                : "등록한 기기마다 코덱 설정을 다르게 지정할 수 있어요. (기본값: LDAC · 96kHz · 32bit · 990kbps)");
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
            status = "연결됨 · LE Audio (LC3)";
        } else if (onLeAudio) {
            status = "연결됨 (LE Audio) · 등록 필요";
        } else if (isConnected && isRegistered) {
            String codec = a2dp == null ? null : Codec.describeCurrent(a2dp, device);
            status = "연결됨 · " + (codec == null ? "코덱 확인 불가" : codec);
        } else if (isConnected) {
            status = "연결됨 · 등록 필요";
        } else {
            status = isRegistered ? "등록됨 · 연결 안 됨" : "연결 안 됨";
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
            String scope = prefs.hasDeviceTarget(device.getAddress()) ? "개별" : "기본";
            info.append("\n목표(").append(scope).append("): ").append(target.describe());
        }
        info.append('\n').append(device.getAddress());

        TextView text = new TextView(this);
        text.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        text.setText(info.toString());
        row.addView(text);

        if (isRegistered) {
            Button configBtn = new Button(this);
            configBtn.setText("설정");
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
        button.setText(isRegistered ? "해제" : "등록");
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
            leNote.setText("현재 LE Audio (LC3) 연결 중 — 저장된 설정은 A2DP(LDAC 등) 전환 후 적용돼요.");
            leNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            leNote.setPadding(0, 0, 0, dp(8));
            root.addView(leNote);
        } else if (isConnected && a2dp != null) {
            String supported = Codec.describeSupported(a2dp, device);
            if (supported != null) {
                TextView supView = new TextView(this);
                supView.setText("지원 코덱: " + supported);
                supView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                supView.setPadding(0, 0, 0, dp(8));
                root.addView(supView);
            }
        }

        LinearLayout ldacBox = new LinearLayout(this);
        ldacBox.setOrientation(LinearLayout.VERTICAL);

        Spinner dialogCodecSpinner = addDialogSpinnerRow(root, "코덱", CODEC_LABELS, CODEC_VALUES, chosen[0], value -> {
            chosen[0] = value;
            updateLdacVisibility(ldacBox, value);
        });
        addDialogSpinnerRow(ldacBox, "샘플링 주파수", RATE_LABELS, RATE_VALUES, chosen[1], value -> chosen[1] = value);
        addDialogSpinnerRow(ldacBox, "비트", BITS_LABELS, BITS_VALUES, chosen[2], value -> chosen[2] = value);
        addDialogSpinnerRow(ldacBox, "비트레이트", QUALITY_LABELS, QUALITY_VALUES, chosen[3], value -> chosen[3] = value);
        updateLdacVisibility(ldacBox, chosen[0]);
        root.addView(ldacBox);
        dialogCodecSpinner.setTag(address);

        CheckBox dialogDiscoveryFixBox = new CheckBox(this);
        dialogDiscoveryFixBox.setText("LDAC Discovery Fix");
        dialogDiscoveryFixBox.setChecked(initial.ldacDiscoveryFix);
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        checkLp.topMargin = dp(8);
        dialogDiscoveryFixBox.setLayoutParams(checkLp);
        root.addView(dialogDiscoveryFixBox);

        TextView discoveryDesc = new TextView(this);
        discoveryDesc.setText("LDAC 미인식 시 저볼륨 화이트 노이즈 0.5초 재생 후 재확인 (최대 5회)");
        discoveryDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        discoveryDesc.setAlpha(0.75f);
        discoveryDesc.setPadding(dp(32), 0, 0, dp(4));
        root.addView(discoveryDesc);

        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(Devices.name(device) + " 설정")
                .setView(root)
                .setPositiveButton(canApplyNow ? "저장 및 적용" : "저장", (d, which) -> {
                    Prefs.Target updated = new Prefs.Target(
                            chosen[0], chosen[1], chosen[2], chosen[3], dialogDiscoveryFixBox.isChecked());
                    prefs.setDeviceTarget(address, updated);
                    prefs.log(Devices.name(device) + ": 개별 설정 저장 (" + updated.describe() + ")");
                    refresh();
                    if (canApplyNow) {
                        applyDevice(address);
                    }
                })
                .setNegativeButton("취소", null);

        if (prefs.hasDeviceTarget(address)) {
            dialog.setNeutralButton("기본값 복원", (d, which) -> {
                prefs.clearDeviceTarget(address);
                prefs.log(Devices.name(device) + ": 기본값(LDAC · 96kHz · 32bit · 990kbps)으로 복원");
                refresh();
                if (canApplyNow) {
                    applyDevice(address);
                }
            });
        }

        dialog.show();
    }

    private Spinner addDialogSpinnerRow(LinearLayout parent, String labelText,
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
        return spinner;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Asks the system to associate the device with this app; the user confirms in a system dialog. */
    private void register(BluetoothDevice device) {
        if (cdm == null) {
            toast("이 기기는 기기 등록(컴패니언)을 지원하지 않아요.");
            return;
        }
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
                    toast("등록 창을 열지 못했어요.");
                }
            }

            @Override
            public void onAssociationCreated(AssociationInfo info) {
                prefs.log(Devices.name(device) + ": 기기 등록됨");
                refresh();
                // Give the Bluetooth stack a moment to see the new association.
                handler.postDelayed(MainActivity.this::applyNow, 800);
            }

            @Override
            public void onFailure(CharSequence error) {
                toast("등록 실패: " + error);
            }
        });
    }

    private void unregister(int associationId, String address) {
        try {
            cdm.disassociate(associationId);
            prefs.clearDeviceTarget(address);
        } catch (RuntimeException e) {
            toast("해제 실패: " + e.getMessage());
        }
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ASSOCIATE) {
            refreshSoon(300);
        }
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
                        .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
                try {
                    startForegroundService(service);
                } catch (RuntimeException e) {
                    prefs.log("감시 시작 실패: " + e);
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
            prefs.log("서비스 시작 실패: " + e);
        }
    }

    /** Applies each device's target settings to every connected, registered device right now. */
    private void applyNow() {
        if (a2dp == null || !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            toast("블루투스 오디오에 아직 연결하지 못했어요.");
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
                prefs.log("서비스 시작 실패: " + e);
            }
        }
        if (handled == 0) {
            toast(skippedLeAudio > 0
                    ? "LE Audio (LC3) 연결 중이라 A2DP 설정을 건너뛰었어요."
                    : "연결된 등록 기기가 없어요.");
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
