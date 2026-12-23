package ro.claude.osmobridge;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;

import java.io.File;
import java.io.FileWriter;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Ascultă canalul Bluetooth propriu al gimbalului (serviciul FFF0, mesaje DUML), în paralel cu
 * „telecomanda” HID pe care o vede telefonul. De aici vin apăsările (04/57). Singurul lucru pe care
 * i-l trimite e starea camerei: „se filmează” / „nu se filmează”; nicio comandă de mișcare.
 * Formatul mesajelor: om-research (alkersan) și osmo-remote (shaun-xenon), ambele licență MIT.
 */
@SuppressLint("MissingPermission")
final class DjiLink {
    interface Listener {
        void onPacket(int cmdSet, int cmd, byte[] payload);
        /** Rotița: viteza (încet ~10–50, repede 200–400) și poziția adunată de la ultima oprire. */
        void onWheel(int speed, int pos);
    }

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long RETRY_MS = 5000;

    private final Context ctx;
    private final Handler h;
    private final Listener listener;
    private BluetoothGatt gatt;
    static volatile boolean connected;      // pentru ecranul aplicației
    private boolean stopped;
    // Gimbalul trimite câteva mesaje pe secundă cât e conectat. Dacă tace, legătura s-a blocat
    // („conectat”, dar fără apăsări): o refacem. Cronometrul se reia la fiecare mesaj primit.
    private static final long SILENCE_MS = 8000, SILENCE_MAX_MS = 60_000;
    private long silenceMs = SILENCE_MS;
    private final Runnable silent = this::onSilence;
    boolean muteForTest;
    private final ArrayDeque<BluetoothGattDescriptor> toEnable = new ArrayDeque<>();
    private byte[] buf = new byte[0];

    DjiLink(Context ctx, Handler h, Listener listener) {
        this.ctx = ctx;
        this.h = h;
        this.listener = listener;
    }

    void start() {
        stopped = false;
        connect();
    }

    private void onSilence() {
        if (stopped || gatt == null) return;
        DebugLog.w("dji: gimbalul tace de " + silenceMs / 1000 + " s, refac legatura");
        silenceMs = Math.min(SILENCE_MAX_MS, silenceMs * 2);   // dacă tace mereu, încercăm tot mai rar
        muteForTest = false;
        again();
        h.removeCallbacks(retry);
        h.postDelayed(retry, 500);
    }

    void stop() {
        stopped = true;
        h.removeCallbacks(retry);
        h.removeCallbacks(silent);
        close();
    }

    private final Runnable retry = this::connect;

    private void close() {
        connected = false;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        buf = new byte[0];
        toEnable.clear();
        out.clear();
        aliveCount = 0;
        ready = false;
        h.removeCallbacks(alive);
        h.removeCallbacks(silent);
    }

    private void again() {
        close();
        h.removeCallbacks(retry);
        if (!stopped) h.postDelayed(retry, RETRY_MS);
    }

