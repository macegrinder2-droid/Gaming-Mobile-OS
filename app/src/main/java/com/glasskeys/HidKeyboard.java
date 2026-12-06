package com.glasskeys;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Turns the phone into a standard Bluetooth keyboard using Android's HID Device profile (Android 9+).
 * The computer sees a normal keyboard, so it needs no extra software.
 */
@SuppressLint("MissingPermission")
public class HidKeyboard {

    public interface Listener { void onState(String json); }

    // Standard boot-keyboard report descriptor, report ID 1:
    // [modifiers][reserved][key1..key6], plus 5 LED output bits from the host.
    private static final byte[] DESCRIPTOR = bytes(
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
            0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02,
            0x95, 0x01, 0x75, 0x03, 0x91, 0x01,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
            0xC0);
    private static final int REPORT_ID = 1;

    private static final Map<String, Integer> USAGE = new HashMap<>();
    private static final Map<String, Integer> MODS = new HashMap<>();
    static {
        for (char c = 'A'; c <= 'Z'; c++) USAGE.put("Key" + c, 0x04 + (c - 'A'));
        for (int d = 1; d <= 9; d++) USAGE.put("Digit" + d, 0x1E + d - 1);
        USAGE.put("Digit0", 0x27);
        USAGE.put("Enter", 0x28); USAGE.put("Escape", 0x29); USAGE.put("Backspace", 0x2A);
        USAGE.put("Tab", 0x2B); USAGE.put("Space", 0x2C); USAGE.put("Minus", 0x2D);
        USAGE.put("Equal", 0x2E); USAGE.put("BracketLeft", 0x2F); USAGE.put("BracketRight", 0x30);
        USAGE.put("Backslash", 0x31); USAGE.put("Semicolon", 0x33); USAGE.put("Quote", 0x34);
        USAGE.put("Backquote", 0x35); USAGE.put("Comma", 0x36); USAGE.put("Period", 0x37);
        USAGE.put("Slash", 0x38); USAGE.put("CapsLock", 0x39);
        for (int f = 1; f <= 12; f++) USAGE.put("F" + f, 0x3A + f - 1);
        USAGE.put("Insert", 0x49); USAGE.put("Home", 0x4A); USAGE.put("PageUp", 0x4B);
        USAGE.put("Delete", 0x4C); USAGE.put("End", 0x4D); USAGE.put("PageDown", 0x4E);
        USAGE.put("ArrowRight", 0x4F); USAGE.put("ArrowLeft", 0x50);
        USAGE.put("ArrowDown", 0x51); USAGE.put("ArrowUp", 0x52);
        USAGE.put("ContextMenu", 0x65);

        MODS.put("ControlLeft", 0x01); MODS.put("ShiftLeft", 0x02);
        MODS.put("AltLeft", 0x04); MODS.put("MetaLeft", 0x08);
        MODS.put("ControlRight", 0x10); MODS.put("ShiftRight", 0x20);
        MODS.put("AltRight", 0x40); MODS.put("MetaRight", 0x80);
    }

    private final Context ctx;
    private final Listener listener;
    private final SharedPreferences prefs;
    private final Executor exec = Executors.newSingleThreadExecutor();

    private BluetoothAdapter adapter;
    private BluetoothHidDevice hid;
    private BluetoothDevice host;
    private boolean registered;
    private boolean proxyRequested;
    private boolean receiverOn;
    private String status = "starting";
    private boolean scanning;
    private String pairing = "";
    private final List<BluetoothDevice> found = new ArrayList<>();

    private final Set<Integer> keys = new LinkedHashSet<>();
    private int mods = 0;

    public HidKeyboard(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.prefs = ctx.getSharedPreferences("glasskeys", Context.MODE_PRIVATE);
    }

    // ---------- lifecycle ----------

