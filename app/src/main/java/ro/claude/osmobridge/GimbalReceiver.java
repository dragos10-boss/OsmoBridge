package ro.claude.osmobridge;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Pornește serviciul și paznicul când gimbalul (OM7P…) se conectează prin Bluetooth. La deconectare
 * pornește un cronometru de 10 secunde (vezi Watchdog), ca o întrerupere scurtă să nu conteze.
 */
public class GimbalReceiver extends BroadcastReceiver {
    static boolean isGimbal(String name) {
        return name != null && (name.startsWith("OM7P") || name.toLowerCase().contains("osmo"));
    }

    /** E gimbalul conectat acum? Dacă nu putem afla, răspundem da: mai bine rămâne pornit. */
    @android.annotation.SuppressLint("MissingPermission")
    static boolean gimbalPresent(Context c) {
        try {
            android.bluetooth.BluetoothManager bm = c.getSystemService(android.bluetooth.BluetoothManager.class);
            for (BluetoothDevice d : bm.getAdapter().getBondedDevices()) {
                if (isGimbal(d.getName()) && bm.getConnectionState(d, android.bluetooth.BluetoothProfile.GATT)
                        == android.bluetooth.BluetoothProfile.STATE_CONNECTED) return true;
            }
            return false;
        } catch (Exception e) {
            DebugLog.w("nu pot afla daca gimbalul e conectat: " + e);
            return true;
        }
    }

    @Override
    public void onReceive(Context c, Intent i) {
        DebugLog.init(c);
        String action = i.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            if (gimbalPresent(c)) Watchdog.onGimbalConnected(c);
            else Watchdog.onGimbalGone(c);
            return;
        }
        boolean connected = BluetoothDevice.ACTION_ACL_CONNECTED.equals(action);
        if (!connected && !BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) return;

        String name = null;
        try {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (d != null) name = d.getName();
        } catch (SecurityException e) {
            DebugLog.w("fara permisiune Bluetooth: " + e);
        }
        DebugLog.w("bluetooth " + (connected ? "conectat: " : "deconectat: ") + name);
        // La oprirea Bluetooth-ului numele poate lipsi: atunci ne uităm dacă gimbalul mai e conectat.
        if (!isGimbal(name) && (connected || name != null || gimbalPresent(c))) return;

        if (!connected) {
            Watchdog.onGimbalGone(c);
        } else {
            Watchdog.onGimbalConnected(c);
            PendingResult pr = goAsync();
            ServiceSwitch.ensureRunningAsync(c, pr::finish);
        }
    }
}
