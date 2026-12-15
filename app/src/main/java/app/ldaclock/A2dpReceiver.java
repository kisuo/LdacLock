package app.ldaclock;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothLeAudio;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts or updates the lock service when a registered device connects over A2DP or LE Audio. */
public class A2dpReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        boolean isA2dp = BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action);
        boolean isLeAudio = BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED.equals(action);
        if (!isA2dp && !isLeAudio) {
            return;
        }
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        if (device == null) {
            return;
        }
        int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
        Prefs prefs = new Prefs(context);

        if (state == BluetoothProfile.STATE_CONNECTED) {
            if (!prefs.enabled() || !Devices.isRegistered(context, device.getAddress())) {
                return;
            }
            String serviceAction = isLeAudio
                    ? LockService.ACTION_LE_AUDIO_CONNECTED
                    : LockService.ACTION_CONNECTED;
            Intent service = new Intent(context, LockService.class)
                    .setAction(serviceAction)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                context.startForegroundService(service);
            } catch (RuntimeException e) {
                prefs.log(context.getString(R.string.log_service_start_failed, e.toString()));
            }
        } else if (state == BluetoothProfile.STATE_DISCONNECTED && LockService.running) {
            String serviceAction = isLeAudio
                    ? LockService.ACTION_LE_AUDIO_DISCONNECTED
                    : LockService.ACTION_DISCONNECTED;
            Intent service = new Intent(context, LockService.class)
                    .setAction(serviceAction)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                context.startService(service);
            } catch (RuntimeException e) {
                // The service stops by itself when its watch window ends.
            }
        }
    }
}