    public synchronized void start() {
        BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
        adapter = bm == null ? null : bm.getAdapter();
        if (!receiverOn) {
            IntentFilter f = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            f.addAction(BluetoothDevice.ACTION_FOUND);
            f.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
            f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            ctx.registerReceiver(receiver, f);
            receiverOn = true;
        }
        if (adapter == null) { status = "nobt"; emit(); return; }
        if (!adapter.isEnabled()) { status = "btoff"; emit(); return; }
        status = "starting";
        emit();
        if (hid == null && !proxyRequested) {
            proxyRequested = true;
            boolean ok = adapter.getProfileProxy(ctx, serviceListener, BluetoothProfile.HID_DEVICE);
            if (!ok) { proxyRequested = false; status = "unsupported"; emit(); }
        } else if (hid != null && !registered) {
            register();
        }
    }

    public synchronized void stop() {
        try {
            if (hid != null) {
                if (host != null) hid.disconnect(host);
                hid.unregisterApp();
                adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
            }
        } catch (Exception ignored) { }
        hid = null; host = null; registered = false; proxyRequested = false;
        if (receiverOn) { try { ctx.unregisterReceiver(receiver); } catch (Exception ignored) { } receiverOn = false; }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) {
                int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                if (s == BluetoothAdapter.STATE_ON) start();
                else if (s == BluetoothAdapter.STATE_OFF) {
                    synchronized (HidKeyboard.this) {
                        hid = null; host = null; registered = false; proxyRequested = false; status = "btoff";
                    }
                    emit();
                }
            } else if (BluetoothDevice.ACTION_FOUND.equals(i.getAction())) {
                @SuppressWarnings("deprecation")
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) synchronized (HidKeyboard.this) {
                    boolean have = false;
                    for (BluetoothDevice x : found) if (x.getAddress().equals(d.getAddress())) have = true;
                    if (!have && d.getBondState() != BluetoothDevice.BOND_BONDED) found.add(d);
                }
                emit();
            } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(i.getAction())) {
                synchronized (HidKeyboard.this) { scanning = true; }
                emit();
            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(i.getAction())) {
                synchronized (HidKeyboard.this) { scanning = false; }
                emit();
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                @SuppressWarnings("deprecation")
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int bs = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                if (d != null && bs == BluetoothDevice.BOND_BONDED) {
                    synchronized (HidKeyboard.this) {
                        found.removeIf(x -> x.getAddress().equals(d.getAddress()));
                        pairing = "";
                    }
                    // Paired: connect as a keyboard right away.
                    connect(d.getAddress());
                } else if (d != null && bs == BluetoothDevice.BOND_NONE) {
                    synchronized (HidKeyboard.this) { pairing = ""; }
                }
                emit();
            } else {
                emit();
            }
        }
    };

    private final BluetoothProfile.ServiceListener serviceListener = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            synchronized (HidKeyboard.this) { hid = (BluetoothHidDevice) proxy; }
            register();
        }
        @Override public void onServiceDisconnected(int profile) {
            synchronized (HidKeyboard.this) { hid = null; host = null; registered = false; proxyRequested = false; status = "starting"; }
            emit();
        }
    };

    private synchronized void register() {
        if (hid == null) return;
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "Glass Keys", "Glass Keys Bluetooth keyboard", "Glass Keys",
                BluetoothHidDevice.SUBCLASS1_KEYBOARD, DESCRIPTOR);
        boolean ok = hid.registerApp(sdp, null, null, exec, callback);
        if (!ok) { status = "unsupported"; emit(); }
    }

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override public void onAppStatusChanged(BluetoothDevice plugged, boolean reg) {
            synchronized (HidKeyboard.this) {
                registered = reg;
                status = reg ? "ready" : "starting";
            }
            emit();
            if (reg) {
                // Reconnect to the last computer automatically.
                BluetoothDevice target = plugged;
                String last = prefs.getString("last", null);
                if (target == null && last != null && BluetoothAdapter.checkBluetoothAddress(last)) target = adapter.getRemoteDevice(last);
                if (target != null && target.getBondState() == BluetoothDevice.BOND_BONDED) connect(target.getAddress());
            }
        }

        @Override public void onConnectionStateChanged(BluetoothDevice device, int state) {
            synchronized (HidKeyboard.this) {
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    host = device; status = "connected";
                    prefs.edit().putString("last", device.getAddress()).apply();
                    keys.clear(); mods = 0;
                } else if (state == BluetoothProfile.STATE_CONNECTING) {
                    status = "connecting";
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    if (host == null || host.equals(device)) { host = null; status = registered ? "ready" : "starting"; }
                }
            }
            emit();
        }

        @Override public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            synchronized (HidKeyboard.this) {
                if (hid != null) hid.replyReport(device, type, (byte) REPORT_ID, report());
            }
        }

        @Override public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            synchronized (HidKeyboard.this) {
                if (hid != null) hid.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
            }
        }
    };

    // ---------- keys ----------

    public synchronized void keyDown(String code) {
        Integer m = MODS.get(code);
        if (m != null) { mods |= m; send(); return; }
        Integer u = USAGE.get(code);
        if (u == null || keys.contains(u) || keys.size() >= 6) return;
        keys.add(u);
        send();
    }

    public synchronized void keyUp(String code) {
        Integer m = MODS.get(code);
        if (m != null) { mods &= ~m; send(); return; }
        Integer u = USAGE.get(code);
        if (u != null && keys.remove(u)) send();
    }

    public synchronized void releaseAll() {
        keys.clear(); mods = 0; send();
    }

    private byte[] report() {
        byte[] r = new byte[8];
        r[0] = (byte) mods;
        int i = 2;
        for (int k : keys) r[i++] = (byte) k;
        return r;
    }

    private void send() {
        if (hid != null && host != null) hid.sendReport(host, REPORT_ID, report());
    }

    // ---------- connection control ----------

    public synchronized void connect(String address) {
        if (hid == null || adapter == null || !BluetoothAdapter.checkBluetoothAddress(address)) return;
        if (host != null && !host.getAddress().equals(address)) hid.disconnect(host);
        hid.connect(adapter.getRemoteDevice(address));
    }

    /** Phone looks for nearby computers; the user taps one to pair. */
    public synchronized void scan() {
        if (adapter == null || !adapter.isEnabled()) return;
        found.clear();
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        scanning = adapter.startDiscovery();
        emit();
    }

    public synchronized void pair(String address) {
        if (adapter == null || !BluetoothAdapter.checkBluetoothAddress(address)) return;
        BluetoothDevice d = adapter.getRemoteDevice(address);
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) { connect(address); return; }
        pairing = address;
        d.createBond();
        emit();
    }

    public synchronized void disconnect() {
        if (hid != null && host != null) hid.disconnect(host);
    }

    // ---------- state for the UI ----------

    public synchronized String state() {
        try {
            JSONObject o = new JSONObject();
            o.put("status", status);
            o.put("host", host == null ? "" : name(host));
            o.put("hostAddress", host == null ? "" : host.getAddress());
            o.put("phone", adapter == null ? "" : safe(adapter.getName()));
            JSONArray arr = new JSONArray();
            if (adapter != null && adapter.isEnabled()) {
                for (BluetoothDevice d : adapter.getBondedDevices()) {
                    JSONObject j = new JSONObject();
                    j.put("name", name(d));
                    j.put("address", d.getAddress());
                    BluetoothClass bc = d.getBluetoothClass();
                    j.put("pc", bc != null && bc.getMajorDeviceClass() == BluetoothClass.Device.Major.COMPUTER);
                    arr.put(j);
                }
            }
            o.put("paired", arr);
            o.put("scanning", scanning);
            o.put("pairing", pairing);
            JSONArray fa = new JSONArray();
            for (BluetoothDevice d : found) {
                JSONObject j = new JSONObject();
                String n = d.getName();
                j.put("name", n == null || n.isEmpty() ? d.getAddress() : n);
                j.put("address", d.getAddress());
                BluetoothClass bc = d.getBluetoothClass();
                j.put("pc", bc != null && bc.getMajorDeviceClass() == BluetoothClass.Device.Major.COMPUTER);
                j.put("named", n != null && !n.isEmpty());
                fa.put(j);
            }
            o.put("found", fa);
            return o.toString();
        } catch (Exception e) {
            return "{\"status\":\"" + status + "\",\"paired\":[]}";
        }
    }

    private void emit() { listener.onState(state()); }

    private static String name(BluetoothDevice d) {
        String n = d.getName();
        return n == null || n.isEmpty() ? d.getAddress() : n;
    }

    private static String safe(String s) { return s == null ? "" : s; }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }
}
