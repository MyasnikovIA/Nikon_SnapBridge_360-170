package ru.miacomsoft.mysnapbridge360170.pairing;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.DhcpInfo;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * KeyMission 360/170 pairing module (extracted from SnapBridge 360/170):
 * BLE scan -> GATT connect -> LSS authentication (native LsSec-jni) ->
 * read and decrypt CONNECTION_CONFIGURATION (2004) -> join camera Wi-Fi.
 * Classic Bluetooth discovery + createBond is retained for non-LE devices.
 */
public final class PairingManager {
    public interface Listener {
        void onLog(String message);

        void onStatus(String message);

        void onCamerasChanged(List<CameraDevice> cameras);

        void onPairResult(boolean success, String message);
    }

    public static final class CameraDevice {
        public final BluetoothDevice device;
        public final String name;
        public final String address;
        public final int rssi;
        public final int deviceType;

        CameraDevice(BluetoothDevice device, String name, int rssi) {
            this(device, name, rssi, deviceTypeOf(device));
        }

        CameraDevice(BluetoothDevice device, String name, int rssi, int deviceType) {
            this.device = device;
            this.name = name;
            this.address = device.getAddress();
            this.rssi = rssi;
            this.deviceType = deviceType;
        }

        private static int deviceTypeOf(BluetoothDevice device) {
            try {
                return device.getType();
            } catch (SecurityException e) {
                return 0;
            }
        }

        @Override
        public String toString() {
            return name + "   [" + address + "]  RSSI " + rssi;
        }
    }