    private void connect() {
        if (stopped || gatt != null) return;
        try {
            BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
            BluetoothDevice dev = null;
            for (BluetoothDevice d : bm.getAdapter().getBondedDevices()) {
                // Doar dacă e deja conectat ca telecomandă; nu trezim gimbalul noi.
                if (GimbalReceiver.isGimbal(d.getName())
                        && bm.getConnectionState(d, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED) dev = d;
            }
            if (dev == null) { again(); return; }
            DebugLog.w("dji: ma conectez");
            gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
            h.postDelayed(silent, silenceMs);
        } catch (Exception e) {
            DebugLog.w("dji: " + e);
            again();
        }
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        // Totul pe firul nostru și doar pentru legătura curentă: un răspuns întârziat de la una veche
        // ar strica starea celei noi.
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            h.post(() -> { if (g == gatt) stateChanged(g, status, state); });
        }

        private void stateChanged(BluetoothGatt g, int status, int state) {
            connected = state == BluetoothProfile.STATE_CONNECTED;
            DebugLog.w("dji: stare=" + state + " status=" + status);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                if (!g.requestMtu(247)) g.discoverServices();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                if (!stopped && !GimbalReceiver.gimbalPresent(ctx)) Watchdog.onGimbalGone(ctx);
                again();
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            DebugLog.w("dji: mtu=" + mtu);
            g.discoverServices();
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            h.post(() -> { if (g == gatt) subscribe(g); });
        }

        private void subscribe(BluetoothGatt g) {
            toEnable.clear();
            for (BluetoothGattService s : g.getServices()) {
                String su = s.getUuid().toString();
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    DebugLog.w("dji: " + su.substring(4, 8) + "/" + c.getUuid().toString().substring(4, 8)
                            + " prop=" + Integer.toHexString(c.getProperties()));
                    if ((su.startsWith("0000fff0") || su.startsWith("e600", 4)) && (c.getProperties()
                            & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
                        g.setCharacteristicNotification(c, true);
                        if (d != null) toEnable.add(d);
                        else DebugLog.w("dji: fara CCCD " + c.getUuid());
                    }
                }
            }
            enableNext(g);
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            DebugLog.w("dji: ascult " + d.getCharacteristic().getUuid().toString().substring(4, 8) + " status=" + status);
            h.post(() -> { if (g == gatt) enableNext(g); });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            h.post(() -> { if (g == gatt && !muteForTest) feed(v); });
        }
    };

    private int seq = 1;

    /**
     * „Sunt aici”, ca aplicația DJI: de două ori pe secundă. Cât îl primește, gimbalul trimite rotița
     * adevărată (04/69: viteză și poziție, ~60 pe secundă) în locul tastelor de zoom. Găsit în
     * jurnalul Bluetooth al aplicației DJI Mimo; primul 04/69 vine la 39 ms după primul mesaj.
     */
    private static final long ALIVE_MS = 500;
    /**
     * Doar cât camera Honor e în față. În modul ăsta gimbalul trimite TOATE butoanele către aplicație,
     * nu ca taste către telefon; în alte aplicații trebuie să rămână o telecomandă obișnuită.
     */
    private volatile boolean wantWheel;
    private boolean ready;               // ascultăm deja canalele

    void setWheel(boolean on) {
        h.post(() -> {
            if (on == wantWheel) return;
            wantWheel = on;
            DebugLog.w("dji: rotita " + (on ? "ceruta" : "lasata"));
            h.removeCallbacks(alive);
            aliveCount = 0;
            if (on && ready) alive.run();
        });
    }

    /** Gimbalul trimite acum butoanele către noi, nu ca taste. */
    boolean appMode() { return wantWheel && connected && aliveCount > 1; }
    private int aliveCount;
    /** Prezentarea aplicației DJI, în ordinea ei: „către set comandă date”. */
    private static final String INTRO = "f0 00 2b 0400;03 03 da 05ffffffff;"
            + "04 04 12 77fe0000000000d60000000000000000000000000000000000000000000000000000;04 04 10 0a;04 00 4a ea070c170b3306;"
            + "04 04 12 66fe0000000000000000000000000000100000000000000000000000000000000000;"
            + "04 04 12 66fe0000000000000000000000000000180000000000000000000000000000000000;"
            + "04 04 12 66fe0000000000000000800000000000180000000000000000000000000000000000;"
            + "04 04 12 66fe0000000000000000800000000010180000000000000000000000000000000000;"
            + "04 04 12 66fe0000000000000000800000000018180000000000000000000000000000000000;"
            + "27 00 4f 0400000000ffffffff;27 12 0c;04 00 32 11;04 04 65 010100;"
            + "07 07 bd 01000b0001000101000401000501000701000801000901000a01000c01000d0100160100;"
            + "27 12 07;27 00 34 0101000000000000;04 00 0c 00;27 00 0c 00;04 00 32 11";
    private final Runnable alive = this::sendAlive;

