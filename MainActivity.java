package com.salem.animalrace;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** يعرض اللعبة (assets/index.html) ويوصلها بالبلوتوث. الهاتف المضيف يستقبل حتى 3 هواتف. */
public class MainActivity extends Activity {
    private static final UUID ROOM = UUID.fromString("6f1d2c1e-8a53-4b0e-9d6b-52a7c0e4b7a1");
    private static final int REQ_PERM = 1, REQ_ENABLE = 2, REQ_VISIBLE = 3, MAX_GUESTS = 3;

    private WebView web;
    private BluetoothAdapter adapter;
    private Runnable pending;
    private BluetoothServerSocket server;
    private final Map<Integer, BluetoothSocket> links = new ConcurrentHashMap<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private volatile int session = 0;
    private int nextId = 1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = manager == null ? null : manager.getAdapter();

        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        registerReceiver(receiver, filter);

        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "BT");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(receiver);
        closeAll();
        writer.shutdown();
        web.destroy();
        web = null;
        super.onDestroy();
    }

    /** الأوامر التي تطلبها اللعبة. */
    private class Bridge {
        @JavascriptInterface
        public void host() { runOnUiThread(() -> ready(MainActivity.this::openRoom)); }

        @JavascriptInterface
        public void scan() { runOnUiThread(() -> ready(MainActivity.this::findRooms)); }

        @JavascriptInterface
        public void connect(String address) { runOnUiThread(() -> ready(() -> joinRoom(address))); }

        @JavascriptInterface
        public void send(int id, String text) { write(id, text); }

        @JavascriptInterface
        public void stop() { runOnUiThread(MainActivity.this::closeAll); }
    }

    /** يرسل حدثًا إلى اللعبة: bt(النوع، الرقم، النص). */
    private void event(String type, int id, String text) {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(
                "bt(" + JSONObject.quote(type) + "," + id + "," + JSONObject.quote(text) + ")", null);
        });
    }

    // ---------- الأذونات وتشغيل البلوتوث ----------

    private String[] permissions() {
        if (Build.VERSION.SDK_INT >= 31) return new String[]{
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE};
        return new String[]{
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private void ready(Runnable action) {
        if (adapter == null) { event("err", 0, "none"); return; }
        for (String p : permissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                pending = action;
                requestPermissions(permissions(), REQ_PERM);
                return;
            }
        }
        if (!adapter.isEnabled()) {
            pending = action;
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
            return;
        }
        action.run();
    }

    private void resumePending(boolean ok, String error) {
        Runnable action = pending;
        pending = null;
        if (action == null) return;
        if (ok) ready(action); else event("err", 0, error);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != REQ_PERM) return;
        boolean ok = results.length > 0;
        for (int r : results) ok &= r == PackageManager.PERMISSION_GRANTED;
        resumePending(ok, "perm");
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_ENABLE) resumePending(result == RESULT_OK, "off");
        if (code == REQ_VISIBLE && result == RESULT_CANCELED) event("err", 0, "hidden");
    }

    // ---------- المضيف ----------

    private void openRoom() {
        closeAll();
        final int mine = session;
        final BluetoothServerSocket socket;
        try {
            socket = adapter.listenUsingInsecureRfcommWithServiceRecord("AnimalRace", ROOM);
        } catch (IOException | SecurityException e) {
            event("err", 0, "room");
            return;
        }
        server = socket;
        String name = adapter.getName();
        event("room", 0, name == null ? "" : name);
        Intent visible = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
        visible.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
        startActivityForResult(visible, REQ_VISIBLE);

        new Thread(() -> {
            while (mine == session) {
                try {
                    BluetoothSocket guest = socket.accept();
                    if (mine != session || links.size() >= MAX_GUESTS) { close(guest); continue; }
                    listen(nextId++, guest, mine);
                } catch (IOException e) {
                    return;
                }
            }
        }).start();
    }

    // ---------- الضيف ----------

    private void findRooms() {
        closeAll();
        if (Build.VERSION.SDK_INT >= 28 && Build.VERSION.SDK_INT <= 30) {
            LocationManager location = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (location != null && !location.isLocationEnabled()) event("err", 0, "loc");
        }
        for (BluetoothDevice d : adapter.getBondedDevices()) found(d);
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        if (!adapter.startDiscovery()) event("scanend", 0, "");
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) found(d);
            } else {
                event("scanend", 0, "");
            }
        }
    };

    private void found(BluetoothDevice device) {
        try {
            String name = device.getName();
            BluetoothClass kind = device.getBluetoothClass();
            int major = kind == null ? BluetoothClass.Device.Major.UNCATEGORIZED : kind.getMajorDeviceClass();
            boolean phone = major == BluetoothClass.Device.Major.PHONE
                || major == BluetoothClass.Device.Major.COMPUTER
                || major == BluetoothClass.Device.Major.UNCATEGORIZED;
            if (name != null && phone) event("found", 0, device.getAddress() + "|" + name);
        } catch (SecurityException ignored) {
        }
    }

    private void joinRoom(String address) {
        closeAll();
        final int mine = session;
        adapter.cancelDiscovery();
        new Thread(() -> {
            BluetoothSocket socket = null;
            try {
                socket = adapter.getRemoteDevice(address).createInsecureRfcommSocketToServiceRecord(ROOM);
                socket.connect();
                if (mine != session) { close(socket); return; }
                listen(0, socket, mine);
            } catch (IOException | RuntimeException e) {
                close(socket);
                if (mine == session) event("err", 0, "connect");
            }
        }).start();
    }

    // ---------- نقل الرسائل: سطر لكل رسالة ----------

    private void listen(int id, BluetoothSocket socket, int mine) {
        links.put(id, socket);
        event("open", id, "");
        new Thread(() -> {
            try {
                BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null) if (mine == session) event("msg", id, line);
            } catch (IOException ignored) {
            }
            close(socket);
            if (mine == session) {
                links.remove(id);
                event("close", id, "");
            }
        }).start();
    }

    /** id = -1 يرسل للجميع. */
    private void write(int id, String text) {
        final byte[] bytes = (text + "\n").getBytes(StandardCharsets.UTF_8);
        writer.execute(() -> {
            for (Map.Entry<Integer, BluetoothSocket> link : links.entrySet()) {
                if (id != -1 && id != link.getKey()) continue;
                try {
                    link.getValue().getOutputStream().write(bytes);
                } catch (IOException e) {
                    close(link.getValue());
                }
            }
        });
    }

    private void closeAll() {
        session++;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        server = null;
        for (BluetoothSocket s : links.values()) close(s);
        links.clear();
        try {
            if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (SecurityException ignored) {
        }
    }

    private static void close(BluetoothSocket socket) {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }
}