    private static final String TAG = "MySnapBridge";
    private static final UUID LSS_SERVICE = UUID.fromString("0000DE01-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID LSS_ADV_SERVICE = UUID.fromString("0000DE00-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID AUTH_CHAR = UUID.fromString("00002000-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID POWER_CHAR = UUID.fromString("00002001-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID CLIENT_NAME_CHAR = UUID.fromString("00002002-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID SERVER_NAME_CHAR = UUID.fromString("00002003-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID FEATURE_CHAR = UUID.fromString("00002009-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID CONFIG_CHAR = UUID.fromString("00002004-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID ESTABLISH_CHAR = UUID.fromString("00002005-3DD4-4255-8D62-6DC7B9BD5561");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    private final Context context;
    private final Context uiContext;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, CameraDevice> camerasByName = new LinkedHashMap<>();

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private boolean scanning;
    private final Runnable stopScanTask = this::stopScan;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic authChar;
    private BluetoothGattCharacteristic configChar;
    private BluetoothGattCharacteristic establishChar;
    private BluetoothGattCharacteristic featureChar;
    private BluetoothGattCharacteristic powerChar;
    private BluetoothGattCharacteristic clientNameChar;
    private BluetoothGattCharacteristic serverNameChar;
    private int powerWakeStage;
    private boolean powerSequenceFinished;
    private boolean establishmentPreWifiPhase;
    private boolean establishmentSentBeforeWifi;
    private boolean expectBleDisconnect;
    private int authSessionId;
    private boolean featureClientService;
    private boolean clientNameAttempted;
    private boolean connecting;
    private Runnable wifiPollTask;
    private String cameraName;
    private int cameraDeviceType;
    private byte[] clientNonce;
    private byte[] clientId;
    private boolean bleAuthDone;
    private boolean pairingEnded;
    private Runnable authTimeoutTask;
    private int configReadAttempts;
    private int wifiPollAttempts;
    private WifiManager wifiManager;
    private String cameraWifiSsid;
    private String cameraWifiPassword;
    private int cameraWifiSecurity;
    private boolean secureWifiConfig;
    private volatile boolean ptpRunning;
    private Runnable autoPtpTask;
    private int autoPtpAttempts;
    private boolean usingModernWifi;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback cameraNetworkCallback;
    private Network cameraNetwork;
    private String modernCameraHost;
    private int modernHostAttempts;
    private boolean modernWifiConnected;
    private boolean reconnectMode;
    private int reconnectHostAttempts;

    private BroadcastReceiver classicReceiver;
    private boolean classicReceiverRegistered;
    private BluetoothDevice bondCandidate;
    private boolean bondRequested;
    private Runnable bondTimeoutTask;

    public PairingManager(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.uiContext = (context instanceof Activity) ? context : null;
        this.listener = listener;
        ensureAdapter();
    }

    private void ensureAdapter() {
        if (adapter != null) return;
        try {
            BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = bm == null ? BluetoothAdapter.getDefaultAdapter() : bm.getAdapter();
        } catch (SecurityException e) {
            Log.d(TAG, "getAdapter: " + e);
        }
    }

    public BluetoothAdapter getAdapter() {
        ensureAdapter();
        return adapter;
    }

    private void log(String msg) {
        Log.d(TAG, msg);
        main.post(() -> listener.onLog(msg));
    }

    private void status(String msg) {
        main.post(() -> listener.onStatus(msg));
    }

    private void postCameras() {
        List<CameraDevice> copy = new ArrayList<>(camerasByName.values());
        main.post(() -> listener.onCamerasChanged(copy));
    }

    private void postResult(boolean success, String message) {
        main.post(() -> listener.onPairResult(success, message));
    }

    private static String cleanName(String raw) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7F) {
                sb.append(c);
            } else if (sb.length() > 0) {
                break;
            }
        }
        return sb.toString().trim();
    }

    private String safeDeviceName(BluetoothDevice d) {
        try {
            return cleanName(d.getName());
        } catch (SecurityException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ BLE scan

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            String name = null;
            if (result.getScanRecord() != null) {
                name = cleanName(result.getScanRecord().getDeviceName());
            }
            if (name == null || name.isEmpty()) {
                name = safeDeviceName(device);
            }
            if (name == null || name.isEmpty()) {
                return;
            }
            if (!name.startsWith("KeyMission")) {
                return;
            }
            boolean isNew = !camerasByName.containsKey(name);
            // The camera was discovered and is used over BLE. Android 12+/14 can report
            // DEVICE_TYPE_DUAL or UNKNOWN from BluetoothDevice.getType() for an LE-only
            // KeyMission. Treat every BLE-discovered camera as LE so the flow always
            // continues to LSS/Wi-Fi configuration instead of a useless classic bond.
            camerasByName.put(name,
                    new CameraDevice(device, name, result.getRssi(), BluetoothDevice.DEVICE_TYPE_LE));
            if (isNew) {
                log("BLE found: " + name + " [" + device.getAddress() + "] RSSI "
                        + result.getRssi() + " (transport=LE)");
                postCameras();
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            log("BLE scan failed, errorCode=" + errorCode);
            status("BLE scan failed: " + errorCode);
        }
    };

    public void startScan() {
        if (adapter == null) {
            status("Bluetooth adapter is not available");
            return;
        }
        stopScan();
        try {
            if (!adapter.isEnabled()) {
                status("Bluetooth is OFF");
                return;
            }
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                status("BLE scanner is not available");
                return;
            }
            camerasByName.clear();
            postCameras();
            ScanFilter filterLss = new ScanFilter.Builder()
                    .setServiceUuid(new ParcelUuid(LSS_SERVICE))
                    .build();
            // Normal standby uses DE00; initial pairing uses DE01. Accept both.
            ScanFilter filterAdv = new ScanFilter.Builder()
                    .setServiceUuid(new ParcelUuid(LSS_ADV_SERVICE))
                    .build();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(java.util.Arrays.asList(filterLss, filterAdv), settings, scanCallback);
            scanning = true;
            status("Scanning for KeyMission (BLE)...");
            log("BLE scan started, services=" + LSS_SERVICE + "," + LSS_ADV_SERVICE);
            main.removeCallbacks(stopScanTask);
            main.postDelayed(stopScanTask, 20_000);
        } catch (SecurityException e) {
            scanning = false;
            log("BLE scan permission error: " + e);
            status("No Bluetooth permission");
        }
    }

    public void stopScan() {
        main.removeCallbacks(stopScanTask);
        if (scanner != null && scanning) {
            try {
                scanner.stopScan(scanCallback);
            } catch (SecurityException e) {
                Log.d(TAG, "stopScan: " + e);
            }
        }
        scanning = false;
    }

    // ------------------------------------------------------------------ GATT / LSS auth

    public void connectAndAuth(CameraDevice camera) {
        if (camera == null || adapter == null) return;
        if (connecting) {
            log("connectAndAuth ignored: connection already in progress");
            return;
        }
        connecting = true;
        stopScan();
        cleanupGatt();
        if (autoPtpTask != null) {
            main.removeCallbacks(autoPtpTask);
            autoPtpTask = null;
        }
        if (usingModernWifi) {
            releaseCameraNetwork();
            usingModernWifi = false;
        }
        cameraName = camera.name;
        cameraDeviceType = camera.deviceType;
        bleAuthDone = false;
        pairingEnded = false;
        reconnectMode = false;
        authSessionId++;
        establishmentPreWifiPhase = false;
        establishmentSentBeforeWifi = false;
        expectBleDisconnect = false;
        bondCandidate = null;
        bondRequested = false;
        clientNonce = null;
        configReadAttempts = 0;
        wifiPollAttempts = 0;
        cameraWifiSsid = null;
        cameraWifiPassword = null;
        cameraWifiSecurity = 0;
        status("Connecting to " + camera.name + "...");
        log("connectGatt " + camera.address);
        try {
            gatt = camera.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            log("connectGatt permission error: " + e);
            status("No Bluetooth permission");
            return;
        }
        if (gatt == null) {
            failAuth("connectGatt returned null");
            return;
        }
        authTimeoutTask = () -> {
            if (!bleAuthDone && !pairingEnded) {
                failAuth("BLE authentication timeout");
            }
        };
        main.postDelayed(authTimeoutTask, 20_000);
    }

    /** Start LSS pairing using the camera Bluetooth address read from its NFC tag. */
    public boolean connectByAddress(String address, String displayName) {
        ensureAdapter();
        if (adapter == null) {
            status("Bluetooth adapter is not available");
            return false;
        }
        if (address == null || !BluetoothAdapter.checkBluetoothAddress(address)) {
            status("Invalid NFC camera address: " + address);
            return false;
        }
        try {
            if (!adapter.isEnabled()) {
                status("Bluetooth is OFF");
                return false;
            }
            BluetoothDevice device = adapter.getRemoteDevice(address);
            String name = displayName == null || displayName.isEmpty()
                    ? "KeyMission (NFC)" : displayName;
            CameraDevice camera = new CameraDevice(device, name, 0, BluetoothDevice.DEVICE_TYPE_LE);
            log("NFC camera MAC=" + address + ", starting BLE pairing");
            connectAndAuth(camera);
            return true;
        } catch (SecurityException e) {
            log("NFC connect permission error: " + e);
            status("No Bluetooth permission");
            return false;
        }
    }

    public boolean hasSavedCamera() {
        SharedPreferences sp = context.getSharedPreferences("pairing", Context.MODE_PRIVATE);
        String ssid = sp.getString("last_camera_ssid", null);
        if (ssid == null || ssid.isEmpty()) return false;
        return sp.contains("last_camera_password") || Build.VERSION.SDK_INT < 29;
    }

    public boolean isConnecting() {
        return connecting;
    }

    public String getSavedCameraName() {
        return context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
                .getString("last_camera_name", null);
    }

    /**
     * Reconnect to the already-paired camera using saved Wi-Fi credentials, without
     * requiring the camera's pairing mode or BLE authentication.
     */
    public boolean reconnectSavedCamera() {
        if (connecting) {
            status("Подключение уже выполняется...");
            return false;
        }
        SharedPreferences sp = context.getSharedPreferences("pairing", Context.MODE_PRIVATE);
        String ssid = sp.getString("last_camera_ssid", null);
        if (ssid == null || ssid.isEmpty()) {
            status("Нет сохранённой камеры — сначала выполните первое сопряжение");
            return false;
        }
        stopScan();
        cleanupGatt();
        if (usingModernWifi) {
            releaseCameraNetwork();
            usingModernWifi = false;
        }
        pairingEnded = false;
        reconnectMode = true;
        authSessionId++;
        establishmentPreWifiPhase = false;
        establishmentSentBeforeWifi = false;
        expectBleDisconnect = false;
        reconnectHostAttempts = 0;
        bleAuthDone = false;
        cameraWifiSsid = ssid;
        boolean hasPassword = sp.contains("last_camera_password");
        cameraWifiPassword = sp.getString("last_camera_password", "");
        if (!hasPassword) {
            if (Build.VERSION.SDK_INT >= 29) {
                status("Нужно один раз выполнить сопряжение камеры, чтобы сохранить Wi-Fi-пароль");
                return false;
            }
            cameraWifiPassword = readLegacyWifiPassword(ssid);
            if (cameraWifiPassword == null) {
                status("Не удалось получить сохранённый Wi-Fi-пароль камеры");
                return false;
            }
            sp.edit().putString("last_camera_password", cameraWifiPassword).apply();
            log("RECONNECT: recovered Wi-Fi password from system configuration");
        }
        cameraWifiSecurity = sp.getInt("last_camera_security", 0);
        secureWifiConfig = sp.getBoolean("last_camera_secure", true);
        cameraName = sp.getString("last_camera_name", "KeyMission");
        wifiPollAttempts = 0;
        connecting = true;
        status("Reconnect: " + ssid + "...");
        log("RECONNECT: ssid=" + ssid + " security=" + cameraWifiSecurity);
        connectToCameraWifi();
        return true;
    }

    private String readLegacyWifiPassword(String ssid) {
        if (Build.VERSION.SDK_INT >= 29) return null;
        WifiManager manager = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (manager == null) return null;
        try {
            List<WifiConfiguration> configured = manager.getConfiguredNetworks();
            if (configured == null) return null;
            for (WifiConfiguration network : configured) {
                if (network == null || network.SSID == null) continue;
                if (!ssid.equals(stripQuotes(network.SSID))) continue;
                if (network.preSharedKey == null) return "";
                return stripQuotes(network.preSharedKey);
            }
        } catch (SecurityException e) {
            log("RECONNECT: cannot read system Wi-Fi configuration: " + e);
        }
        return null;
    }

    private void cleanupGatt() {
        if (wifiPollTask != null) {
            main.removeCallbacks(wifiPollTask);
            wifiPollTask = null;
        }
        main.removeCallbacks(authTimeoutTask == null ? () -> { } : authTimeoutTask);
        authTimeoutTask = null;
        BluetoothGatt g = gatt;
        gatt = null;
        authChar = null;
        configChar = null;
        establishChar = null;
        featureChar = null;
        powerChar = null;
        clientNameChar = null;
        serverNameChar = null;
        powerWakeStage = 0;
        featureClientService = false;
        clientNameAttempted = false;
        if (g != null) {
            try {
                g.disconnect();
                g.close();
            } catch (Exception e) {
                Log.d(TAG, "cleanupGatt: " + e);
            }
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            log("GATT state=" + newState + " status=" + status);
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                status("GATT connected, discovering services...");
                if (!g.discoverServices()) {
                    failAuth("discoverServices() returned false");
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && !pairingEnded) {
                if (expectBleDisconnect) {
                    expectBleDisconnect = false;
                    log("GATT disconnected for Wi-Fi handoff");
                } else {
                    failStage(bleAuthDone ? "Wi-Fi config" : "BLE auth",
                            "GATT disconnected, status=" + status);
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAuth("discoverServices status=" + status);
                return;
            }
            BluetoothGattService service = g.getService(LSS_SERVICE);
            if (service == null) {
                service = g.getService(LSS_ADV_SERVICE);
            }
            if (service == null) {
                failAuth("LSS service not found");
                return;
            }
            featureChar = service.getCharacteristic(FEATURE_CHAR);
            if (featureChar != null) {
                log("LSS feature characteristic found");
            }
            powerChar = service.getCharacteristic(POWER_CHAR);
            if (powerChar != null) {
                log("POWER_CONTROL characteristic found");
            }
            clientNameChar = service.getCharacteristic(CLIENT_NAME_CHAR);
            serverNameChar = service.getCharacteristic(SERVER_NAME_CHAR);
            configChar = service.getCharacteristic(CONFIG_CHAR);
            establishChar = service.getCharacteristic(ESTABLISH_CHAR);
            authChar = service.getCharacteristic(AUTH_CHAR);
            if (authChar == null) {
                failAuth("AUTHENTICATION characteristic not found");
                return;
            }
            BluetoothGattDescriptor descriptor = authChar.getDescriptor(CCCD);
            if (descriptor == null) {
                failAuth("AUTH CCCD not found");
                return;
            }
            boolean enabled = g.setCharacteristicNotification(authChar, true);
            if (!enabled) {
                failAuth("setCharacteristicNotification failed");
                return;
            }
            descriptor.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
            if (!g.writeDescriptor(descriptor)) {
                failAuth("writeDescriptor(CCCD) failed");
                return;
            }
            status("Enabling auth indication...");
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (descriptor.getUuid().equals(CCCD)) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    startAuth();
                } else {
                    failAuth("CCCD write status=" + status);
                }
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("GATT write failed: " + ch.getUuid() + " status=" + status);
            }
            if (POWER_CHAR.equals(ch.getUuid())) {
                handlePowerWrite(ch, status);
            } else if (CLIENT_NAME_CHAR.equals(ch.getUuid())) {
                handleClientNameWrite(status);
            } else if (ESTABLISH_CHAR.equals(ch.getUuid())) {
                handleEstablishWrite(status);
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            if (CONFIG_CHAR.equals(ch.getUuid())) {
                handleConfigRead(ch.getValue(), status);
            } else if (FEATURE_CHAR.equals(ch.getUuid())) {
                handleFeatureRead(ch.getValue(), status);
            } else if (POWER_CHAR.equals(ch.getUuid())) {
                handlePowerRead(ch.getValue(), status);
            } else if (SERVER_NAME_CHAR.equals(ch.getUuid())) {
                handleServerNameRead(ch.getValue(), status);
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value, int status) {
            if (CONFIG_CHAR.equals(ch.getUuid())) {
                handleConfigRead(value, status);
            } else if (FEATURE_CHAR.equals(ch.getUuid())) {
                handleFeatureRead(value, status);
            } else if (POWER_CHAR.equals(ch.getUuid())) {
                handlePowerRead(value, status);
            } else if (SERVER_NAME_CHAR.equals(ch.getUuid())) {
                handleServerNameRead(value, status);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (AUTH_CHAR.equals(ch.getUuid())) {
                handleAuthNotification(ch.getValue());
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (AUTH_CHAR.equals(ch.getUuid())) {
                handleAuthNotification(value);
            }
        }
    };

    private void startAuth() {
        try {
            clientId = getClientId();
            clientNonce = new byte[8];
            LssAuth.init();
            int r = LssAuth.stage1(clientNonce);
            if (r != 0) {
                failAuth("Stage1st returned " + r);
                return;
            }
            status("BLE LSS auth stage 1...");
            writeAuth((byte) 1, clientNonce, clientId);
        } catch (Throwable t) {
            failAuth("LSS security error: " + t);
        }
    }

    private void writeAuth(byte stage, byte[] field1, byte[] field2) {
        scheduleAuthWrite(stage, field1.clone(), field2.clone(), 0, authSessionId);
    }

    private void scheduleAuthWrite(byte stage, byte[] field1, byte[] field2, int attempt,
                                   int session) {
        if (pairingEnded) return;
        // Do not initiate a GATT write from inside an indication callback. The
        // stack is still confirming the indication and may reject the write
        // with "writeCharacteristic returned false". Retry a busy stack briefly.
        main.postDelayed(() -> {
            if (pairingEnded || session != authSessionId) return;
            if (gatt == null || authChar == null) {
                failAuth("GATT/auth characteristic is not ready");
                return;
            }
            byte[] value = new byte[17];
            value[0] = stage;
            System.arraycopy(field1, 0, value, 1, 8);
            System.arraycopy(field2, 0, value, 9, 8);
            try {
                authChar.setValue(value);
                if (gatt.writeCharacteristic(authChar)) {
                    if (attempt > 0) {
                        log("auth stage " + stage + " write succeeded after retry " + attempt);
                    }
                    return;
                }
                if (attempt < 20) {
                    if (attempt == 0 || attempt % 5 == 0) {
                        log("auth stage " + stage + " GATT busy, retry " + (attempt + 1));
                    }
                    scheduleAuthWrite(stage, field1, field2, attempt + 1, session);
                } else {
                    failAuth("writeCharacteristic(stage " + stage + ") returned false after retries");
                }
            } catch (SecurityException e) {
                failAuth("writeCharacteristic permission error: " + e);
            }
        }, attempt == 0 ? 80 : 150);
    }

    private void handleAuthNotification(byte[] value) {
        if (value == null) {
            failAuth("empty auth notification");
            return;
        }
        if (value.length < 17) {
            log("short auth notification: " + hex(value));
            failAuth("short auth notification (" + value.length + " bytes)");
            return;
        }
        int stage = value[0] & 0xFF;
        log("auth notification stage=" + stage);
        try {
            if (stage == 2) {
                byte[] serverNonce = new byte[8];
                byte[] serverId = new byte[8];
                System.arraycopy(value, 1, serverNonce, 0, 8);
                System.arraycopy(value, 9, serverId, 0, 8);
                byte[] clientAuthRes = new byte[8];
                int r = LssAuth.stage3(serverNonce, clientNonce, serverId, clientAuthRes);
                if (r != 0) {
                    failAuth("Stage3rd returned " + r);
                    return;
                }
                status("BLE LSS auth stage 3...");
                writeAuth((byte) 3, clientNonce, clientAuthRes);
            } else if (stage == 4) {
                byte[] serverId = new byte[8];
                System.arraycopy(value, 9, serverId, 0, 8);
                int r = LssAuth.generateKey(serverId, clientId);
                if (r != 0) {
                    failAuth("GenerateKey returned " + r);
                    return;
                }
                onAuthSuccess();
            } else {
                failAuth("unexpected auth stage " + stage);
            }
        } catch (Throwable t) {
            failAuth("LSS security error: " + t);
        }
    }

    private void onAuthSuccess() {
        bleAuthDone = true;
        main.removeCallbacks(authTimeoutTask == null ? () -> { } : authTimeoutTask);
        authTimeoutTask = null;
        log("BLE LSS authentication OK");
        stopScan();
        if (cameraDeviceType == BluetoothDevice.DEVICE_TYPE_LE) {
            try {
                LssAuth.saveContext();
                log("LSS context saved (GetContextData)");
            } catch (Throwable t) {
                log("saveContext failed: " + t);
            }
            status("LSS auth OK; reading Wi-Fi configuration...");
            powerSequenceFinished = false;
            powerWakeStage = 0;
            featureClientService = false;
            clientNameAttempted = false;
            authTimeoutTask = () -> {
                if (!pairingEnded) {
                    failStage("Wi-Fi config", "timeout");
                }
            };
            main.postDelayed(authTimeoutTask, 30_000);
            main.postDelayed(this::startPowerWakeSequence, 150);
        } else {
            status("BLE authentication OK. Starting classic Bluetooth bond...");
            main.postDelayed(this::startClassicBond, 800);
        }
    }

    private void failAuth(String reason) {
        failStage("BLE auth", reason);
    }

    private void failStage(String stage, String reason) {
        if (pairingEnded) return;
        pairingEnded = true;
        connecting = false;
        boolean wasReconnect = reconnectMode;
        reconnectMode = false;
        main.removeCallbacks(authTimeoutTask == null ? () -> { } : authTimeoutTask);
        authTimeoutTask = null;
        log(stage + " FAILED: " + reason);
        status((wasReconnect ? "Reconnect failed" : "Pairing failed")
                + " (" + stage + "): " + reason);
        cleanupGatt();
        if (usingModernWifi) {
            releaseCameraNetwork();
            usingModernWifi = false;
        }
        postResult(false, (wasReconnect ? "Reconnect " : "") + stage + ": " + reason);
    }

    // ------------------------------------------------------------------ Wi-Fi config (2004) + camera Wi-Fi

    private void startPowerWakeSequence() {
        if (pairingEnded || powerSequenceFinished) return;
        if (gatt == null || featureChar == null || powerChar == null) {
            proceedToConfig();
            return;
        }
        powerWakeStage = 1;
        try {
            if (!gatt.readCharacteristic(featureChar)) {
                log("LSS feature read failed to start");
                proceedToConfig();
            }
        } catch (SecurityException e) {
            log("LSS feature read permission error: " + e);
            proceedToConfig();
        }
    }

    private void proceedToConfig() {
        if (powerSequenceFinished) return;
        powerSequenceFinished = true;
        powerWakeStage = 0;
        if (pairingEnded) return;
        status("LSS auth OK; reading Wi-Fi configuration...");
        main.postDelayed(this::readConnectionConfig, 150);
    }

    private void handleFeatureRead(byte[] value, int status) {
        if (status == BluetoothGatt.GATT_SUCCESS && value != null && value.length >= 4) {
            int flags = (value[0] & 0xFF) | ((value[1] & 0xFF) << 8)
                    | ((value[2] & 0xFF) << 16) | ((value[3] & 0xFF) << 24);
            int powerFeature = (flags & 6) >> 1;
            featureClientService = (flags & 1) != 0;
            log("LSS feature flags=0x" + Integer.toHexString(flags)
                    + " powerFeature=" + powerFeature
                    + " clientService=" + featureClientService);
            if (powerFeature != 0 && powerChar != null) {
                powerWakeStage = 2;
                try {
                    if (gatt != null && gatt.readCharacteristic(powerChar)) return;
                } catch (SecurityException e) {
                    log("POWER_CONTROL read error: " + e);
                }
            }
        } else {
            log("LSS feature read failed, status=" + status);
        }
        proceedAfterPower();
    }

    private void handlePowerRead(byte[] value, int status) {
        if (status == BluetoothGatt.GATT_SUCCESS && value != null && value.length > 0) {
            int state = value[0] & 0xFF;
            log("POWER_CONTROL state=" + state);
            if (state == 1) {
                powerWakeStage = 3;
                try {
                    powerChar.setValue(new byte[]{3});
                    if (gatt != null && gatt.writeCharacteristic(powerChar)) return;
                } catch (SecurityException e) {
                    log("POWER_CONTROL wake error: " + e);
                }
            }
        } else {
            log("POWER_CONTROL read failed, status=" + status);
        }
        proceedAfterPower();
    }

    private void handlePowerWrite(BluetoothGattCharacteristic ch, int status) {
        if (powerSequenceFinished) return;
        if (powerWakeStage == 3 && status == BluetoothGatt.GATT_SUCCESS) {
            powerWakeStage = 4;
            try {
                ch.setValue(new byte[]{2});
                if (gatt != null && gatt.writeCharacteristic(ch)) return;
            } catch (SecurityException e) {
                log("POWER_CONTROL write error: " + e);
            }
            proceedAfterPower();
        } else if (powerWakeStage == 4) {
            proceedAfterPower();
        } else if (status != BluetoothGatt.GATT_SUCCESS) {
            proceedAfterPower();
        }
    }

    private void proceedAfterPower() {
        if (powerSequenceFinished) return;
        if (!featureClientService || gatt == null || clientNameChar == null
                || clientNameAttempted) {
            proceedToConfig();
            return;
        }
        clientNameAttempted = true;
        byte[] name = new byte[32];
        String date = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        byte[] source = ("Android_" + date + "_1").getBytes(StandardCharsets.UTF_8);
        System.arraycopy(source, 0, name, 0, Math.min(source.length, name.length));
        try {
            clientNameChar.setValue(name);
            if (!gatt.writeCharacteristic(clientNameChar)) {
                log("CLIENT_DEVICE_NAME write returned false");
                proceedToConfig();
            }
        } catch (SecurityException e) {
            log("CLIENT_DEVICE_NAME write error: " + e);
            proceedToConfig();
        }
    }

    private void handleClientNameWrite(int status) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("CLIENT_DEVICE_NAME write failed, status=" + status);
            proceedToConfig();
            return;
        }
        if (gatt != null && serverNameChar != null) {
            try {
                if (gatt.readCharacteristic(serverNameChar)) return;
            } catch (SecurityException e) {
                log("SERVER_DEVICE_NAME read error: " + e);
            }
        }
        proceedToConfig();
    }

    private void handleServerNameRead(byte[] value, int status) {
        if (status == BluetoothGatt.GATT_SUCCESS && value != null) {
            String name = new String(value, StandardCharsets.UTF_8).replace("\0", "");
            log("SERVER_DEVICE_NAME=" + name);
        } else {
            log("SERVER_DEVICE_NAME read failed, status=" + status);
        }
        proceedToConfig();
    }

    private void readConnectionConfig() {
        if (pairingEnded) return;
        if (gatt == null || configChar == null) {
            failStage("Wi-Fi config", "CONNECTION_CONFIGURATION characteristic not found");
            return;
        }
        try {
            boolean started = gatt.readCharacteristic(configChar);
            if (!started) {
                retryConfigRead("readCharacteristic returned false");
            }
        } catch (SecurityException e) {
            failStage("Wi-Fi config", "read permission error: " + e);
        }
    }

    private void handleConfigRead(byte[] value, int status) {
        if (pairingEnded) return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            retryConfigRead("read status=" + status);
            return;
        }
        if (value == null || value.length < 102) {
            retryConfigRead("short data=" + (value == null ? -1 : value.length));
            return;
        }
        int flags = value[0] & 0xFF;
        boolean secureConfig = (flags & 1) != 0;
        boolean nonSecureConfig = (flags & 2) != 0;
        byte[] ssidInput = Arrays.copyOfRange(value, 1, 33);
        byte[] passInput = Arrays.copyOfRange(value, 33, 97);
        int securityType = value[97] & 0xFF;
        int configInt = ByteBuffer.wrap(value, 98, 4).getInt();
        log("CONFIG flags=0x" + Integer.toHexString(flags)
                + " secure=" + secureConfig
                + " nonSecure=" + nonSecureConfig
                + " secType=" + securityType
                + " int=" + configInt);

        String ssid = null;
        String password = null;
        boolean secure = false;
        if (secureConfig) {
            try {
                LssAuth.restoreContext();
                byte[] ssidOut = new byte[32];
                byte[] passOut = new byte[64];
                int r1 = LssAuth.decipher(ssidInput, ssidOut);
                int r2 = LssAuth.decipher(passInput, passOut);
                log("Decipher ssid=" + r1 + " pass=" + r2);
                if (r1 == 0 && r2 == 0) {
                    ssid = cString(ssidOut);
                    password = securityType == 0 ? "" : cString(passOut);
                    secure = true;
                }
            } catch (Throwable t) {
                log("decipher error: " + t);
            }
        }
        if ((ssid == null || ssid.isEmpty()) && nonSecureConfig) {
            String plainSsid = cString(ssidInput);
            if (!plainSsid.isEmpty()) {
                log("using non-secure config data");
                ssid = plainSsid;
                password = cString(passInput);
                secure = false;
            }
        }
        if (ssid == null || ssid.isEmpty()) {
            failStage("Wi-Fi config", "cannot decrypt SSID (flags=0x" + Integer.toHexString(flags) + ")");
            return;
        }
        cameraWifiSsid = ssid;
        cameraWifiPassword = password == null ? "" : password;
        cameraWifiSecurity = securityType;
        secureWifiConfig = secure;
        context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
                .edit()
                .putString("last_camera_ssid", ssid)
                .putString("last_camera_password", cameraWifiPassword)
                .putInt("last_camera_security", securityType)
                .putBoolean("last_camera_secure", secure)
                .putString("last_camera_name", cameraName)
                .apply();
        log("Wi-Fi config: ssid=" + cameraWifiSsid + " passwordLength=" + cameraWifiPassword.length()
                + " securityType=" + securityType + " secure=" + secure);
        // Config reading finished. The camera's Wi-Fi AP is started by writing
        // CONNECTION_ESTABLISHMENT (2005), so send that first and disconnect
        // BLE before asking Android to join the camera network.
        if (authTimeoutTask != null) {
            main.removeCallbacks(authTimeoutTask);
            authTimeoutTask = null;
        }
        main.post(this::startEstablishBeforeWifi);
    }

    private void startEstablishBeforeWifi() {
        if (pairingEnded) return;
        establishmentSentBeforeWifi = false;
        establishmentPreWifiPhase = false;
        if (gatt == null || establishChar == null) {
            log("CONNECTION_ESTABLISHMENT not available before Wi-Fi; continuing");
            main.postDelayed(this::connectToCameraWifi, 500);
            return;
        }
        status("Запуск Wi-Fi камеры...");
        main.postDelayed(() -> {
            if (establishmentPreWifiPhase && !pairingEnded) {
                establishmentPreWifiPhase = false;
                log("CONNECTION_ESTABLISHMENT write callback timeout; continuing to Wi-Fi");
                main.postDelayed(this::connectToCameraWifi, 500);
            }
        }, 5000);
        establishmentPreWifiPhase = true;
        try {
            byte[] value = new byte[]{(byte) (secureWifiConfig ? 1 : 2)};
            establishChar.setValue(value);
            boolean written = gatt.writeCharacteristic(establishChar);
            log("write CONNECTION_ESTABLISHMENT (start camera Wi-Fi AP) -> " + written);
            if (!written) {
                establishmentPreWifiPhase = false;
                main.postDelayed(this::connectToCameraWifi, 500);
            }
        } catch (SecurityException e) {
            establishmentPreWifiPhase = false;
            log("CONNECTION_ESTABLISHMENT pre-Wi-Fi permission error: " + e);
            main.postDelayed(this::connectToCameraWifi, 500);
        }
    }

    private void handleEstablishWrite(int status) {
        if (!establishmentPreWifiPhase) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("post-Wi-Fi CONNECTION_ESTABLISHMENT write failed, status=" + status);
            }
            return;
        }
        establishmentPreWifiPhase = false;
        if (status == BluetoothGatt.GATT_SUCCESS) {
            establishmentSentBeforeWifi = true;
            expectBleDisconnect = true;
            log("camera Wi-Fi AP wake command accepted; disconnecting BLE");
            cleanupGatt();
            main.postDelayed(this::connectToCameraWifi, 1000);
        } else {
            log("pre-Wi-Fi CONNECTION_ESTABLISHMENT write failed, status=" + status);
            main.postDelayed(this::connectToCameraWifi, 500);
        }
    }

    private void retryConfigRead(String why) {
        if (pairingEnded) return;
        configReadAttempts++;
        if (configReadAttempts >= 8) {
            failStage("Wi-Fi config", "cannot read CONNECTION_CONFIGURATION (" + why + ")");
            return;
        }
        log("config read retry " + configReadAttempts + " (" + why + ")");
        main.postDelayed(this::readConnectionConfig, 300);
    }

    private void connectToCameraWifi() {
        if (pairingEnded) return;
        // The BLE authentication/config-read guard must not cut off the Wi-Fi
        // stage. On Android 10+ WifiNetworkSpecifier requires the user to
        // approve a system dialog, which can legitimately take longer than the
        // 30 s BLE config guard.
        if (authTimeoutTask != null) {
            main.removeCallbacks(authTimeoutTask);
            authTimeoutTask = null;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            connectModernWifi();
            return;
        }
        usingModernWifi = false;
        wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifiManager == null) {
            failStage("Wi-Fi", "WifiManager is unavailable");
            return;
        }
        try {
            if (!wifiManager.isWifiEnabled()) {
                log("Wi-Fi is OFF, enabling...");
                wifiManager.setWifiEnabled(true);
            }
            String quotedSsid = quote(cameraWifiSsid);
            WifiConfiguration configuration = new WifiConfiguration();
            configuration.SSID = quotedSsid;
            if (!cameraWifiPassword.isEmpty()) {
                configuration.preSharedKey = quote(cameraWifiPassword);
                configuration.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            } else {
                configuration.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            }
            wifiManager.disconnect();
            int networkId = wifiManager.addNetwork(configuration);
            log("addNetwork -> " + networkId);
            if (networkId == -1) {
                List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
                if (configured != null) {
                    for (WifiConfiguration existing : configured) {
                        if (quotedSsid.equals(existing.SSID)) {
                            if (!cameraWifiPassword.isEmpty()) {
                                existing.preSharedKey = quote(cameraWifiPassword);
                                existing.allowedKeyManagement.clear();
                                existing.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                            }
                            wifiManager.updateNetwork(existing);
                            networkId = existing.networkId;
                            log("existing networkId=" + networkId);
                            break;
                        }
                    }
                }
            }
            if (networkId == -1) {
                failStage("Wi-Fi", "addNetwork failed for " + cameraWifiSsid);
                return;
            }
            if (!wifiManager.enableNetwork(networkId, true)) {
                failStage("Wi-Fi", "enableNetwork failed");
                return;
            }
            wifiManager.reconnect();
            wifiPollAttempts = 0;
            status("Connecting to camera Wi-Fi " + cameraWifiSsid + "...");
            wifiPollTask = this::pollWifi;
            main.postDelayed(wifiPollTask, 500);
        } catch (SecurityException e) {
            failStage("Wi-Fi", "permission error: " + e);
        }
    }

    private void pollWifi() {
        if (pairingEnded || wifiManager == null || cameraWifiSsid == null) return;
        String current = null;
        try {
            WifiInfo info = wifiManager.getConnectionInfo();
            if (info != null) current = info.getSSID();
        } catch (SecurityException e) {
            failStage("Wi-Fi", "getConnectionInfo permission error: " + e);
            return;
        }
        if (current != null && cameraWifiSsid.equals(stripQuotes(current))) {
            onWifiConnected();
            return;
        }
        wifiPollAttempts++;
        if (wifiPollAttempts > 40) {
            failStage("Wi-Fi", "timeout connecting to " + cameraWifiSsid + " (current=" + current + ")");
            return;
        }
        wifiPollTask = this::pollWifi;
        main.postDelayed(wifiPollTask, 500);
    }

    // Android 10+/13: WifiNetworkSpecifier is required instead of addNetwork.
    private void connectModernWifi() {
        if (pairingEnded) return;
        usingModernWifi = true;
        connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (connectivityManager == null) {
            failStage("Wi-Fi", "ConnectivityManager is unavailable");
            return;
        }
        if (wifiManager != null) {
            try {
                if (!wifiManager.isWifiEnabled()) {
                    log("Wi-Fi is OFF at modern Wi-Fi stage");
                    status("Wi-Fi выключен; включите его и повторите подключение");
                    failStage("Wi-Fi", "Wi-Fi is OFF; enable Wi-Fi on the phone and retry");
                    return;
                }
            } catch (Throwable t) {
                log("Wi-Fi state check failed: " + t);
            }
        }
        boolean locationEnabled = false;
        try {
            LocationManager locationManager = (LocationManager) context
                    .getSystemService(Context.LOCATION_SERVICE);
            locationEnabled = locationManager != null && locationManager.isLocationEnabled();
        } catch (Throwable t) {
            log("modern location state check failed: " + t);
        }
        log("modern permission state: fineLocation="
                + hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                + " coarseLocation=" + hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                + " nearbyWifi=" + (Build.VERSION.SDK_INT >= 33
                ? hasPermission(Manifest.permission.NEARBY_WIFI_DEVICES) : "n/a")
                + " locationEnabled=" + locationEnabled);
        releaseCameraNetwork();
        usingModernWifi = true;
        showModernWifiConfirmation();
    }

    private void showModernWifiConfirmation() {
        if (pairingEnded) return;
        if (uiContext instanceof Activity
                && !((Activity) uiContext).isFinishing()
                && !((Activity) uiContext).isDestroyed()) {
            new AlertDialog.Builder(uiContext)
                    .setTitle("Wi-Fi камеры")
                    .setMessage("Сейчас Android покажет системное окно подключения к сети "
                            + cameraWifiSsid + ". Нажмите «Подключить» или «Разрешить».\n\n"
                            + "Не сворачивайте приложение до завершения подключения.")
                    .setPositiveButton("Продолжить", (dialog, which) -> startModernWifiRequest())
                    .setNegativeButton("Отмена", (dialog, which) ->
                            failStage("Wi-Fi", "user cancelled Wi-Fi approval"))
                    .setOnCancelListener(dialog ->
                            failStage("Wi-Fi", "user cancelled Wi-Fi approval"))
                    .show();
            return;
        }
        startModernWifiRequest();
    }

    private void startModernWifiRequest() {
        if (pairingEnded) return;
        try {
            WifiNetworkSpecifier.Builder builder = new WifiNetworkSpecifier.Builder()
                    .setSsid(cameraWifiSsid);
            if (!cameraWifiPassword.isEmpty()) {
                builder.setWpa2Passphrase(cameraWifiPassword);
            }
            WifiNetworkSpecifier specifier = builder.build();
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build();
            cameraNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    main.post(() -> onModernNetworkAvailable(network));
                }

                @Override
                public void onUnavailable() {
                    main.post(() -> failStage("Wi-Fi",
                            "camera network unavailable (system approval denied or timeout)"));
                }

                @Override
                public void onLost(Network network) {
                    main.post(() -> {
                        if (cameraNetwork != null && network.equals(cameraNetwork)) {
                            cameraNetwork = null;
                            modernCameraHost = null;
                            if (!pairingEnded) {
                                failStage("Wi-Fi", "camera network lost");
                            }
                        }
                    });
                }
            };
            status("Запрос Wi-Fi камеры; подтвердите системный диалог...");
            log("requestNetwork ssid=" + cameraWifiSsid);
            try {
                Toast.makeText(context,
                        "Подтвердите подключение к Wi-Fi " + cameraWifiSsid,
                        Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            connectivityManager.requestNetwork(request, cameraNetworkCallback, 120000);
        } catch (SecurityException e) {
            failStage("Wi-Fi", "requestNetwork permission error: " + e);
        } catch (IllegalArgumentException e) {
            failStage("Wi-Fi", "invalid Wi-Fi specifier: " + e);
        }
    }

    private boolean hasPermission(String permission) {
        try {
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void onModernNetworkAvailable(Network network) {
        if (pairingEnded) return;
        cameraNetwork = network;
        try {
            connectivityManager.bindProcessToNetwork(network);
        } catch (Exception e) {
            failStage("Wi-Fi", "bindProcessToNetwork failed: " + e);
            return;
        }
        modernHostAttempts = 0;
        modernWifiConnected = false;
        status("Camera Wi-Fi connected, waiting for IP...");
        resolveModernHost();
    }

    private void resolveModernHost() {
        if (pairingEnded || modernWifiConnected) return;
        if (cameraNetwork == null) return;
        LinkProperties linkProperties = connectivityManager.getLinkProperties(cameraNetwork);
        modernCameraHost = getGateway(linkProperties);
        if (modernCameraHost == null && wifiManager != null) {
            try {
                DhcpInfo dhcp = wifiManager.getDhcpInfo();
                if (dhcp != null) {
                    String server = ipToString(dhcp.serverAddress);
                    if (!"0.0.0.0".equals(server)) {
                        modernCameraHost = server;
                    }
                }
            } catch (Exception e) {
                log("modern DHCP fallback failed: " + e);
            }
        }
        if (modernCameraHost != null) {
            modernWifiConnected = true;
            log("modern Wi-Fi available: gateway=" + modernCameraHost);
            if (linkProperties != null) {
                log("modern link: " + linkProperties);
            }
            onWifiConnected();
            return;
        }
        modernHostAttempts++;
        if (modernHostAttempts <= 20) {
            main.postDelayed(this::resolveModernHost, 500);
        } else {
            failStage("Wi-Fi", "cannot determine camera IP from the requested network");
        }
    }

    private static String getGateway(LinkProperties linkProperties) {
        if (linkProperties == null) return null;
        String fallback = null;
        for (RouteInfo route : linkProperties.getRoutes()) {
            if (route.isDefaultRoute() && route.getGateway() != null) {
                String address = route.getGateway().getHostAddress();
                if (!address.contains(":")) {
                    return address;
                }
                if (fallback == null) {
                    fallback = address;
                }
            }
        }
        return fallback;
    }

    private void releaseCameraNetwork() {
        if (connectivityManager != null && cameraNetworkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(cameraNetworkCallback);
            } catch (Exception ignored) {
            }
        }
        cameraNetworkCallback = null;
        cameraNetwork = null;
        modernCameraHost = null;
        modernHostAttempts = 0;
        modernWifiConnected = false;
        if (connectivityManager != null) {
            try {
                connectivityManager.bindProcessToNetwork(null);
            } catch (Exception ignored) {
            }
        }
    }

    private void onWifiConnected() {
        if (pairingEnded) return;
        log("Wi-Fi connected: " + cameraWifiSsid);
        try {
            WifiInfo info = wifiManager.getConnectionInfo();
            if (info != null) {
                int ip = info.getIpAddress();
                log("Wi-Fi IP=" + (ip & 255) + "." + ((ip >> 8) & 255) + "."
                        + ((ip >> 16) & 255) + "." + ((ip >> 24) & 255));
            }
        } catch (SecurityException ignored) {
        }
        if (reconnectMode) {
            status("Camera Wi-Fi connected, waiting for IP...");
            waitForReconnectHost();
            return;
        }
        if (establishmentSentBeforeWifi) {
            status("Wi-Fi connected; camera Wi-Fi already established.");
            main.postDelayed(this::finishWifiPairing, 300);
            return;
        }
        status("Wi-Fi connected. Notifying camera...");
        if (gatt == null || establishChar == null) {
            failStage("Wi-Fi", "CONNECTION_ESTABLISHMENT characteristic not found");
            return;
        }
        try {
            byte[] value = new byte[]{(byte) (secureWifiConfig ? 1 : 2)};
            establishChar.setValue(value);
            boolean written = gatt.writeCharacteristic(establishChar);
            log("write CONNECTION_ESTABLISHMENT -> " + written);
            if (!written) {
                failStage("Wi-Fi", "write CONNECTION_ESTABLISHMENT returned false");
                return;
            }
        } catch (SecurityException e) {
            failStage("Wi-Fi", "write ESTABLISH permission error: " + e);
            return;
        }
        main.postDelayed(this::finishWifiPairing, 800);
    }

    private void waitForReconnectHost() {
        if (pairingEnded) return;
        String host = getCameraHost();
        if (host != null) {
            finishReconnect(host);
            return;
        }
        reconnectHostAttempts++;
        if (reconnectHostAttempts <= 40) {
            main.postDelayed(this::waitForReconnectHost, 500);
        } else {
            failStage("Reconnect", "camera IP was not obtained");
        }
    }

    private void finishReconnect(String host) {
        if (pairingEnded) return;
        pairingEnded = true;
        connecting = false;
        reconnectMode = false;
        saveCameraHost(host);
        log("RECONNECT COMPLETE: " + cameraWifiSsid + " host=" + host);
        status("RECONNECT COMPLETE: " + cameraWifiSsid);
        postResult(true, "Wi-Fi " + cameraWifiSsid + " reconnected");
    }

    private void finishWifiPairing() {
        if (pairingEnded) return;
        pairingEnded = true;
        connecting = false;
        main.removeCallbacks(authTimeoutTask == null ? () -> { } : authTimeoutTask);
        authTimeoutTask = null;
        log("PAIRING COMPLETE: BLE auth + Wi-Fi " + cameraWifiSsid);
        status("PAIRING COMPLETE: BLE auth OK, Wi-Fi " + cameraWifiSsid + " connected");
        postResult(true, "BLE auth + Wi-Fi " + cameraWifiSsid + " connected");
    }

    private void scheduleAutoPtp() {
        autoPtpAttempts = 0;
        if (autoPtpTask != null) {
            main.removeCallbacks(autoPtpTask);
        }
        autoPtpTask = this::autoPtpStep;
        main.postDelayed(autoPtpTask, 2000);
    }

    private void autoPtpStep() {
        if (ptpRunning) return;
        String host = getCameraHost();
        if (host == null) {
            autoPtpAttempts++;
            if (autoPtpAttempts <= 15) {
                main.postDelayed(autoPtpTask, 1000);
            } else {
                log("auto PTP: camera Wi-Fi/IP is not ready");
            }
            return;
        }
        runPtpTest();
    }

    public void runPtpTest() {
        if (ptpRunning) {
            log("PTP test already running");
            return;
        }
        String host = getCameraHost();
        if (host == null) {
            log("PTP: phone is not connected to the camera Wi-Fi");
            status("PTP: connect to camera Wi-Fi first");
            return;
        }
        ptpRunning = true;
        log("PTP test host=" + host);
        status("PTP: connecting to " + host + "...");
        try {
            new PtpClient(context, host, new PtpClient.Listener() {
                @Override
                public void onLog(String message) {
                    log(message);
                }

                @Override
                public void onStatus(String message) {
                    status(message);
                }

                @Override
                public void onFinished(boolean success, String message) {
                    ptpRunning = false;
                    log("PTP finished success=" + success + " " + message);
                }

                @Override
                public void onConnected() {
                    log("PTP connected");
                }
            }).start();
        } catch (Throwable t) {
            ptpRunning = false;
            log("PTP start failed: " + t);
        }
    }

    private String getCameraHost() {
        if (Build.VERSION.SDK_INT >= 29 && usingModernWifi) {
            if (modernCameraHost != null) saveCameraHost(modernCameraHost);
            return modernCameraHost;
        }
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return null;
        try {
            WifiInfo info = wm.getConnectionInfo();
            String current = info == null ? null : stripQuotes(info.getSSID());
            if (current == null || current.isEmpty() || "<unknown ssid>".equals(current)) {
                return null;
            }
            String known = cameraWifiSsid;
            if (known == null) {
                known = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
                        .getString("last_camera_ssid", null);
            }
            if (known != null && !known.equals(current) && !current.startsWith("KM360_")) {
                log("PTP: current Wi-Fi is " + current + ", expected " + known);
                return null;
            }
            if (known == null && !current.startsWith("KM360_")) {
                log("PTP: current Wi-Fi is " + current + ", not a KeyMission network");
                return null;
            }
            DhcpInfo dhcp = wm.getDhcpInfo();
            if (dhcp != null) {
                if (dhcp.ipAddress == 0) {
                    return null;
                }
                String server = ipToString(dhcp.serverAddress);
                String gateway = ipToString(dhcp.gateway);
                log("Wi-Fi DHCP server=" + server + " gateway=" + gateway + " client=" + ipToString(dhcp.ipAddress));
                if (!"0.0.0.0".equals(server)) {
                    saveCameraHost(server);
                    return server;
                }
                if (!"0.0.0.0".equals(gateway)) {
                    saveCameraHost(gateway);
                    return gateway;
                }
            }
        } catch (SecurityException e) {
            log("PTP getCameraHost permission error: " + e);
        }
        return null;
    }

    private void saveCameraHost(String host) {
        if (host == null) return;
        context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
                .edit().putString("last_camera_host", host).apply();
    }

    public String getPtpHost() {
        return getCameraHost();
    }

    private static String ipToString(int ip) {
        return (ip & 0xFF) + "." + ((ip >> 8) & 0xFF) + "." + ((ip >> 16) & 0xFF) + "." + ((ip >> 24) & 0xFF);
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String stripQuotes(String value) {
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String cString(byte[] value) {
        int length = 0;
        while (length < value.length && value[length] != 0) {
            length++;
        }
        return new String(value, 0, length, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ classic BT bond

    private void startClassicBond() {
        if (pairingEnded) return;
        if (adapter == null) {
            failBond("Bluetooth adapter unavailable");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                failBond("Bluetooth is OFF");
                return;
            }
            registerClassicReceiver();
            status("Classic Bluetooth discovery...");
            log("startDiscovery()");
            if (!adapter.startDiscovery()) {
                failBond("startDiscovery() returned false");
                return;
            }
            bondTimeoutTask = () -> {
                if (!pairingEnded) {
                    failBond("classic bond timeout (candidate=" + (bondCandidate == null ? "null" : safeDeviceName(bondCandidate)) + ")");
                }
            };
            main.postDelayed(bondTimeoutTask, 25_000);
        } catch (SecurityException e) {
            failBond("classic discovery permission error: " + e);
        }
    }

    private void registerClassicReceiver() {
        if (classicReceiverRegistered) return;
        classicReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                    BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (device == null) return;
                    String name = safeDeviceName(device);
                    int type = device.getType();
                    log("FOUND name=" + name + " type=" + type + " addr=" + device.getAddress());
                    if (bondCandidate == null && matchesCamera(name)) {
                        bondCandidate = device;
                        log("classic camera candidate: " + name);
                        try {
                            adapter.cancelDiscovery();
                        } catch (SecurityException ignored) {
                        }
                        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                            onBondSuccess();
                        } else {
                            try {
                                bondRequested = true;
                                boolean ok = device.createBond();
                                log("createBond -> " + ok);
                                if (!ok) {
                                    failBond("createBond() returned false");
                                }
                            } catch (SecurityException e) {
                                failBond("createBond permission error: " + e);
                            }
                        }
                    }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    log("classic discovery finished, candidate=" + (bondCandidate == null ? "null" : safeDeviceName(bondCandidate)));
                    if (bondCandidate == null) {
                        failBond("camera not found by classic discovery");
                    } else if (bondCandidate.getBondState() == BluetoothDevice.BOND_BONDED) {
                        onBondSuccess();
                    }
                } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                    BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (device == null) return;
                    int state = device.getBondState();
                    log("BOND state=" + state + " name=" + safeDeviceName(device) + " addr=" + device.getAddress());
                    if (bondCandidate != null && device.getAddress().equals(bondCandidate.getAddress())) {
                        if (state == BluetoothDevice.BOND_BONDED) {
                            onBondSuccess();
                        } else if (state == BluetoothDevice.BOND_NONE && bondRequested) {
                            failBond("camera bond state NONE after createBond");
                        }
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(classicReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(classicReceiver, filter);
        }
        classicReceiverRegistered = true;
    }

    private void unregisterClassicReceiver() {
        if (classicReceiverRegistered && classicReceiver != null) {
            try {
                context.unregisterReceiver(classicReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        classicReceiverRegistered = false;
    }

    private boolean matchesCamera(String name) {
        if (name == null) return false;
        if (cameraName != null && name.equals(cameraName)) return true;
        String model = cameraName == null ? "" : cameraName.split("_")[0];
        if (!model.isEmpty() && name.startsWith(model)) return true;
        return cameraName != null && cameraName.startsWith(name) && name.length() > 6;
    }

    private void onBondSuccess() {
        if (pairingEnded) return;
        pairingEnded = true;
        main.removeCallbacks(bondTimeoutTask == null ? () -> { } : bondTimeoutTask);
        bondTimeoutTask = null;
        try {
            if (adapter != null && adapter.isDiscovering()) {
                adapter.cancelDiscovery();
            }
        } catch (SecurityException ignored) {
        }
        unregisterClassicReceiver();
        log("PAIRING COMPLETE: BLE auth + classic bond OK");
        status("PAIRING COMPLETE (BLE auth + classic Bluetooth bond)");
        postResult(true, "BLE auth + classic bond OK");
    }

    private void failBond(String reason) {
        if (pairingEnded) return;
        pairingEnded = true;
        main.removeCallbacks(bondTimeoutTask == null ? () -> { } : bondTimeoutTask);
        bondTimeoutTask = null;
        try {
            if (adapter != null && adapter.isDiscovering()) {
                adapter.cancelDiscovery();
            }
        } catch (SecurityException ignored) {
        }
        unregisterClassicReceiver();
        log("Classic bond FAILED: " + reason);
        status("Pairing failed: " + reason);
        postResult(false, "classic bond: " + reason);
    }

    // ------------------------------------------------------------------ helpers

    private byte[] getClientId() {
        SharedPreferences sp = context.getSharedPreferences("pairing", Context.MODE_PRIVATE);
        long id = sp.getLong("client_id", 0L);
        if (id == 0L) {
            byte[] rnd = new byte[8];
            new Random(System.currentTimeMillis()).nextBytes(rnd);
            rnd[7] = 0;
            id = ByteBuffer.wrap(rnd).getLong();
            sp.edit().putLong("client_id", id).apply();
        }
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) (id >>> (56 - 8 * i));
        }
        return out;
    }

    private static String hex(byte[] value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value) {
            sb.append(String.format("%02X ", b));
        }
        return sb.toString();
    }

    public void shutdown() {
        stopScan();
        main.removeCallbacksAndMessages(null);
        unregisterClassicReceiver();
        if (usingModernWifi) {
            releaseCameraNetwork();
            usingModernWifi = false;
        }
        if (adapter != null) {
            try {
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
            } catch (SecurityException ignored) {
            }
        }
        cleanupGatt();
    }
}