    private void sendAlive() {
        if (stopped || gatt == null || !wantWheel) return;
        if (aliveCount++ == 0) {
            long t = 0;
            for (String one : Prefs.get(ctx).getString("prez", INTRO).split(";")) {
                String[] x = one.trim().split(" ");
                byte[] d = new byte[x.length > 3 ? x[3].length() / 2 : 0];
                for (int k = 0; k < d.length; k++) d[k] = (byte) Integer.parseInt(x[3].substring(2 * k, 2 * k + 2), 16);
                h.postDelayed(() -> send(0x02, Integer.parseInt(x[0], 16), 0x40, Integer.parseInt(x[1], 16),
                        Integer.parseInt(x[2], 16), d), t += 30);
            }
            h.postDelayed(alive, t + 200);
            return;
        }
        send(0x02, 0x27, 0x00, 0x00, 0x00, new byte[]{2, 0});
        aliveCount++;
        h.postDelayed(alive, ALIVE_MS);
    }

    boolean send(int to, int set, int cmd, byte[] pay) { return send(0x02, to, 0x40, set, cmd, pay); }

    /**
     * Anunț de stare a camerei (02/80, ca la camerele DJI): conectată și, dacă e cazul, filmează.
     * `from`: 0x01 = cameră, 0x02 = aplicație.
     */
    boolean sendCameraState(int from, int to, boolean rec, int seconds) {
        byte[] p = new byte[37];
        int st = 0x0001 | 0x0200 | (rec ? 0x0080 : 0);     // conectată, card prezent, filmează
        p[0] = (byte) st; p[1] = (byte) (st >> 8);
        p[4] = 1;                                          // modul video
        p[7] = 0x40; p[11] = 0x20;                         // spațiu total / liber, orientativ
        p[13] = 0x03; p[17] = 0x0e;                        // poze și secunde rămase
        p[29] = (byte) seconds; p[30] = (byte) (seconds >> 8);
        return send(from, to, 0x00, 0x02, 0x80, p);
    }

    /** Construiește și trimite un cadru DUML. Atribut 0x40 = cere răspuns, 0 = simplu anunț. */
    private boolean send(int from, int to, int attr, int set, int cmd, byte[] pay) {
        int s = seq;
        seq = seq + 1 & 0xffff;
        return sendSeq(from, to, attr, set, cmd, pay, s);
    }

