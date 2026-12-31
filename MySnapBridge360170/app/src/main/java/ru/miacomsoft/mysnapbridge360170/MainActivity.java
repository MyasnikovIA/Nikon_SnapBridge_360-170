package ru.miacomsoft.mysnapbridge360170;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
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
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
    private Button scanButton;
    private PairingManager pairing;
    private final List<PairingManager.CameraDevice> cameras = new ArrayList<>();
    private ArrayAdapter<PairingManager.CameraDevice> listAdapter;
    private final StringBuilder logBuffer = new StringBuilder();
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
                    Manifest.permission.NEARBY_WIFI_DEVICES
            };
        }
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION
            };
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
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
        appendLog("Reconnect: Wi-Fi к сохранённой камере...");
        statusView.setText("Переподключение к сохранённой камере по Wi-Fi...");
        if (!pairing.reconnectSavedCamera()) {
            appendLog("Reconnect: не удалось начать Wi-Fi-переподключение");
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
        uiHandler.removeCallbacksAndMessages(null);
        if (pairing != null) {
            pairing.shutdown();
        }
    }
}
