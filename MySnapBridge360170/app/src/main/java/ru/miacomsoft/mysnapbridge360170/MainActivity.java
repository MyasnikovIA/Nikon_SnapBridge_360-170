package ru.miacomsoft.mysnapbridge360170;

import android.Manifest;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ru.miacomsoft.mysnapbridge360170.pairing.PairingManager;

public class MainActivity extends AppCompatActivity {
    private static final boolean NFC_ENABLED = false; // заморожено до отдельного этапа (TODO)
    private static final int REQ_PERMS = 2001;
    private static final int REQ_ENABLE = 2002;

    private TextView statusView;
    private TextView logView;
    private CheckBox debugToggle;
    private Button debugCopy;
    private TextView debugLogView;
    private ScrollView debugScrollView;
    private Button scanButton;
    private PairingManager pairing;
    private final List<PairingManager.CameraDevice> cameras = new ArrayList<>();
    private ArrayAdapter<PairingManager.CameraDevice> listAdapter;
    private final StringBuilder logBuffer = new StringBuilder();
    private final Object debugLock = new Object();
    private final StringBuilder debugText = new StringBuilder();
    private volatile boolean debugCapturing;
    private Process debugProcess;
    private Thread debugThread;
    private int debugViewOffset;
    private volatile int debugCapturedLines;
    private boolean suppressDebugToggle;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int hostPollAttempts;
    private boolean waitingForHost;
    private NfcAdapter nfcAdapter;
    private boolean nfcReaderEnabled;
    private String pendingNfcMac;
    private long lastNfcTagAt;
    private boolean autoConnectAfterNfc;
    private String autoConnectCameraName;
    private boolean autoConnectFallbackWifi;
    private boolean pendingReconnect;
    private boolean wifiPromptShowing;
    private boolean locationPromptShowing;
    private final Runnable nfcScanTimeout = () -> {
        if (!autoConnectAfterNfc) return;
        autoConnectAfterNfc = false;
        autoConnectCameraName = null;
        if (autoConnectFallbackWifi) {
            autoConnectFallbackWifi = false;
            appendLog("Reconnect: камера не найдена по BLE, пробую сохранённый Wi-Fi...");
            if (pairing.hasSavedCamera()) {
                if (!pairing.reconnectSavedCamera()) {
                    appendLog("Reconnect: Wi-Fi-переподключение не запустилось");
                }
            } else {
                statusView.setText("Камера не найдена. Включите камеру и повторите.");
            }
        } else {
            appendLog("NFC: KeyMission не найден по BLE за 20 с");
            statusView.setText("NFC: камера не найдена — проверьте режим сопряжения");
        }
    };
    private final Runnable debugUiRefresh = new Runnable() {
        @Override
        public void run() {
            flushDebugView();
            if (debugCapturing) {
                uiHandler.postDelayed(this, 300);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        statusView = findViewById(R.id.status);
        logView = findViewById(R.id.log);
        debugToggle = findViewById(R.id.debugToggle);
        debugCopy = findViewById(R.id.debugCopy);
        debugLogView = findViewById(R.id.debugLog);
        debugScrollView = findViewById(R.id.debugScroll);
        debugToggle.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressDebugToggle) return;
            if (isChecked) {
                startDebugCapture();
            } else {
                stopDebugCapture();
            }
        });
        debugCopy.setOnClickListener(v -> copyDebugLog());
        scanButton = findViewById(R.id.btnScan);
        ListView listView = findViewById(R.id.cameraList);

        listAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, cameras);
        listView.setAdapter(listAdapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= cameras.size()) return;
            PairingManager.CameraDevice camera = cameras.get(position);
            appendLog("Selected: " + camera.name);
            pairing.connectAndAuth(camera);
        });

        pairing = new PairingManager(this, new PairingManager.Listener() {
            @Override
            public void onLog(String message) {
                appendLog(message);
            }

            @Override
            public void onStatus(String message) {
                statusView.setText(message);
            }

            @Override
            public void onCamerasChanged(List<PairingManager.CameraDevice> list) {
                cameras.clear();
                cameras.addAll(list);
                listAdapter.notifyDataSetChanged();
                if (autoConnectAfterNfc && !cameras.isEmpty()) {
                    boolean reconnectTrigger = autoConnectCameraName != null;
                    PairingManager.CameraDevice camera = null;
                    if (autoConnectCameraName != null) {
                        for (PairingManager.CameraDevice candidate : cameras) {
                            if (autoConnectCameraName.equals(candidate.name)) {
                                camera = candidate;
                                break;
                            }
                        }
                        if (camera == null) return;
                    } else {
                        camera = cameras.get(0);
                    }
                    autoConnectAfterNfc = false;
                    autoConnectCameraName = null;
                    autoConnectFallbackWifi = false;
                    uiHandler.removeCallbacks(nfcScanTimeout);
                    appendLog((reconnectTrigger ? "Reconnect: BLE camera found: "
                            : "NFC: BLE camera found: ") + camera.name);
                    statusView.setText(reconnectTrigger
                            ? "Reconnect: найдена камера, подключение..."
                            : "NFC: найдена камера, подключение...");
                    pairing.connectAndAuth(camera);
                }
            }

            @Override
            public void onPairResult(boolean success, String message) {
                appendLog(success ? "SUCCESS: " + message : "FAILED: " + message);
                if (success) {
                    waitingForHost = true;
                    hostPollAttempts = 0;
                    uiHandler.postDelayed(MainActivity.this::openCameraWhenReady, 1000);
                }
            }
        });

        scanButton.setOnClickListener(v -> {
            if (pairing.isConnecting()) {
                appendLog("Scan: подключение уже выполняется");
                return;
            }
            autoConnectAfterNfc = false;
            autoConnectCameraName = null;
            autoConnectFallbackWifi = false;
            uiHandler.removeCallbacks(nfcScanTimeout);
            startScanWithPermissions();
        });
        View nfcButton = findViewById(R.id.btnNfc);
        if (NFC_ENABLED) {
            nfcButton.setOnClickListener(v -> onNfcButton());
        } else {
            nfcButton.setVisibility(View.GONE);
        }
        findViewById(R.id.btnReconnect).setOnClickListener(v -> startReconnectWithPermissions());
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            autoConnectAfterNfc = false;
            autoConnectCameraName = null;
            autoConnectFallbackWifi = false;
            uiHandler.removeCallbacks(nfcScanTimeout);
            pairing.stopScan();
            appendLog("Scan stopped");
        });
        findViewById(R.id.btnCamera).setOnClickListener(v -> {
            String host = pairing.getPtpHost();
            if (host == null) {
                appendLog("Камера ещё не подключена: сначала выполните сопряжение");
                statusView.setText("Сначала выполните сопряжение камеры");
            } else {
                launchCamera(host);
            }
        });

        if (NFC_ENABLED) {
            nfcAdapter = NfcAdapter.getDefaultAdapter(this);
            if (nfcAdapter == null) {
                appendLog("NFC: not available on this phone (use BLE scan)");
            } else if (!nfcAdapter.isEnabled()) {
                appendLog("NFC: disabled (enable NFC to tap camera)");
            } else {
                appendLog("NFC ready: put camera into pairing mode and tap phone to camera NFC mark");
            }
        }
        if (pairing.hasSavedCamera()) {
            appendLog("Сохранённая камера есть: «Переподключить» работает без режима сопряжения");
        }
        appendLog("Ready. First pairing: camera pairing mode + Scan BLE. Saved camera: Reconnect.");
        if (NFC_ENABLED) {
            handleNfcIntent(getIntent());
        }
    }

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            };
        }
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            };
        }
        return new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
        };
    }

    private boolean ensureLocationEnabledForModernAndroid() {
        if (Build.VERSION.SDK_INT < 29) return true;
        LocationManager locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) return true;
        boolean enabled;
        try {
            enabled = locationManager.isLocationEnabled();
        } catch (Throwable t) {
            appendLog("Location state check failed: " + t);
            return true;
        }
        if (enabled) return true;
        appendLog("Location services are OFF; Wi-Fi scanning may be blocked");
        statusView.setText("Включите геолокацию для поиска Wi-Fi камеры");
        if (!locationPromptShowing) {
            locationPromptShowing = true;
            new AlertDialog.Builder(this)
                    .setTitle("Геолокация выключена")
                    .setMessage("На Android 10+ для поиска Wi-Fi сети камеры нужна геолокация. "
                            + "Приложение не использует её для определения вашего местоположения.")
                    .setPositiveButton("Открыть настройки", (dialog, which) -> {
                        try {
                            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                        } catch (Throwable ignored) {
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .setOnDismissListener(dialog -> locationPromptShowing = false)
                    .show();
        }
        return false;
    }

    private boolean ensureWifiEnabledForModernAndroid() {
        if (Build.VERSION.SDK_INT < 29) return true;
        WifiManager wifi = (WifiManager) getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) return true;
        try {
            if (wifi.isWifiEnabled()) return true;
        } catch (Throwable t) {
            appendLog("Wi-Fi state check failed: " + t);
            return true;
        }
        appendLog("Wi-Fi is OFF; waiting for user to enable it");
        statusView.setText("Включите Wi-Fi на телефоне для подключения к камере");
        if (!wifiPromptShowing) {
            wifiPromptShowing = true;
            new AlertDialog.Builder(this)
                    .setTitle("Wi-Fi выключен")
                    .setMessage("Для подключения к камере включите Wi-Fi на телефоне. "
                            + "На Android 10+ приложение не может включить Wi-Fi само.")
                    .setPositiveButton("Открыть Wi-Fi", (dialog, which) -> {
                        try {
                            startActivity(new Intent(Settings.Panel.ACTION_WIFI));
                        } catch (Throwable t) {
                            try {
                                startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                            } catch (Throwable ignored) {
                            }
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .setOnDismissListener(dialog -> wifiPromptShowing = false)
                    .show();
        }
        return false;
    }

    private boolean hasPermissions() {
        for (String permission : requiredPermissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void startScanWithPermissions() {
        if (!hasPermissions()) {
            requestPermissions(requiredPermissions(), REQ_PERMS);
            return;
        }
        if (!ensureLocationEnabledForModernAndroid()) return;
        if (!ensureWifiEnabledForModernAndroid()) return;
        BluetoothAdapter adapter = pairing.getAdapter();
        if (adapter == null) {
            statusView.setText("Bluetooth adapter is not available");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                appendLog("Bluetooth is OFF, requesting enable...");
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
                return;
            }
        } catch (SecurityException e) {
            appendLog("Bluetooth permission error: " + e);
            return;
        }
        pairing.startScan();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            if (hasPermissions()) {
                if (pendingReconnect) {
                    pendingReconnect = false;
                    startReconnectWithPermissions();
                } else if (pendingNfcMac != null) {
                    String mac = pendingNfcMac;
                    pendingNfcMac = null;
                    connectNfcNow(mac);
                } else {
                    startScanWithPermissions();
                }
            } else {
                pendingNfcMac = null;
                pendingReconnect = false;
                appendLog("Required permissions were not granted");
                statusView.setText("Permissions required");
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ENABLE) {
            if (resultCode == RESULT_OK) {
                if (pendingReconnect) {
                    pendingReconnect = false;
                    startReconnectWithPermissions();
                } else if (pendingNfcMac != null) {
                    String mac = pendingNfcMac;
                    pendingNfcMac = null;
                    connectNfcNow(mac);
                } else {
                    startScanWithPermissions();
                }
            } else {
                pendingNfcMac = null;
                pendingReconnect = false;
                appendLog("Bluetooth was not enabled");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        enableNfcReader();
    }

    @Override
    protected void onPause() {
        disableNfcReader();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNfcIntent(intent);
    }

    private void enableNfcReader() {
        if (!NFC_ENABLED) return;
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter == null || !nfcAdapter.isEnabled() || nfcReaderEnabled) {
            return;
        }
        try {
            int flags = NfcAdapter.FLAG_READER_NFC_A
                    | NfcAdapter.FLAG_READER_NFC_B
                    | NfcAdapter.FLAG_READER_NFC_F
                    | NfcAdapter.FLAG_READER_NFC_V;
            nfcAdapter.enableReaderMode(this, this::onTagDiscovered, flags, null);
            nfcReaderEnabled = true;
        } catch (Exception e) {
            appendLog("NFC reader mode: " + e);
        }
    }

    private void disableNfcReader() {
        if (nfcAdapter != null && nfcReaderEnabled) {
            try {
                nfcAdapter.disableReaderMode(this);
            } catch (Exception e) {
                Log.d("MySnapBridge", "disable NFC reader: " + e);
            }
        }
        nfcReaderEnabled = false;
    }

    private void onTagDiscovered(Tag tag) {
        String mac = readNfcTagMac(tag);
        if (mac != null) {
            runOnUiThread(() -> onNfcMac(mac));
        }
    }

    private String readNfcTagMac(Tag tag) {
        try {
            Ndef ndef = Ndef.get(tag);
            if (ndef == null) return null;
            NdefMessage message = ndef.getCachedNdefMessage();
            if (message == null) {
                try {
                    ndef.connect();
                    message = ndef.getNdefMessage();
                } finally {
                    try {
                        ndef.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            return extractMacFromNdef(message);
        } catch (Exception e) {
            Log.d("MySnapBridge", "NFC tag read: " + e);
            return null;
        }
    }

    private void handleNfcIntent(Intent intent) {
        if (!NFC_ENABLED) return;
        if (intent == null || !NfcAdapter.ACTION_NDEF_DISCOVERED.equals(intent.getAction())) {
            return;
        }
        String mac = null;
        Parcelable[] messages = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES);
        if (messages != null) {
            for (Parcelable parcelable : messages) {
                if (parcelable instanceof NdefMessage) {
                    mac = extractMacFromNdef((NdefMessage) parcelable);
                    if (mac != null) break;
                }
            }
        }
        if (mac == null) {
            Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
            if (tag != null) mac = readNfcTagMac(tag);
        }
        if (mac != null) {
            String value = mac;
            runOnUiThread(() -> onNfcMac(value));
        }
    }

    private static String extractMacFromNdef(NdefMessage message) {
        if (message == null) return null;
        for (NdefRecord record : message.getRecords()) {
            byte[] payload = record.getPayload();
            if (payload == null) continue;
            String text = new String(payload, StandardCharsets.UTF_8);
            int index = text.indexOf("address==");
            if (index >= 0) {
                String mac = normalizeNfcMac(text.substring(index + 8));
                if (mac != null) return mac;
            }
        }
        return null;
    }

    private static String normalizeNfcMac(String raw) {
        if (raw == null) return null;
        Matcher matcher = Pattern.compile("(?i)([0-9a-f]{2}[:-]){5}[0-9a-f]{2}|[0-9a-f]{12}")
                .matcher(raw);
        if (!matcher.find()) return null;
        String hex = matcher.group().replaceAll("[:-]", "").toUpperCase(Locale.US);
        if (hex.length() != 12) return null;
        StringBuilder mac = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) mac.append(':');
            mac.append(hex, i, i + 2);
        }
        return mac.toString();
    }

    private void onNfcMac(String mac) {
        long now = System.currentTimeMillis();
        if (now - lastNfcTagAt < 2500) return;
        lastNfcTagAt = now;
        appendLog("NFC camera MAC: " + mac);
        connectNfcNow(mac);
    }

    private void connectNfcNow(String mac) {
        if (mac == null) return;
        if (!hasPermissions()) {
            pendingNfcMac = mac;
            requestPermissions(requiredPermissions(), REQ_PERMS);
            return;
        }
        BluetoothAdapter adapter = pairing.getAdapter();
        if (adapter == null) {
            appendLog("NFC: Bluetooth adapter is not available");
            statusView.setText("Bluetooth adapter is not available");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                pendingNfcMac = mac;
                appendLog("NFC: Bluetooth is OFF, requesting enable...");
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
                return;
            }
        } catch (SecurityException e) {
            appendLog("NFC Bluetooth permission error: " + e);
            return;
        }
        appendLog("NFC: метка прочитана (" + mac + "), ищу камеру по BLE...");
        statusView.setText("NFC: поиск камеры по BLE...");
        autoConnectAfterNfc = true;
        autoConnectCameraName = null;
        autoConnectFallbackWifi = false;
        uiHandler.removeCallbacks(nfcScanTimeout);
        uiHandler.postDelayed(nfcScanTimeout, 22_000);
        startScanWithPermissions();
    }

    private void onNfcButton() {
        if (!NFC_ENABLED) return;
        appendLog("NFC: put camera into pairing mode and tap phone to camera NFC mark");
        statusView.setText("NFC: приложите телефон к метке камеры");
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(this);
        if (adapter == null) {
            Toast.makeText(this, "NFC не поддерживается этим телефоном", Toast.LENGTH_LONG).show();
            return;
        }
        if (!adapter.isEnabled()) {
            Toast.makeText(this, "Включите NFC", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
            } catch (Exception e) {
                appendLog("NFC settings: " + e);
            }
            return;
        }
        Toast.makeText(this, "Приложите телефон к NFC-метке камеры", Toast.LENGTH_LONG).show();
        enableNfcReader();
    }

    private void startReconnectWithPermissions() {
        String savedName = pairing.getSavedCameraName();
        boolean savedWifi = pairing.hasSavedCamera();
        if ((savedName == null || savedName.isEmpty()) && !savedWifi) {
            appendLog("Reconnect: нет сохранённой камеры — сначала выполните первое сопряжение");
            statusView.setText("Сначала выполните первое сопряжение камеры");
            return;
        }
        if (autoConnectAfterNfc || pairing.isConnecting()) {
            appendLog("Reconnect: уже выполняется, подождите");
            return;
        }
        if (!hasPermissions()) {
            pendingReconnect = true;
            requestPermissions(requiredPermissions(), REQ_PERMS);
            return;
        }
        if (!ensureLocationEnabledForModernAndroid()) return;
        if (!ensureWifiEnabledForModernAndroid()) return;
        BluetoothAdapter adapter = pairing.getAdapter();
        if (savedName != null && !savedName.isEmpty() && adapter != null) {
            try {
                if (adapter.isEnabled()) {
                    appendLog("Reconnect: BLE search for " + savedName + "...");
                    statusView.setText("Переподключение: поиск камеры по BLE...");
                    autoConnectAfterNfc = true;
                    autoConnectCameraName = savedName;
                    autoConnectFallbackWifi = true;
                    uiHandler.removeCallbacks(nfcScanTimeout);
                    uiHandler.postDelayed(nfcScanTimeout, 25_000);
                    startScanWithPermissions();
                    return;
                }
                pendingReconnect = true;
                appendLog("Reconnect: Bluetooth is OFF, requesting enable...");
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
                return;
            } catch (SecurityException e) {
                appendLog("Reconnect Bluetooth permission error: " + e);
            }
        }
        startSavedWifiReconnect();
    }

    private void startSavedWifiReconnect() {
        if (!pairing.hasSavedCamera()) {
            appendLog("Reconnect: нет сохранённого Wi-Fi камеры");
            statusView.setText("Камера не найдена. Включите камеру и повторите.");
            return;
        }
        if (!ensureLocationEnabledForModernAndroid()) return;
        if (!ensureWifiEnabledForModernAndroid()) return;
        appendLog("Reconnect: Wi-Fi к сохранённой камере...");
        statusView.setText("Переподключение к сохранённой камере по Wi-Fi...");
        if (!pairing.reconnectSavedCamera()) {
            appendLog("Reconnect: не удалось начать Wi-Fi-переподключение");
        }
    }

    private void startDebugCapture() {
        if (debugCapturing) return;
        long startedAt = System.currentTimeMillis();
        String logcatStart = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date(startedAt));
        String appVersion = "?";
        try {
            appVersion = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        String header = "=== DEBUG START "
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date(startedAt)) + " ===\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + ", Android " + Build.VERSION.RELEASE + "\n"
                + "App: MySnapBridge 360 " + appVersion + "\n";
        synchronized (debugLock) {
            debugText.setLength(0);
            debugText.append(header);
            debugCapturedLines = 0;
            debugProcess = null;
        }
        debugViewOffset = 0;
        if (debugLogView != null) debugLogView.setText("");
        if (debugCopy != null) debugCopy.setEnabled(false);
        debugCapturing = true;
        flushDebugView();
        uiHandler.removeCallbacks(debugUiRefresh);
        uiHandler.postDelayed(debugUiRefresh, 300);
        debugThread = new Thread(() -> {
            Process process = null;
            try {
                ProcessBuilder builder = new ProcessBuilder(
                        "/system/bin/logcat", "-v", "time", "-T", logcatStart);
                builder.redirectErrorStream(true);
                process = builder.start();
                synchronized (debugLock) {
                    debugProcess = process;
                }
                if (!debugCapturing) {
                    process.destroy();
                    return;
                }
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!debugCapturing) break;
                        synchronized (debugLock) {
                            debugText.append(line).append('\n');
                            debugCapturedLines++;
                        }
                    }
                }
            } catch (Throwable t) {
                if (debugCapturing) {
                    synchronized (debugLock) {
                        debugText.append("logcat error: ").append(t).append('\n');
                        debugCapturedLines++;
                    }
                }
            } finally {
                synchronized (debugLock) {
                    debugProcess = null;
                }
                if (debugCapturing) {
                    uiHandler.post(this::finishDebugCaptureUnexpectedly);
                }
            }
        }, "snapbridge-logcat");
        debugThread.setDaemon(true);
        debugThread.start();
    }

    private void finishDebugCaptureUnexpectedly() {
        if (!debugCapturing) return;
        debugCapturing = false;
        uiHandler.removeCallbacks(debugUiRefresh);
        appendDebugFooter();
        flushDebugView();
        if (debugCopy != null) {
            debugCopy.setEnabled(debugCapturedLines > 0);
        }
        if (debugToggle != null && debugToggle.isChecked()) {
            suppressDebugToggle = true;
            debugToggle.setChecked(false);
            suppressDebugToggle = false;
        }
    }

    private void stopDebugCapture() {
        boolean wasCapturing = debugCapturing;
        debugCapturing = false;
        uiHandler.removeCallbacks(debugUiRefresh);
        Process process;
        synchronized (debugLock) {
            process = debugProcess;
            debugProcess = null;
        }
        if (process != null) process.destroy();
        Thread thread = debugThread;
        if (wasCapturing && thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (wasCapturing) appendDebugFooter();
        flushDebugView();
        if (debugCopy != null) {
            debugCopy.setEnabled(debugCapturedLines > 0);
        }
    }

    private void appendDebugFooter() {
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        synchronized (debugLock) {
            debugText.append("=== DEBUG STOP ").append(stamp).append(" ===\n");
        }
    }

    private void flushDebugView() {
        if (debugLogView == null) return;
        String chunk;
        synchronized (debugLock) {
            if (debugViewOffset >= debugText.length()) return;
            chunk = debugText.substring(debugViewOffset);
            debugViewOffset = debugText.length();
        }
        debugLogView.append(chunk);
        if (debugScrollView != null) {
            debugScrollView.post(() -> debugScrollView.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void copyDebugLog() {
        String text;
        synchronized (debugLock) {
            text = debugText.toString();
        }
        if (text.isEmpty()) {
            Toast.makeText(this, "Лог отладки пуст", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                Toast.makeText(this, "Буфер обмена недоступен", Toast.LENGTH_SHORT).show();
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("SnapBridge debug log", text));
            Toast.makeText(this, "Лог отладки скопирован в буфер обмена",
                    Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Ошибка копирования: " + t, Toast.LENGTH_LONG).show();
        }
    }

    private void appendLog(String message) {
        if (logBuffer.length() > 20000) {
            logBuffer.delete(0, logBuffer.length() - 15000);
        }
        logBuffer.append(message).append('\n');
        logView.setText(logBuffer);
    }

    private void openCameraWhenReady() {
        if (!waitingForHost) return;
        String host = pairing.getPtpHost();
        if (host != null) {
            waitingForHost = false;
            launchCamera(host);
            return;
        }
        if (++hostPollAttempts <= 20) {
            uiHandler.postDelayed(this::openCameraWhenReady, 1000);
        } else {
            waitingForHost = false;
            appendLog("Адрес камеры не получен; нажмите «Камера» позже");
            statusView.setText("Камера подключена, но IP ещё не получен");
        }
    }

    private void launchCamera(String host) {
        Intent intent = new Intent(this, CameraActivity.class);
        intent.putExtra(CameraActivity.EXTRA_HOST, host);
        startActivity(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (debugCapturing) {
            stopDebugCapture();
        } else {
            uiHandler.removeCallbacks(debugUiRefresh);
        }
        uiHandler.removeCallbacksAndMessages(null);
        if (pairing != null) {
            pairing.shutdown();
        }
    }
}