    private boolean sendSeq(int from, int to, int attr, int set, int cmd, byte[] pay, int num) {
        BluetoothGatt g = gatt;
        if (g == null) return false;
        BluetoothGattService s = g.getService(UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"));
        BluetoothGattCharacteristic c = s == null ? null
                : s.getCharacteristic(UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb"));
        if (c == null) return false;
        int len = 13 + pay.length;
        byte[] b = new byte[len];
        b[0] = 0x55; b[1] = (byte) len; b[2] = (byte) (len >> 8 | 1 << 2);
        b[3] = (byte) crc(b, 0, 3, 0x77, 0x8c);
        b[4] = (byte) from; b[5] = (byte) to; b[6] = (byte) num; b[7] = (byte) (num >> 8);
        b[8] = (byte) attr; b[9] = (byte) set; b[10] = (byte) cmd;
        System.arraycopy(pay, 0, b, 11, pay.length);
        int k = crc(b, 0, len - 2, 0x3692, 0x8408);   // peste tot cadrul, cu tot cu antet
        b[len - 2] = (byte) k; b[len - 1] = (byte) (k >> 8);
        h.post(() -> { out.add(b); flush(); });
        return true;
    }

    // Bluetooth-ul refuză o scriere cât e ocupat cu alta: ținem mesajele la coadă și reîncercăm.
    private final ArrayDeque<byte[]> out = new ArrayDeque<>();
    private final Runnable flush = this::flush;

    private void flush() {
        h.removeCallbacks(flush);
        BluetoothGatt g = gatt;
        BluetoothGattService s = g == null ? null : g.getService(UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"));
        BluetoothGattCharacteristic c = s == null ? null
                : s.getCharacteristic(UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb"));
        if (c == null || out.size() > 200) { out.clear(); return; }
        if (out.isEmpty()) return;
        try {
            if (g.writeCharacteristic(c, out.peek(), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == 0) out.poll();
        } catch (RuntimeException e) {       // Bluetooth-ul tocmai a fost oprit
            DebugLog.w("dji: scriere esuata " + e);
            out.clear();
            again();
            return;
        }
        if (!out.isEmpty()) h.postDelayed(flush, 8);
    }

    private static int crc(byte[] b, int from, int to, int init, int poly) {
        int k = init;
        for (int i = from; i < to; i++) {
            k ^= b[i] & 0xff;
            for (int j = 0; j < 8; j++) k = (k & 1) != 0 ? k >>> 1 ^ poly : k >>> 1;
        }
        return k;
    }

    private void enableNext(BluetoothGatt g) {
        BluetoothGattDescriptor d = toEnable.poll();
        if (d != null) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        else { ready = true; h.removeCallbacks(alive); h.postDelayed(alive, 100); }     // ascultăm tot: ne prezentăm
    }

    /** Cadru DUML: 55, lungime (10 biți), crc8, sursă, destinație, seq(2), atribute, set, cmd, date, crc16. */
    private void feed(byte[] v) {
        silenceMs = SILENCE_MS;
        h.removeCallbacks(silent);
        h.postDelayed(silent, silenceMs);
        byte[] b = new byte[buf.length + v.length];
        System.arraycopy(buf, 0, b, 0, buf.length);
        System.arraycopy(v, 0, b, buf.length, v.length);
        int p = 0;
        while (b.length - p >= 4) {
            if (b[p] != 0x55) { p++; continue; }
            int len = ((b[p + 1] & 0xff) | (b[p + 2] & 0xff) << 8) & 0x3ff;
            if (len < 13) { p++; continue; }
            if (b.length - p < len) break;
            byte[] pay = java.util.Arrays.copyOfRange(b, p + 11, p + len - 2);
            int set = b[p + 9] & 0xff, cmd = b[p + 10] & 0xff;
            if (DebugLog.verbose) sniff(b[p + 4] & 0xff, b[p + 5] & 0xff, set, cmd, pay);
            if (set == 0 && cmd == 0 && (b[p + 8] & 0x80) == 0 && pay.length > 0 && pay[0] == 0x11) {
                // Gimbalul întreabă „mai ești?”: confirmăm cu același număr de mesaj.
                sendSeq(0x02, b[p + 4] & 0xff, 0xc0, 0, 0, new byte[]{0, 0x11}, (b[p + 6] & 0xff) | (b[p + 7] & 0xff) << 8);
            } else if (set == 4 && cmd == 0x69 && pay.length >= 11 && pay[0] == 0x0f && pay[6] == 0x11) {
                listener.onWheel((short) ((pay[4] & 0xff) | pay[5] << 8), (short) ((pay[9] & 0xff) | pay[10] << 8));
            }
            listener.onPacket(set, cmd, pay);
            p += len;
        }
        buf = java.util.Arrays.copyOfRange(b, p, b.length);
        if (buf.length > 2048) buf = new byte[0];
    }

    // Jurnal pentru descoperire (doar în modul amănunțit): files/duml.log, câte o linie la fiecare schimbare.
    private final Map<Integer, String> last = new HashMap<>();
    private void sniff(int from, int to, int set, int cmd, byte[] pay) {
        StringBuilder sb = new StringBuilder();
        for (byte x : pay) sb.append(String.format("%02x", x));
        String s = sb.toString();
        if (s.equals(last.put(set << 8 | cmd, s))) return;
        File f = new File(ctx.getFilesDir(), "duml.log");
        if (f.length() > 4_000_000) f.delete();
        try (FileWriter w = new FileWriter(f, true)) {
            w.write(android.os.SystemClock.uptimeMillis() + String.format(" %02x>%02x %02x/%02x ", from, to, set, cmd) + s + "\n");
        } catch (Exception ignored) { }
    }
}
