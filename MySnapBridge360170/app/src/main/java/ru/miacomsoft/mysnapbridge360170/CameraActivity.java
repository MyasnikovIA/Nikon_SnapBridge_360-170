package ru.miacomsoft.mysnapbridge360170;

import android.Manifest;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.util.Log;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.miacomsoft.mysnapbridge360170.pairing.PtpClient;

public class CameraActivity extends AppCompatActivity {
    public static final String EXTRA_HOST = "host";
    private static final int REQ_STORAGE = 3001;
    private static final int REQ_STORAGE_TREE = 3002;
    private static final int DL_NONE = 0;
    private static final int DL_QUEUED = 1;
    private static final int DL_DOWNLOADING = 2;
    private static final int DL_SAVED = 3;
    private static final int DL_ERROR = 4;
    private static final int DELETE_CAMERA = 1;
    private static final int DELETE_DEVICE = 2;
    private static final int DELETE_BOTH = 3;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<Row> rows = new ArrayList<>();
    private final List<PtpClient.PtpObject> files = new ArrayList<>();
    private final List<SettingSpec> settingSpecs = new ArrayList<>();
    private final Map<Integer, String> settingValues = new HashMap<>();
    private final Map<Integer, Integer> settingTypes = new HashMap<>();
    private final Set<Integer> unsupportedSettings = new HashSet<>();
    private final Map<Integer, DownloadState> downloadStates = new HashMap<>();
    private final Set<String> savedFileNames = new HashSet<>();
    private final Set<Integer> selectedHandles = new HashSet<>();
    private final Map<String, SavedFileRef> savedFileRefs = new HashMap<>();
    private final LruCache<String, Bitmap> thumbCache = new LruCache<>(32);
    private final Set<String> thumbLoading = new HashSet<>();
    private final Map<Integer, PtpClient.DeviceProperty> propertyDescriptors = new ConcurrentHashMap<>();
    private final List<SettingSpec> dynamicSettingSpecs = new ArrayList<>();
    private final Object downloadLock = new Object();
    private final ArrayDeque<PtpClient.PtpObject> downloadQueue = new ArrayDeque<>();
    private final ArrayDeque<PtpClient.PtpObject> permissionPendingQueue = new ArrayDeque<>();
    private boolean downloadWorkerRunning;
    private boolean permissionRequestInProgress;
    private boolean formattingCard;
    private SaveLocationStore saveStore;
    private volatile SaveLocationStore.Location currentSaveLocation;
    private volatile SaveLocationStore.Location defaultSaveLocation;
    private String pendingStoragePath;

    private TextView statusView;
    private TextView hintView;
    private ListView listView;
    private RowAdapter adapter;
    private PtpClient session;
    private String host;
    private LinearLayout capturePanel;
    private WebView livePreview;
    private volatile boolean livePanoPageReady;
    private Button btnPhoto;
    private Button btnVideo;
    private Button btnLive;
    private Button btnSelect;
    private Button btnSelectAll;
    private Button btnSelectDelete;
    private Button btnSelectCancel;
    private LinearLayout selectionBar;
    private boolean selectionMode;
    private boolean filesMode = true;
    private boolean filesLoaded;
    private boolean settingsLoaded;
    private boolean loadingFiles;
    private boolean loadingSettings;
    private boolean connected;
    private volatile boolean captureActive;
    private volatile boolean previewActive;
    private boolean previewBusy;
    private boolean captureBusy;
    private volatile boolean recording;
    private volatile boolean videoStarting;
    private long recordingStartedAt;
    private volatile long captureGeneration;
    private volatile long previewGeneration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_camera);
        saveStore = new SaveLocationStore(this);
        currentSaveLocation = saveStore.getCurrent();
        defaultSaveLocation = saveStore.getDefault();
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.cameraRoot), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        statusView = findViewById(R.id.cameraStatus);
        hintView = findViewById(R.id.cameraHint);
        listView = findViewById(R.id.cameraList);
        adapter = new RowAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            Row row = rows.get(position);
            if (selectionMode) {
                if (row.payload instanceof PtpClient.PtpObject) {
                    toggleSelection(((PtpClient.PtpObject) row.payload).handle);
                }
                return;
            }
            if (filesMode) {
                if (row.payload instanceof PtpClient.PtpObject) {
                    onFileClicked((PtpClient.PtpObject) row.payload);
                }
            } else if (row.payload instanceof SettingSpec) {
                onSettingClicked((SettingSpec) row.payload);
            }
        });
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            if (!filesMode || position < 0 || position >= rows.size()) return false;
            Row row = rows.get(position);
            if (row.payload instanceof PtpClient.PtpObject) {
                if (selectionMode) {
                    toggleSelection(((PtpClient.PtpObject) row.payload).handle);
                } else {
                    enterSelectionMode(position);
                }
                return true;
            }
            return false;
        });

        capturePanel = findViewById(R.id.capturePanel);
        livePreview = findViewById(R.id.livePreview);
        if (livePreview != null) {
            initLivePreviewView();
        }
        btnPhoto = findViewById(R.id.btnPhoto);
        btnVideo = findViewById(R.id.btnVideo);
        btnLive = findViewById(R.id.btnLive);
        btnSelect = findViewById(R.id.btnSelect);
        selectionBar = findViewById(R.id.selectionBar);
        btnSelectAll = findViewById(R.id.btnSelectAll);
        btnSelectDelete = findViewById(R.id.btnSelectDelete);
        btnSelectCancel = findViewById(R.id.btnSelectCancel);
        btnSelect.setOnClickListener(v -> {
            if (selectionMode) {
                exitSelectionMode();
            } else {
                enterSelectionMode(-1);
            }
        });
        btnSelectAll.setOnClickListener(v -> toggleSelectAll());
        btnSelectDelete.setOnClickListener(v -> confirmDeleteSelected());
        btnSelectCancel.setOnClickListener(v -> exitSelectionMode());

        Button filesButton = findViewById(R.id.btnFiles);
        Button settingsButton = findViewById(R.id.btnSettings);
        filesButton.setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            if (captureActive) leaveCaptureMode();
            filesMode = true;
            renderMode();
            if (connected) loadFiles();
        });
        settingsButton.setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            if (captureActive) leaveCaptureMode();
            filesMode = false;
            if (!settingsLoaded && connected) {
                loadSettings();
            }
            renderMode();
        });
        findViewById(R.id.btnCapture).setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            enterCaptureMode();
        });
        btnPhoto.setOnClickListener(v -> takePhoto());
        btnVideo.setOnClickListener(v -> toggleVideo());
        btnLive.setOnClickListener(v -> toggleLivePreview());
        findViewById(R.id.btnRefresh).setOnClickListener(v -> {
            if (!connected) {
                statusView.setText("PTP ещё не подключён");
                return;
            }
            if (captureActive) {
                statusView.setText("Снятые фото и видео появятся во вкладке «Файлы»");
                return;
            }
            if (filesMode) {
                loadFiles();
            } else {
                loadSettings();
            }
        });

        buildSettingSpecs();
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) {
            statusView.setText("Нет адреса камеры. Сопрягите камеру снова.");
            return;
        }
        statusView.setText("PTP: подключение к " + host + "...");
        updateStorageHint();
        session = new PtpClient(this, host, new PtpClient.Listener() {
            @Override
            public void onLog(String message) {
                Log.d("MySnapBridge", message);
            }

            @Override
            public void onStatus(String message) {
                main.post(() -> statusView.setText(message));
            }

            @Override
            public void onFinished(boolean success, String message) {
                if (!success) {
                    connected = false;
                    main.post(() -> {
                        statusView.setText("PTP ошибка: " + message);
                    hintView.setText("Камера, вероятно, ушла в сон. Разбудите её кнопкой съёмки, вернитесь назад и нажмите «Переподключить».");
                        updateCaptureUi();
                    });
                }
            }

            @Override
            public void onConnected() {
                connected = true;
                main.post(() -> {
                    statusView.setText("PTP подключён");
                    loadFiles();
                    loadSettings();
                    updateCaptureUi();
                });
            }
        }, true);
        session.start();
    }

    // ------------------------------------------------------------------ files

    private void loadFiles() {
        if (!connected || loadingFiles) return;
        loadingFiles = true;
        statusView.setText("Чтение списка файлов...");
        executor.execute(() -> {
            try {
                List<PtpClient.PtpObject> all = session.listObjects();
                List<PtpClient.PtpObject> media = new ArrayList<>();
                List<PtpClient.PtpObject> other = new ArrayList<>();
                for (PtpClient.PtpObject o : all) {
                    if (o.name == null || o.name.trim().isEmpty()) continue;
                    if (o.format == 0x3001) continue;
                    if (isMediaName(o.name)) {
                        media.add(o);
                    } else {
                        other.add(o);
                    }
                }
                if (!media.isEmpty()) {
                    all = media;
                } else {
                    all = other;
                }
                final List<PtpClient.PtpObject> result = all;
                final Map<String, SavedFileRef> saved = findSavedFileRefs();
                main.post(() -> {
                    loadingFiles = false;
                    filesLoaded = true;
                    files.clear();
                    files.addAll(result);
                    savedFileNames.clear();
                    savedFileRefs.clear();
                    savedFileRefs.putAll(saved);
                    savedFileNames.addAll(saved.keySet());
                    for (PtpClient.PtpObject file : result) {
                        DownloadState state = downloadStates.get(file.handle);
                        if (state == null) {
                            state = new DownloadState();
                            downloadStates.put(file.handle, state);
                        }
                        if (state.state != DL_QUEUED && state.state != DL_DOWNLOADING) {
                            boolean isSaved = savedFileNames.contains(chooseFileName(file));
                            state.state = isSaved ? DL_SAVED : DL_NONE;
                            state.progress = isSaved ? 100 : 0;
                            state.error = null;
                        }
                    }
                    if (filesMode && !captureActive) {
                        renderFilesRows();
                    }
                    statusView.setText("Найдено файлов: " + files.size());
                });
            } catch (Throwable t) {
                loadingFiles = false;
                main.post(() -> statusView.setText("Не удалось получить список: " + t));
            }
        });
    }

    private void renderFilesRows() {
        rows.clear();
        if (selectionMode) {
            Set<Integer> present = new HashSet<>();
            for (PtpClient.PtpObject file : files) {
                present.add(file.handle);
            }
            selectedHandles.retainAll(present);
        }
        for (PtpClient.PtpObject file : files) {
            Row row = new Row();
            row.title = file.name;
            row.subtitle = typeLabel(file.name) + "  ·  " + formatSize(file.size)
                    + "  ·  handle 0x" + Integer.toHexString(file.handle);
            row.payload = file;
            rows.add(row);
        }
        adapter.notifyDataSetChanged();
        updateSelectionUi();
    }

    private void enterSelectionMode(int position) {
        if (!filesMode || captureActive) return;
        if (files.isEmpty()) {
            statusView.setText("Нет файлов для выбора");
            return;
        }
        selectionMode = true;
        selectedHandles.clear();
        if (position >= 0 && position < rows.size()) {
            Row row = rows.get(position);
            if (row.payload instanceof PtpClient.PtpObject) {
                selectedHandles.add(((PtpClient.PtpObject) row.payload).handle);
            }
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
        statusView.setText("Выберите файлы и нажмите «Удалить»");
    }

    private void exitSelectionMode() {
        if (!selectionMode && selectedHandles.isEmpty()) {
            updateSelectionUi();
            return;
        }
        selectionMode = false;
        selectedHandles.clear();
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelection(int handle) {
        if (!selectionMode) return;
        if (!selectedHandles.remove(handle)) {
            selectedHandles.add(handle);
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelectAll() {
        if (!selectionMode) return;
        Set<Integer> all = new HashSet<>();
        for (PtpClient.PtpObject file : files) {
            all.add(file.handle);
        }
        if (!all.isEmpty() && selectedHandles.containsAll(all)) {
            selectedHandles.clear();
        } else {
            selectedHandles.clear();
            selectedHandles.addAll(all);
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void updateSelectionUi() {
        if (btnSelect == null || selectionBar == null) return;
        boolean showSelect = filesMode && !captureActive;
        btnSelect.setVisibility(showSelect ? View.VISIBLE : View.GONE);
        btnSelect.setText(selectionMode ? "Готово" : "Выбрать");
        btnSelect.setEnabled(selectionMode || !files.isEmpty());
        selectionBar.setVisibility(selectionMode && showSelect ? View.VISIBLE : View.GONE);
        if (!selectionMode || !showSelect) return;
        boolean allSelected = !files.isEmpty();
        for (PtpClient.PtpObject file : files) {
            if (!selectedHandles.contains(file.handle)) {
                allSelected = false;
                break;
            }
        }
        btnSelectAll.setText(allSelected ? "Снять" : "Все");
        btnSelectAll.setEnabled(!files.isEmpty());
        btnSelectDelete.setText("Удалить (" + selectedHandles.size() + ")");
        btnSelectDelete.setEnabled(!selectedHandles.isEmpty());
    }

    private void confirmDeleteSelected() {
        if (!selectionMode) return;
        final List<PtpClient.PtpObject> targets = new ArrayList<>();
        for (PtpClient.PtpObject file : files) {
            if (selectedHandles.contains(file.handle)) {
                targets.add(file);
            }
        }
        if (targets.isEmpty()) return;
        if (formattingCard) {
            statusView.setText("Идёт форматирование карты памяти...");
            return;
        }
        for (PtpClient.PtpObject file : targets) {
            DownloadState state = downloadStates.get(file.handle);
            if (state != null && (state.state == DL_QUEUED || state.state == DL_DOWNLOADING)) {
                statusView.setText("Некоторые выбранные файлы ещё скачиваются; дождитесь завершения");
                return;
            }
        }
        boolean canCamera = connected;
        boolean canDevice = false;
        for (PtpClient.PtpObject file : targets) {
            if (hasLocalCopy(file)) {
                canDevice = true;
                break;
            }
        }
        if (!canCamera && !canDevice) {
            statusView.setText("Нет доступных копий для удаления");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Integer> actions = new ArrayList<>();
        if (canCamera) {
            labels.add("Удалить с карты камеры");
            actions.add(DELETE_CAMERA);
        }
        if (canDevice) {
            labels.add("Удалить с устройства Android");
            actions.add(DELETE_DEVICE);
        }
        if (canCamera && canDevice) {
            labels.add("Удалить с карты и с устройства Android");
            actions.add(DELETE_BOTH);
        }
        new AlertDialog.Builder(this)
                .setTitle("Удалить выбранные файлы (" + targets.size() + ")")
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        confirmDeleteFiles(targets, actions.get(which)))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void confirmDeleteFiles(List<PtpClient.PtpObject> targets, int action) {
        String target;
        if (action == DELETE_CAMERA) target = "с карты памяти камеры";
        else if (action == DELETE_DEVICE) target = "с устройства Android";
        else target = "с карты памяти камеры и с устройства Android";
        new AlertDialog.Builder(this)
                .setTitle("Подтвердите удаление")
                .setMessage("Будет удалено файлов: " + targets.size() + ", " + target
                        + ".\n\nЭто действие нельзя отменить.")
                .setPositiveButton("Удалить", (dialog, which) ->
                        performDeleteFiles(targets, action))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void performDeleteFiles(List<PtpClient.PtpObject> targets, int action) {
        if ((action == DELETE_CAMERA || action == DELETE_BOTH) && !connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        exitSelectionMode();
        for (PtpClient.PtpObject file : targets) {
            if (action == DELETE_DEVICE) {
                if (hasLocalCopy(file)) {
                    deleteLocalFile(file, chooseFileName(file));
                }
            } else {
                deleteCameraFile(file, action == DELETE_BOTH);
            }
        }
    }

    private void onFileClicked(PtpClient.PtpObject file) {
        if (file == null) return;
        DownloadState state = downloadStates.get(file.handle);
        String fileName = chooseFileName(file);
        if (state != null && state.state == DL_SAVED && isImageName(file.name)) {
            SavedFileRef ref = savedFileRefs.get(fileName);
            if (ref != null) {
                ArrayList<String> names = new ArrayList<>();
                ArrayList<String> paths = new ArrayList<>();
                ArrayList<String> uris = new ArrayList<>();
                int current = -1;
                for (PtpClient.PtpObject candidate : files) {
                    DownloadState candidateState = downloadStates.get(candidate.handle);
                    if (candidateState == null || candidateState.state != DL_SAVED
                            || !isImageName(candidate.name)) {
                        continue;
                    }
                    String candidateName = chooseFileName(candidate);
                    SavedFileRef candidateRef = savedFileRefs.get(candidateName);
                    if (candidateRef == null) continue;
                    if (candidate.handle == file.handle) {
                        current = names.size();
                    }
                    names.add(candidate.name);
                    paths.add(candidateRef.file != null
                            ? candidateRef.file.getAbsolutePath() : null);
                    uris.add(candidateRef.uri != null
                            ? candidateRef.uri.toString() : null);
                }
                if (current >= 0 && !names.isEmpty()) {
                    PanoViewerActivity.start(this, names, paths, uris, current);
                    return;
                }
                PanoViewerActivity.start(this, file.name, ref.file, ref.uri);
                return;
            }
            statusView.setText("Локальная копия не найдена; нажмите «Обновить»");
            return;
        }
        enqueueDownload(file);
    }

    private void enqueueDownload(PtpClient.PtpObject file) {
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        if (formattingCard) {
            statusView.setText("Идёт форматирование карты памяти...");
            return;
        }
        if (file == null) return;
        DownloadState state = downloadStates.get(file.handle);
        if (state == null) {
            state = new DownloadState();
            downloadStates.put(file.handle, state);
        }
        if (state.state == DL_QUEUED || state.state == DL_DOWNLOADING) {
            return;
        }
        state.state = DL_QUEUED;
        state.progress = 0;
        state.error = null;
        if (filesMode && !captureActive) {
            adapter.notifyDataSetChanged();
        }
        statusView.setText("В очереди: " + file.name);
        if (needsLegacyStoragePermission() && !hasLegacyWritePermission()) {
            permissionPendingQueue.addLast(file);
            if (!permissionRequestInProgress) {
                requestStoragePermissions();
            }
            return;
        }
        addToDownloadQueue(file);
    }

    private void addToDownloadQueue(PtpClient.PtpObject file) {
        boolean start;
        synchronized (downloadLock) {
            downloadQueue.addLast(file);
            start = !downloadWorkerRunning;
            if (start) downloadWorkerRunning = true;
        }
        if (start) {
            executor.execute(this::processDownloadQueue);
        }
    }

    private void processDownloadQueue() {
        while (true) {
            final PtpClient.PtpObject file;
            synchronized (downloadLock) {
                file = downloadQueue.pollFirst();
                if (file == null) {
                    downloadWorkerRunning = false;
                    break;
                }
            }
            final String fileName = chooseFileName(file);
            main.post(() -> {
                DownloadState state = downloadStates.get(file.handle);
                if (state != null) {
                    state.state = DL_DOWNLOADING;
                    state.progress = 0;
                    state.error = null;
                }
                if (filesMode && !captureActive) {
                    statusView.setText("Скачивание " + file.name + "...");
                    adapter.notifyDataSetChanged();
                }
            });
            DownloadSink sink = null;
            try {
                sink = openDownloadSink(fileName);
                PtpClient.DownloadProgress progress = (received, total) -> {
                    long effectiveTotal = total > 0 ? total : file.size;
                    int percent = effectiveTotal > 0
                            ? (int) Math.max(0, Math.min(100, received * 100 / effectiveTotal)) : 0;
                    main.post(() -> {
                        DownloadState state = downloadStates.get(file.handle);
                        if (state == null || state.state != DL_DOWNLOADING) return;
                        state.progress = percent;
                        if (filesMode && !captureActive) {
                            adapter.notifyDataSetChanged();
                        }
                    });
                };
                long written = session.downloadObject(file.handle, sink.out, progress);
                finishDownloadSink(sink);
                final SavedFileRef downloadedRef = SavedFileRef.fromSink(fileName, sink);
                final String savedPath = sink.displayPath;
                final long size = written;
                main.post(() -> {
                    DownloadState state = downloadStates.get(file.handle);
                    if (state != null) {
                        state.state = DL_SAVED;
                        state.progress = 100;
                        state.error = null;
                    }
                    savedFileNames.add(fileName);
                    if (downloadedRef != null) {
                        savedFileRefs.put(fileName, downloadedRef);
                        thumbCache.remove(downloadedRef.cacheKey());
                    }
                    if (filesMode && !captureActive) {
                        statusView.setText("Скачано: " + savedPath);
                        hintView.setText("Файл: " + savedPath + "  (" + size + " байт)");
                        adapter.notifyDataSetChanged();
                    }
                });
            } catch (Throwable t) {
                abortDownloadSink(sink);
                main.post(() -> {
                    DownloadState state = downloadStates.get(file.handle);
                    if (state != null) {
                        state.state = DL_ERROR;
                        state.progress = 0;
                        state.error = String.valueOf(t);
                    }
                    if (filesMode && !captureActive) {
                        statusView.setText("Ошибка скачивания " + file.name + ": " + t);
                        adapter.notifyDataSetChanged();
                    }
                });
            }
        }
        main.post(() -> {
            if (filesMode && !captureActive) {
                adapter.notifyDataSetChanged();
            }
        });
    }

    private static String chooseFileName(PtpClient.PtpObject file) {
        String name = file.name;
        if (name == null || name.trim().isEmpty()) {
            name = "object_" + Integer.toHexString(file.handle);
        }
        name = name.replace("\\\\", "_").replace("/", "_")
                .replace(":", "_").replace("*", "_").replace("?", "_")
                .replace("\"", "_").replace("<", "_").replace(">", "_").replace("|", "_");
        if (!name.contains(".")) {
            name += extensionForFormat(file.format);
        }
        return name;
    }

    private static final class DownloadSink {
        OutputStream out;
        Uri uri;
        File file;
        String displayPath;
        boolean mediaStorePending;
        boolean treeDocument;
    }

    private static final class SavedFileRef {
        final String name;
        final File file;
        final Uri uri;
        final boolean treeDocument;

        SavedFileRef(String name, File file, Uri uri, boolean treeDocument) {
            this.name = name;
            this.file = file;
            this.uri = uri;
            this.treeDocument = treeDocument;
        }

        static SavedFileRef fromSink(String name, DownloadSink sink) {
            if (sink == null) return null;
            if (sink.file != null) {
                return new SavedFileRef(name, sink.file, null, false);
            }
            if (sink.uri != null) {
                return new SavedFileRef(name, null, sink.uri, sink.treeDocument);
            }
            return null;
        }

        String cacheKey() {
            if (file != null) return "file:" + file.getAbsolutePath();
            if (uri != null) return "uri:" + uri;
            return "name:" + name;
        }
    }

    private DownloadSink openDownloadSink(String fileName) throws IOException {
        SaveLocationStore.Location location = currentSaveLocation;
        if (location == null && saveStore != null) location = saveStore.getCurrent();
        if (location == null) {
            location = SaveLocationStore.pathLocation(SaveLocationStore.standardPath());
        }
        if (location.isTree()) {
            return openTreeDownloadSink(location, fileName);
        }
        boolean standard = isStandardPath(location.path);
        if (standard && Build.VERSION.SDK_INT >= 29) {
            DownloadSink media = openMediaStoreDownloadSink(fileName);
            if (media != null) return media;
        }
        if (location.path != null && canUseDirectPath(location.path)) {
            try {
                return openDirectDownloadSink(location.path, fileName);
            } catch (IOException e) {
                Log.d("MySnapBridge", "direct destination failed: " + e);
                if (!standard) throw e;
            }
        }
        if (standard) {
            return openAppSpecificDownloadSink(fileName);
        }
        throw new IOException("Нет доступа к каталогу " + location.display
                + ". Выберите папку через проводник или выдайте разрешение.");
    }

    private DownloadSink openMediaStoreDownloadSink(String fileName) {
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType(fileName));
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/SnapBridge360");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("MediaStore insert failed");
            OutputStream out = getContentResolver().openOutputStream(uri);
            if (out == null) throw new IOException("MediaStore openOutputStream failed");
            DownloadSink sink = new DownloadSink();
            sink.uri = uri;
            sink.out = out;
            sink.mediaStorePending = true;
            sink.displayPath = Environment.DIRECTORY_DOWNLOADS + "/SnapBridge360/" + fileName;
            return sink;
        } catch (Exception e) {
            Log.d("MySnapBridge", "MediaStore destination failed: " + e);
            if (uri != null) {
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    private DownloadSink openDirectDownloadSink(String directory, String fileName) throws IOException {
        File dir = new File(directory);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Не удалось создать каталог " + directory);
        }
        File file = new File(dir, fileName);
        DownloadSink sink = new DownloadSink();
        sink.file = file;
        sink.out = new FileOutputStream(file);
        sink.displayPath = file.getAbsolutePath();
        return sink;
    }

    private DownloadSink openAppSpecificDownloadSink(String fileName) throws IOException {
        File base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = getFilesDir();
        return openDirectDownloadSink(new File(base, "SnapBridge360").getAbsolutePath(), fileName);
    }

    private DownloadSink openTreeDownloadSink(SaveLocationStore.Location location,
                                              String fileName) throws IOException {
        Uri document = null;
        try {
            Uri tree = location.uri;
            String parentId = DocumentsContract.getTreeDocumentId(tree);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
            document = DocumentsContract.createDocument(getContentResolver(),
                    parent, mimeType(fileName), fileName);
            if (document == null) throw new IOException("createDocument failed");
            OutputStream out = getContentResolver().openOutputStream(document);
            if (out == null) throw new IOException("openOutputStream failed");
        DownloadSink sink = new DownloadSink();
        sink.uri = document;
        sink.treeDocument = true;
        sink.out = out;
            sink.displayPath = location.display + "/" + fileName;
            return sink;
        } catch (Exception e) {
            if (document != null) {
                try {
                    getContentResolver().delete(document, null, null);
                } catch (Exception ignored) {
                }
            }
            throw new IOException("Не удалось сохранить в выбранную папку: " + e, e);
        }
    }

    private void finishDownloadSink(DownloadSink sink) throws IOException {
        if (sink == null) return;
        try {
            sink.out.close();
        } finally {
            if (sink.mediaStorePending && sink.uri != null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(sink.uri, values, null, null);
            }
            if (sink.file != null) {
                try {
                    MediaScannerConnection.scanFile(this,
                            new String[]{sink.file.getAbsolutePath()}, null, null);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void abortDownloadSink(DownloadSink sink) {
        if (sink == null) return;
        try {
            sink.out.close();
        } catch (Exception ignored) {
        }
        if (sink.uri != null) {
            try {
                getContentResolver().delete(sink.uri, null, null);
            } catch (Exception ignored) {
            }
        }
        if (sink.file != null) {
            //noinspection ResultOfMethodCallIgnored
            sink.file.delete();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            permissionRequestInProgress = false;
            boolean granted = isPermissionGranted(permissions, grantResults,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE);
            if (granted) {
                String pending = pendingStoragePath;
                pendingStoragePath = null;
                if (pending != null && Build.VERSION.SDK_INT < 29) {
                    setStoragePath(pending);
                }
            } else {
                pendingStoragePath = null;
                statusView.setText("Без разрешения на запись выбранный каталог может быть недоступен");
            }
            while (!permissionPendingQueue.isEmpty()) {
                PtpClient.PtpObject file = permissionPendingQueue.pollFirst();
                addToDownloadQueue(file);
            }
            refreshStorageUi();
        }
    }

    private static boolean isPermissionGranted(String[] permissions, int[] grantResults,
                                               String requested) {
        if (permissions == null || grantResults == null) return false;
        for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
            if (requested.equals(permissions[i])) {
                return grantResults[i] == PackageManager.PERMISSION_GRANTED;
            }
        }
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingStoragePath != null && Build.VERSION.SDK_INT >= 30
                && Environment.isExternalStorageManager()) {
            String path = pendingStoragePath;
            pendingStoragePath = null;
            setStoragePath(path);
        }
        if (settingsLoaded && !filesMode && !captureActive && adapter != null) {
            renderSettingsRows();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_STORAGE_TREE) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri treeUri = data.getData();
        int takeFlags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            getContentResolver().takePersistableUriPermission(treeUri, takeFlags);
        } catch (SecurityException e) {
            Log.d("MySnapBridge", "takePersistableUriPermission: " + e);
        }
        pendingStoragePath = null;
        SaveLocationStore.Location location = SaveLocationStore.treeLocation(treeUri);
        applyStorageLocation(location);
    }

    private void onStorageAction(String action) {
        if (currentSaveLocation == null || defaultSaveLocation == null) {
            if (saveStore != null) {
                currentSaveLocation = saveStore.getCurrent();
                defaultSaveLocation = saveStore.getDefault();
            }
        }
        if ("storage_current".equals(action)) {
            showStoragePathDialog();
        } else if ("storage_pick".equals(action)) {
            startStorageTreePicker();
        } else if ("storage_set_default".equals(action)) {
            defaultSaveLocation = currentSaveLocation;
            if (saveStore != null) saveStore.setDefault(defaultSaveLocation);
            refreshStorageUi();
            Toast.makeText(this, "Каталог по умолчанию: " + defaultSaveLocation.display,
                    Toast.LENGTH_LONG).show();
        } else if ("storage_use_default".equals(action)) {
            currentSaveLocation = defaultSaveLocation;
            if (saveStore != null) saveStore.setCurrent(currentSaveLocation);
            refreshStorageUi();
            Toast.makeText(this, "Каталог сохранения: " + currentSaveLocation.display,
                    Toast.LENGTH_LONG).show();
        } else if ("storage_permission".equals(action)) {
            requestStoragePermission();
        } else if ("storage_format_card".equals(action)) {
            confirmFormatCard();
        }
    }

    private String storageActionSubtitle(String action) {
        if (currentSaveLocation == null) return "";
        if ("storage_current".equals(action)) {
            return currentSaveLocation.display
                    + (currentSaveLocation.isTree() ? "  (через проводник)" : "");
        }
        if ("storage_pick".equals(action)) {
            return "Системный проводник: SD-карта, USB, внутренняя память";
        }
        if ("storage_set_default".equals(action)) {
            return "Текущий: " + currentSaveLocation.display;
        }
        if ("storage_use_default".equals(action)) {
            return "По умолчанию: " + (defaultSaveLocation == null
                    ? "—" : defaultSaveLocation.display);
        }
        if ("storage_permission".equals(action)) {
            return storagePermissionSummary();
        }
        if ("storage_format_card".equals(action)) {
            return "Удалить все фото и видео с карты памяти камеры";
        }
        return "";
    }

    private String storagePermissionSummary() {
        String broad;
        if (Build.VERSION.SDK_INT < 29) {
            broad = hasLegacyStoragePermission() ? "разрешено" : "не разрешено — нажмите";
        } else if (Build.VERSION.SDK_INT >= 30) {
            broad = Environment.isExternalStorageManager()
                    ? "разрешено (доступ ко всем файлам)"
                    : "не разрешено — нажмите";
        } else {
            broad = "Android 10: выберите папку через проводник";
        }
        if (currentSaveLocation != null && currentSaveLocation.isTree()) {
            return "Текущая папка через проводник (доступ есть) · " + broad;
        }
        return broad;
    }

    private boolean hasLegacyStoragePermission() {
        return hasLegacyWritePermission()
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasLegacyWritePermission() {
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean needsLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT >= 29 || currentSaveLocation == null) return false;
        if (currentSaveLocation.isTree() || currentSaveLocation.path == null) return false;
        return !isAppSpecificPath(currentSaveLocation.path);
    }

    private void requestStoragePermissions() {
        if (permissionRequestInProgress) return;
        permissionRequestInProgress = true;
        requestPermissions(new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_STORAGE);
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT < 29) {
            if (hasLegacyStoragePermission()) {
                Toast.makeText(this, "Разрешение на запись уже выдано",
                        Toast.LENGTH_SHORT).show();
            } else {
                requestStoragePermissions();
            }
        } else if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                Toast.makeText(this, "Доступ ко всем файлам уже разрешён",
                        Toast.LENGTH_SHORT).show();
            } else {
                openAllFilesAccessSettings();
            }
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Доступ к каталогу")
                    .setMessage("На Android 10 запись в произвольный файловый путь ограничена. "
                            + "Выберите папку через системный проводник (включая SD-карту).")
                    .setPositiveButton("Выбрать папку", (d, w) -> startStorageTreePicker())
                    .setNeutralButton("Стандартный каталог", (d, w) -> useStandardStorage())
                    .setNegativeButton("Отмена", null)
                    .show();
        }
    }

    private void openAllFilesAccessSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception second) {
                Toast.makeText(this, "Не удалось открыть настройки доступа: " + second,
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private void showStoragePathDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setText(currentSaveLocation.mode.equals(SaveLocationStore.MODE_PATH)
                ? currentSaveLocation.path : currentSaveLocation.display);
        input.setSelection(input.getText().length());
        input.setHint("Download/SnapBridge360 или /storage/XXXX-XXXX/Pictures");
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);
        String message = "Введите абсолютный путь или путь относительно внутренней памяти.\n"
                + "Для SD-карты и USB на Android 10+ используйте «Выбрать папку».";
        if (currentSaveLocation.isTree()) {
            message += "\nТекущий каталог выбран через проводник; ввод пути переключит на файловый путь.";
        }
        new AlertDialog.Builder(this)
                .setTitle("Каталог сохранения")
                .setMessage(message)
                .setView(input)
                .setPositiveButton("Сохранить", (dialog, which) ->
                        setStoragePath(input.getText().toString()))
                .setNeutralButton("По умолчанию", (dialog, which) -> {
                    currentSaveLocation = defaultSaveLocation;
                    if (saveStore != null) saveStore.setCurrent(currentSaveLocation);
                    refreshStorageUi();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void startStorageTreePicker() {
        pendingStoragePath = null;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_STORAGE_TREE);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть проводник: " + e,
                    Toast.LENGTH_LONG).show();
        }
    }

    private void setStoragePath(String raw) {
        String input = raw == null ? "" : raw.trim();
        if (input.isEmpty()) {
            Toast.makeText(this, "Введите путь к каталогу", Toast.LENGTH_SHORT).show();
            return;
        }
        if (input.startsWith("content://")) {
            Uri uri = Uri.parse(input);
            SaveLocationStore.Location tree = SaveLocationStore.treeLocation(uri);
            if (findPersistedTreeLocation(tree.display) != null) {
                applyStorageLocation(tree);
            } else {
                Toast.makeText(this, "Разрешение для этой папки не выдано. "
                        + "Выберите её через «Выбрать папку».", Toast.LENGTH_LONG).show();
            }
            return;
        }
        File selected;
        if (input.startsWith("/")) {
            selected = new File(input);
        } else {
            selected = new File(Environment.getExternalStorageDirectory(), input);
        }
        String path = selected.getAbsolutePath();
        SaveLocationStore.Location persistedTree = findPersistedTreeLocation(path);
        if (persistedTree != null) {
            applyStorageLocation(persistedTree);
            return;
        }
        if (isAppSpecificPath(path)) {
            if (ensureDirectory(path)) {
                applyStorageLocation(SaveLocationStore.pathLocation(path));
            } else {
                Toast.makeText(this, "Не удалось создать каталог: " + path,
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 29 && isStandardPath(path)) {
            applyStorageLocation(SaveLocationStore.pathLocation(path));
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            if (!hasLegacyWritePermission()) {
                pendingStoragePath = path;
                requestStoragePermissions();
                return;
            }
            if (ensureDirectory(path)) {
                applyStorageLocation(SaveLocationStore.pathLocation(path));
            } else {
                Toast.makeText(this, "Каталог недоступен для записи: " + path,
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
            if (ensureDirectory(path)) {
                applyStorageLocation(SaveLocationStore.pathLocation(path));
            } else {
                Toast.makeText(this, "Каталог недоступен для записи: " + path,
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        pendingStoragePath = path;
        if (Build.VERSION.SDK_INT >= 30) {
            new AlertDialog.Builder(this)
                    .setTitle("Доступ к каталогу")
                    .setMessage("Для произвольного пути на Android 11+ нужно разрешение "
                            + "«Доступ ко всем файлам» или выбор папки через проводник.")
                    .setPositiveButton("Разрешить", (d, w) -> openAllFilesAccessSettings())
                    .setNeutralButton("Выбрать папку", (d, w) -> startStorageTreePicker())
                    .setNegativeButton("Отмена", (d, w) -> pendingStoragePath = null)
                    .show();
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Доступ к каталогу")
                    .setMessage("На Android 10 запись в произвольный файловый путь ограничена. "
                            + "Выберите папку через проводник.")
                    .setPositiveButton("Выбрать папку", (d, w) -> startStorageTreePicker())
                    .setNeutralButton("Стандартный каталог", (d, w) -> useStandardStorage())
                    .setNegativeButton("Отмена", (d, w) -> pendingStoragePath = null)
                    .show();
        }
    }

    private void useStandardStorage() {
        pendingStoragePath = null;
        applyStorageLocation(saveStore.standardLocation());
    }

    private SaveLocationStore.Location findPersistedTreeLocation(String path) {
        if (path == null) return null;
        try {
            for (UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
                if (!permission.isWritePermission()) continue;
                SaveLocationStore.Location location =
                        SaveLocationStore.treeLocation(permission.getUri());
                if (path.equals(location.display)) return location;
            }
        } catch (Exception e) {
            Log.d("MySnapBridge", "persisted tree lookup: " + e);
        }
        return null;
    }

    private boolean ensureDirectory(String path) {
        try {
            File dir = new File(path);
            if (dir.isDirectory()) return dir.canWrite();
            return dir.mkdirs() && dir.isDirectory();
        } catch (Exception e) {
            Log.d("MySnapBridge", "ensure directory " + path + ": " + e);
            return false;
        }
    }

    private boolean canUseDirectPath(String path) {
        if (path == null) return false;
        if (isAppSpecificPath(path)) return true;
        if (Build.VERSION.SDK_INT < 29) return hasLegacyWritePermission();
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return false;
    }

    private boolean isStandardPath(String path) {
        if (path == null) return false;
        try {
            return new File(path).getAbsolutePath().equals(
                    new File(SaveLocationStore.standardPath()).getAbsolutePath());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isAppSpecificPath(String path) {
        if (path == null) return false;
        try {
            String abs = new File(path).getAbsolutePath();
            File[] roots = new File[]{
                    getFilesDir(),
                    getExternalFilesDir(null),
                    getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            };
            for (File root : roots) {
                if (root == null) continue;
                String rootPath = root.getAbsolutePath();
                if (abs.equals(rootPath) || abs.startsWith(rootPath + File.separator)) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.d("MySnapBridge", "app-specific path check: " + e);
        }
        return false;
    }

    private void applyStorageLocation(SaveLocationStore.Location location) {
        if (location == null) return;
        currentSaveLocation = location;
        if (saveStore != null) saveStore.setCurrent(location);
        refreshStorageUi();
        Toast.makeText(this, "Каталог сохранения: " + location.display,
                Toast.LENGTH_LONG).show();
    }

    private void refreshStorageUi() {
        updateStorageHint();
        if (settingsLoaded && !filesMode && !captureActive && adapter != null) {
            renderSettingsRows();
        }
    }

    private void updateStorageHint() {
        if (hintView == null || currentSaveLocation == null) return;
        String message = "Файлы сохраняются в: " + currentSaveLocation.display;
        if (currentSaveLocation.isTree()) {
            message += "  (через проводник)";
        } else if (Build.VERSION.SDK_INT < 29 && needsLegacyStoragePermission()
                && !hasLegacyWritePermission()) {
            message += "  — нужно разрешение на запись";
        } else if (Build.VERSION.SDK_INT >= 30 && currentSaveLocation.mode.equals(
                SaveLocationStore.MODE_PATH) && !isStandardPath(currentSaveLocation.path)
                && !isAppSpecificPath(currentSaveLocation.path)
                && !Environment.isExternalStorageManager()) {
            message += "  — нужно разрешение или выбор папки";
        }
        hintView.setText(message);
    }

    private void confirmFormatCard() {
        if (!connected || session == null) {
            statusView.setText("PTP не подключён");
            return;
        }
        if (formattingCard) {
            statusView.setText("Форматирование уже выполняется");
            return;
        }
        boolean downloading;
        synchronized (downloadLock) {
            downloading = downloadWorkerRunning || !downloadQueue.isEmpty();
        }
        if (downloading || !permissionPendingQueue.isEmpty()) {
            statusView.setText("Сначала дождитесь окончания скачивания файлов");
            Toast.makeText(this, "Есть активная очередь скачивания. "
                    + "Дождитесь её завершения перед форматированием.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Форматировать карту памяти?")
                .setMessage("Все фотографии и видео на карте памяти камеры будут "
                        + "безвозвратно удалены.\n\n"
                        + "Сначала сохраните нужные файлы на телефон во вкладке «Файлы». "
                        + "Остановите запись видео на камере или пульте.\n\n"
                        + "Форматирование нельзя отменить. Продолжить?")
                .setPositiveButton("Форматировать", (dialog, which) -> formatCameraCard())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void formatCameraCard() {
        if (!connected || session == null) {
            statusView.setText("PTP не подключён");
            return;
        }
        if (formattingCard) return;
        formattingCard = true;
        statusView.setText("Форматирование карты памяти камеры...");
        executor.execute(() -> {
            Throwable failure = null;
            try {
                session.formatCard();
            } catch (Throwable t) {
                failure = t;
            }
            final Throwable error = failure;
            main.post(() -> {
                formattingCard = false;
                if (error == null) {
                    files.clear();
                    filesLoaded = false;
                    downloadStates.clear();
                    synchronized (downloadLock) {
                        downloadQueue.clear();
                    }
                    permissionPendingQueue.clear();
                    statusView.setText("Карта памяти камеры отформатирована");
                    new AlertDialog.Builder(this)
                            .setTitle("Карта памяти отформатирована")
                            .setMessage("Все фотографии и видео на карте камеры удалены. "
                                    + "Теперь можно снимать новые.")
                            .setPositiveButton("OK", null)
                            .show();
                } else {
                    String friendly = ptpErrorText(error);
                    statusView.setText("Ошибка форматирования: " + friendly);
                    new AlertDialog.Builder(this)
                            .setTitle("Форматирование не выполнено")
                            .setMessage(friendly + "\n\n" + String.valueOf(error))
                            .setPositiveButton("OK", null)
                            .show();
                }
            });
        });
    }

    private static String ptpErrorText(Throwable error) {
        String raw = String.valueOf(error);
        if (raw.contains("0x200C")) {
            return "Карта памяти камеры заполнена (StoreFull, 0x200C)";
        }
        if (raw.contains("0x200D")) {
            return "Запись на карту защищена (ObjectWriteProtected, 0x200D)";
        }
        if (raw.contains("0x2019")) {
            return "Камера занята (DeviceBusy, 0x2019) — проверьте запись";
        }
        if (raw.contains("0x200A") || raw.contains("0x2013")) {
            return "Карта памяти недоступна (StoreNotAvailable)";
        }
        if (raw.contains("0x2003")) {
            return "PTP-сессия закрыта (SessionNotOpen)";
        }
        return raw;
    }

    // ------------------------------------------------------------------ settings

    private static final int GROUP_SHOOT = 0;
    private static final int GROUP_DATE = 1;
    private static final int GROUP_COMMENT = 2;
    private static final int GROUP_NETWORK = 3;
    private static final int GROUP_OTHER = 4;
    private static final String[] GROUP_TITLES = {
            "── Параметры съёмки ──",
            "── Дата и время ──",
            "── Комментарии и копирайт ──",
            "── Wi-Fi и сетевые настройки ──",
            "── Прочие PTP-свойства ──"
    };
    private static final int[] EXTRA_PROPERTY_IDS = {
            20481, 20485, 20494, 20495, 20496, 20497, 20499, 20511,
            53341, 53408, 53418, 53504, 53666, 53668, 53745,
            54019, 54020, 54036, 54049, 54050, 54051, 54052, 54053, 54054,
            54055, 54056, 54057, 54064, 54072, 54073, 54080, 54081, 54082,
            54083, 54085, 54088, 54089, 54279, 57170, 57171, 57172, 57187, 57188
    };

    private void buildSettingSpecs() {
        settingSpecs.clear();
        settingSpecs.add(new SettingSpec(0, "── Сохранение файлов ──",
                0, false, false, null, null));
        settingSpecs.add(new SettingSpec(0, "Каталог сохранения", "storage_current"));
        settingSpecs.add(new SettingSpec(0, "Выбрать папку (проводник)", "storage_pick"));
        settingSpecs.add(new SettingSpec(0, "Сделать текущий каталог по умолчанию", "storage_set_default"));
        settingSpecs.add(new SettingSpec(0, "Использовать каталог по умолчанию", "storage_use_default"));
        settingSpecs.add(new SettingSpec(0, "Разрешение на запись (SD и внешние носители)", "storage_permission"));
        settingSpecs.add(new SettingSpec(0, "── Карта памяти камеры ──",
                0, false, false, null, null));
        settingSpecs.add(new SettingSpec(0, "Форматировать карту памяти", "storage_format_card"));
        settingSpecs.add(new SettingSpec(0, "Подключить пульт", 0, true, false,
                null, null));
        settingSpecs.add(new SettingSpec(54084, "Выбрать подключение", 2, false, true,
                new long[]{0, 1},
                new String[]{"Камера и смарт-устр.", "Камера и ДУ"}));
        settingSpecs.add(new SettingSpec(54094, "Удаленная кнопка \"Fn\"", 2, false, false,
                new long[]{0, 1},
                new String[]{"Добав. тег выделения", "Добав. замедл. съемку"}));
        settingSpecs.add(new SettingSpec(54048, "Настройка звука", 2, false, false,
                new long[]{3, 2, 1, 0},
                new String[]{"Громко", "Нормально", "Тихо", "Выкл."}));
        settingSpecs.add(new SettingSpec(54065, "Авто выкл.", 4, false, false,
                new long[]{20, 50, 300, 600, 3000},
                new String[]{"2 секунды", "5 секунд", "30 секунд", "1 минута", "5 минут"}));
        settingSpecs.add(new SettingSpec(54041, "Перевернуть по вертикали", 2, false, false,
                new long[]{1, 0},
                new String[]{"Да", "Нет"}));
        settingSpecs.add(new SettingSpec(54066, "Яркость светодиода", 2, false, false,
                new long[]{30, 20, 10, 0},
                new String[]{"Высокая", "Средний", "Низкая", "Выкл."}));
        settingSpecs.add(new SettingSpec(54067, "Зарядка от ПК", 2, false, false,
                new long[]{1, 0},
                new String[]{"Авто", "Выкл."}));
        settingSpecs.add(new SettingSpec(54095, "Язык/Language", 2, false, false,
                new long[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10},
                new String[]{"日本語", "English", "Deutsch", "Français", "Español",
                        "简体中文", "繁體中文", "Nederlands", "Italiano", "한글", "Русский"}));
        settingSpecs.add(new SettingSpec(54068, "Данные о местополож.", 2, false, false,
                new long[]{0, 1}, new String[]{"Нет", "Да"}));
        settingSpecs.add(new SettingSpec(54090, "Просмотр снимка", 2, false, false,
                new long[]{0, 1}, new String[]{"Нет", "Да"}));
        settingSpecs.add(new SettingSpec(54092, "Информация о фото", 2, false, false,
                new long[]{0, 1, 2, 3},
                new String[]{"Скрыть", "Авто", "Показать", "Кадр видео+авто"}));
        settingSpecs.add(new SettingSpec(57189, "Управление", 2, false, false,
                new long[]{0, 1},
                new String[]{"Выключить", "Включить"}));
        settingSpecs.add(new SettingSpec(57190, "Автоматическое выключение экрана", 4, false, false,
                new long[]{0, 100, 300, 600, 3000},
                new String[]{"Выкл.", "10 секунд", "30 секунд", "1 минута", "5 минут"}));
        settingSpecs.add(new SettingSpec(54069, "Фотографии", 2, false, false,
                new long[]{0, 1}, new String[]{"Нет", "Да"}));
        settingSpecs.add(new SettingSpec(54096, "Парам. автоотпр. сним.", 2, false, false,
                new long[]{0, 1, 2, 3},
                new String[]{"Нет", "Покадровый", "Непрерывный", "Все"}));
        settingSpecs.add(new SettingSpec(54086, "Сетевое подключение", 2, false, false,
                new long[]{0, 1},
                new String[]{"Выключить", "Включить"}));
        settingSpecs.add(new SettingSpec(54087, "Отсылать при выкл.", 2, false, false,
                new long[]{0, 1}, new String[]{"Нет", "Да"}));
    }

    private void syncDynamicSettingSpecs() {
        dynamicSettingSpecs.clear();
        propertyDescriptors.clear();
        Set<Integer> existing = new HashSet<>();
        for (SettingSpec spec : settingSpecs) {
            if (spec.property > 0) existing.add(spec.property);
        }
        LinkedHashSet<Integer> ids = new LinkedHashSet<>();
        if (session != null) {
            ids.addAll(session.getSupportedProperties());
        }
        for (int id : EXTRA_PROPERTY_IDS) {
            ids.add(id);
        }
        List<List<SettingSpec>> groups = new ArrayList<>();
        for (int i = 0; i < GROUP_TITLES.length; i++) {
            groups.add(new ArrayList<>());
        }
        for (int id : ids) {
            if (id <= 0 || existing.contains(id)) continue;
            SettingSpec spec = new SettingSpec(id, propertyTitle(id), 0,
                    false, false, null, null, true);
            groups.get(propertyGroup(id)).add(spec);
        }
        for (int group = 0; group < groups.size(); group++) {
            List<SettingSpec> list = groups.get(group);
            if (list.isEmpty()) continue;
            dynamicSettingSpecs.add(new SettingSpec(0, GROUP_TITLES[group],
                    0, false, false, null, null, false));
            dynamicSettingSpecs.addAll(list);
        }
    }

    private static int propertyGroup(int property) {
        switch (property) {
            case 20481:
            case 20485:
            case 20494:
            case 20495:
            case 20496:
            case 20499:
            case 53341:
            case 53408:
            case 53418:
            case 53504:
            case 53666:
            case 53668:
            case 53745:
            case 54019:
            case 54020:
            case 54036:
            case 54049:
            case 54050:
            case 54051:
            case 54052:
            case 54053:
            case 54054:
            case 54055:
            case 54056:
            case 54085:
            case 54088:
            case 54089:
                return GROUP_SHOOT;
            case 20497:
            case 54057:
            case 54064:
                return GROUP_DATE;
            case 20511:
            case 57170:
            case 57171:
            case 57172:
            case 57188:
                return GROUP_COMMENT;
            case 54072:
            case 54073:
            case 54080:
            case 54081:
            case 54082:
            case 54083:
            case 57187:
                return GROUP_NETWORK;
            default:
                return GROUP_OTHER;
        }
    }

    private static String propertyTitle(int property) {
        switch (property) {
            case 20485:
                return "Баланс белого";
            case 20496:
                return "Поправка экспозиции";
            case 20497:
                return "Дата и время";
            case 20499:
                return "Режим фотосъемки";
            case 20511:
                return "Владелец авторских прав";
            case 53408:
                return "Параметры видео";
            case 53418:
                return "Подавл. шумов от ветра";
            case 54020:
                return "Режим видео";
            case 54036:
                return "Электронный VR";
            case 54049:
                return "Сюжетный режим";
            case 54050:
                return "Скорость замедл. видео";
            case 54051:
                return "Длительность цикличной съемки";
            case 54052:
                return "Интервал цейтраферной съемки";
            case 54053:
                return "NTSC/PAL";
            case 54054:
                return "Размер изображения";
            case 54055:
                return "Активный D-Lighting";
            case 54056:
                return "Параметры цвета";
            case 54057:
                return "Синхрон. со смарт-устр.";
            case 54064:
                return "Формат даты";
            case 54072:
                return "SSID Wi-Fi";
            case 54073:
                return "Защита Wi-Fi";
            case 54080:
                return "Пароль Wi-Fi";
            case 54081:
                return "Канал Wi-Fi";
            case 54082:
                return "DHCP-сервер";
            case 54083:
                return "Маска подсети";
            case 54085:
                return "Автоспуск";
            case 54088:
                return "Длительность видео+фото";
            case 54089:
                return "Блокировка только АЭ";
            case 57170:
                return "Копирайт";
            case 57171:
                return "Добавлять комментарий";
            case 57172:
                return "Комментарий";
            case 57187:
                return "Меню парам. сети";
            case 57188:
                return "Фотограф (копирайт)";
            default:
                return String.format(Locale.US, "PTP 0x%04X", property);
        }
    }

    private static String propertyValueLabel(int property, long value) {
        switch (property) {
            case 53408:
                return labelFrom(value,
                        new long[]{10, 20, 30, 40, 50, 60, 70, 80, 90, 100},
                        new String[]{
                                "320/240p (NTSC) / 320/200p (PAL)",
                                "640/120p (NTSC) / 640/100p (PAL)",
                                "HS 720/8×",
                                "960/30p (NTSC) / 960/25p (PAL)",
                                "HS 1080/4×",
                                "1080/60p (NTSC) / 1080/50p (PAL)",
                                "1080/30p (NTSC) / 1080/25p (PAL)",
                                "1920/24p", "2160/24p",
                                "2160/30p (NTSC) / 2160/25p (PAL)"});
            case 54054:
                return labelFrom(value, new long[]{10, 20},
                        new String[]{"3872×1936", "7744×3872"});
            case 54020:
                return labelFrom(value, new long[]{0, 1, 2, 3, 4, 5},
                        new String[]{"Стандартное видео", "Интервал. видеоролик",
                                "Цикличная съемка", "Цейтраферная видеосъемка",
                                "Добавить замедление", "Видео + фото"});
            case 54053:
                return labelFrom(value, new long[]{0, 1}, new String[]{"NTSC", "PAL"});
            case 54036:
            case 53418:
            case 54049:
            case 54055:
            case 54057:
            case 54089:
            case 57170:
            case 57171:
                return labelFrom(value, new long[]{0, 1}, new String[]{"Нет", "Да"});
            case 20499:
                return labelFrom(value, new long[]{1, 2},
                        new String[]{"Покадровый", "Непрерывный"});
            case 54085:
                return labelFrom(value, new long[]{0, 1, 2},
                        new String[]{"Выкл.", "2 секунды", "10 секунд"});
            case 20485:
                return labelFrom(value, new long[]{2, 4, 5, 6, 4097},
                        new String[]{"Авто", "Дневной свет", "Лампа дн. света",
                                "Лампа накаливания", "Облачно"});
            case 54056:
                return labelFrom(value, new long[]{0, 1, 2},
                        new String[]{"Стандарт", "Ярко", "Монохромно"});
            case 20496:
                return labelFrom(value,
                        new long[]{2000, 1666, 1333, 1000, 666, 333, 0, -333, -666, -1000, -1333, -1666, -2000},
                        new String[]{"＋2.0", "＋1.7", "＋1.3", "＋1.0", "＋0.7", "＋0.3",
                                "0.0", "−0.3", "−0.7", "−1.0", "−1.3", "−1.7", "−2.0"});
            case 54064:
                return labelFrom(value, new long[]{0, 1, 2},
                        new String[]{"Г/М/Д", "М/Д/Г", "Д/М/Г"});
            case 54073:
                return labelFrom(value, new long[]{0, 1},
                        new String[]{"Открыто", "WPA2-PSK-AES"});
            case 54050:
                return labelFrom(value, new long[]{20, 40, 60, 100, 150},
                        new String[]{"2×", "4×", "6×", "10×", "15×"});
            case 54051:
                return labelFrom(value, new long[]{50, 100, 300, 600},
                        new String[]{"5 минут", "10 минут", "30 минут", "60 минут"});
            case 54052:
                return labelFrom(value, new long[]{20, 50, 100, 300, -1},
                        new String[]{"2 секунды", "5 секунд", "10 секунд",
                                "30 секунд", "Ночное небо"});
            case 54088:
                return labelFrom(value, new long[]{50, 100, 300, 600},
                        new String[]{"5 секунд", "10 секунд", "30 секунд", "60 секунд"});
            default:
                return String.valueOf(value);
        }
    }

    private static String labelFrom(long value, long[] values, String[] labels) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == value) return labels[i];
        }
        return String.valueOf(value);
    }

    private static String decodePtpString(byte[] bytes) {
        if (bytes == null) return "";
        String text = new String(bytes, StandardCharsets.UTF_16LE);
        int nul = text.indexOf('\0');
        if (nul >= 0) text = text.substring(0, nul);
        return text;
    }

    private String describeDescriptor(int property, PtpClient.DeviceProperty descriptor) {
        if (descriptor == null) return "—";
        try {
            if (property == 54080) {
                String secret = decodePtpString(descriptor.currentValue);
                return secret.isEmpty() ? "—" : "••••••••";
            }
            if (descriptor.dataType == 0xFFFF || property == 20497) {
                String value = decodePtpString(descriptor.currentValue);
                return value.isEmpty() ? "—" : value;
            }
            long value = PtpClient.decodeValue(descriptor.currentValue, descriptor.dataType);
            return propertyValueLabel(property, value);
        } catch (Throwable t) {
            return "—";
        }
    }

    private void loadSettings() {
        if (!connected || loadingSettings) return;
        syncDynamicSettingSpecs();
        loadingSettings = true;
        statusView.setText("Чтение настроек...");
        executor.execute(() -> {
            List<SettingSpec> specs = new ArrayList<>(settingSpecs);
            specs.addAll(dynamicSettingSpecs);
            for (SettingSpec spec : specs) {
                if (spec.property <= 0) continue;
                int type = spec.fallbackType;
                PtpClient.DeviceProperty descriptor = null;
                try {
                    descriptor = session.getDeviceProperty(spec.property);
                    propertyDescriptors.put(spec.property, descriptor);
                    type = descriptor.dataType;
                } catch (Throwable descriptorError) {
                    Log.d("MySnapBridge", "descriptor " + spec.property + ": " + descriptorError);
                }
                if (spec.dynamic) {
                    if (descriptor == null) {
                        settingValues.put(spec.property, "—");
                        unsupportedSettings.add(spec.property);
                        continue;
                    }
                    settingTypes.put(spec.property, type);
                    settingValues.put(spec.property, describeDescriptor(spec.property, descriptor));
                    unsupportedSettings.remove(spec.property);
                    continue;
                }
                try {
                    byte[] raw = session.getPropertyValue(spec.property);
                    long value = PtpClient.decodeValue(raw, type);
                    settingTypes.put(spec.property, type);
                    unsupportedSettings.remove(spec.property);
                    settingValues.put(spec.property, labelFor(spec, value));
                } catch (Throwable valueError) {
                    Log.d("MySnapBridge", "value " + spec.property + ": " + valueError);
                    settingValues.put(spec.property, "—");
                    unsupportedSettings.add(spec.property);
                }
            }
            main.post(() -> {
                loadingSettings = false;
                settingsLoaded = true;
                if (!filesMode && !captureActive) {
                    renderSettingsRows();
                }
                statusView.setText("Настройки прочитаны");
            });
        });
    }

    private static String labelFor(SettingSpec spec, long value) {
        if (spec.values != null) {
            for (int i = 0; i < spec.values.length; i++) {
                if (spec.values[i] == value) return spec.labels[i];
            }
        }
        return String.valueOf(value);
    }

    private void renderSettingsRows() {
        rows.clear();
        List<SettingSpec> specs = new ArrayList<>(settingSpecs);
        specs.addAll(dynamicSettingSpecs);
        for (SettingSpec spec : specs) {
            if (spec.property > 0 && unsupportedSettings.contains(spec.property)) {
                continue;
            }
            Row row = new Row();
            row.title = spec.title;
            if (spec.registerRemote) {
                row.subtitle = "Удерживайте кнопку питания пульта 3 секунды";
            } else if (spec.action != null) {
                row.subtitle = storageActionSubtitle(spec.action);
            } else if (spec.property <= 0) {
                row.subtitle = "";
            } else {
                row.subtitle = settingValues.get(spec.property);
                if (row.subtitle == null) row.subtitle = "—";
            }
            row.payload = spec;
            rows.add(row);
        }
        adapter.notifyDataSetChanged();
    }

    private void renderMode() {
        updateSelectionUi();
        if (captureActive) {
            updateCaptureUi();
            return;
        }
        if (filesMode) {
            if (filesLoaded) {
                renderFilesRows();
            } else {
                rows.clear();
                adapter.notifyDataSetChanged();
                if (connected && !loadingFiles) loadFiles();
            }
        } else {
            if (settingsLoaded) {
                renderSettingsRows();
            } else {
                rows.clear();
                adapter.notifyDataSetChanged();
                if (connected && !loadingSettings) loadSettings();
            }
        }
    }

    private void onSettingClicked(SettingSpec spec) {
        if (spec.action != null) {
            onStorageAction(spec.action);
            return;
        }
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        if (spec.registerRemote) {
            confirmRemotePairing();
            return;
        }
        if (spec.property <= 0) return;
        if (spec.dynamic) {
            showDynamicPropertyEditor(spec);
            return;
        }
        if (spec.values == null || spec.labels == null) return;
        new AlertDialog.Builder(this)
                .setTitle(spec.title)
                .setItems(spec.labels, (dialog, which) -> {
                    long value = spec.values[which];
                    if (spec.remoteConnection && value == 1) {
                        new AlertDialog.Builder(this)
                                .setTitle("Подключение к пульту ДУ")
                                .setMessage("Вы сможете управлять камерой с пульта, но не с интеллектуального устройства. Продолжить?\n\n"
                                        + "Чтобы восстановить управление камерой с интеллектуального устройства, нажмите и удерживайте кнопку Fn на пульте дистанционного управления.")
                                .setPositiveButton("OK", (d, w) -> applySetting(spec, value))
                                .setNegativeButton("Отмена", null)
                                .show();
                    } else {
                        applySetting(spec, value);
                    }
                })
                .show();
    }

    private void applySetting(SettingSpec spec, long value) {
        statusView.setText("Сохранение " + spec.title + "...");
        executor.execute(() -> {
            try {
                int type = settingTypes.containsKey(spec.property) ? settingTypes.get(spec.property) : spec.fallbackType;
                session.setPropertyValue(spec.property, PtpClient.encodeValue(value, type));
                byte[] raw = session.getPropertyValue(spec.property);
                long current = PtpClient.decodeValue(raw, type);
                final String label = labelFor(spec, current);
                main.post(() -> {
                    settingValues.put(spec.property, label);
                    renderSettingsRows();
                    statusView.setText(spec.title + ": " + label);
                });
            } catch (Throwable t) {
                main.post(() -> statusView.setText("Ошибка: " + t));
            }
        });
    }

    private void showDynamicPropertyEditor(SettingSpec spec) {
        PtpClient.DeviceProperty descriptor = propertyDescriptors.get(spec.property);
        if (descriptor == null) {
            statusView.setText("Нет описания свойства " + spec.title);
            return;
        }
        if (descriptor.getSet == 0) {
            new AlertDialog.Builder(this)
                    .setTitle(spec.title)
                    .setMessage("Только чтение\nТекущее значение: " + describeDescriptor(spec.property, descriptor))
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        if (spec.property == 20497) {
            showDateEditor(spec, descriptor);
            return;
        }
        if (descriptor.formFlag == 2 && descriptor.enumValues != null
                && !descriptor.enumValues.isEmpty()) {
            showEnumEditor(spec, descriptor);
        } else if (descriptor.dataType == 0xFFFF) {
            boolean masked = spec.property == 54080;
            showStringEditor(spec, descriptor,
                    masked ? "Новый пароль Wi-Fi" : "Введите строку (до 254 символов)", masked);
        } else {
            showNumberEditor(spec, descriptor);
        }
    }

    private void showEnumEditor(SettingSpec spec, PtpClient.DeviceProperty descriptor) {
        final int count = descriptor.enumValues.size();
        final String[] labels = new String[count];
        final long[] values = new long[count];
        for (int i = 0; i < count; i++) {
            byte[] raw = descriptor.enumValues.get(i);
            try {
                if (descriptor.dataType == 0xFFFF) {
                    labels[i] = decodePtpString(raw);
                } else {
                    values[i] = PtpClient.decodeValue(raw, descriptor.dataType);
                    labels[i] = propertyValueLabel(spec.property, values[i]);
                }
            } catch (Throwable t) {
                labels[i] = "?";
            }
            if (labels[i] == null || labels[i].isEmpty()) labels[i] = String.valueOf(values[i]);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(spec.title)
                .setItems(labels, (dialog, which) -> {
                    if (descriptor.dataType == 0xFFFF) {
                        writeDynamicProperty(spec, PtpClient.encodeStringValue(labels[which]));
                    } else {
                        writeDynamicProperty(spec, PtpClient.encodeValue(values[which], descriptor.dataType));
                    }
                })
                .setNegativeButton("Отмена", null);
        if (propertyGroup(spec.property) == GROUP_NETWORK) {
            builder.setMessage("Изменение сетевого параметра может разорвать текущее подключение к камере.");
        }
        builder.show();
    }

    private void showStringEditor(SettingSpec spec, PtpClient.DeviceProperty descriptor,
                                  String hint, boolean password) {
        String current = decodePtpString(descriptor.currentValue);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(current);
        input.setHint(hint);
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(spec.title)
                .setView(input)
                .setPositiveButton("Сохранить", (dialog, which) ->
                        writeDynamicProperty(spec, PtpClient.encodeStringValue(input.getText().toString())))
                .setNegativeButton("Отмена", null);
        if (propertyGroup(spec.property) == GROUP_NETWORK) {
            builder.setMessage("Изменение сетевого параметра может разорвать текущее подключение к камере.");
        }
        builder.show();
    }

    private void showNumberEditor(SettingSpec spec, PtpClient.DeviceProperty descriptor) {
        long current = 0;
        Long min = null;
        Long max = null;
        Long step = null;
        try {
            current = PtpClient.decodeValue(descriptor.currentValue, descriptor.dataType);
            if (descriptor.rangeMin != null) {
                min = PtpClient.decodeValue(descriptor.rangeMin, descriptor.dataType);
            }
            if (descriptor.rangeMax != null) {
                max = PtpClient.decodeValue(descriptor.rangeMax, descriptor.dataType);
            }
            if (descriptor.rangeStep != null) {
                step = PtpClient.decodeValue(descriptor.rangeStep, descriptor.dataType);
            }
        } catch (Throwable ignored) {
        }
        String hint;
        if (min != null && max != null) {
            hint = "Введите число: от " + min + " до " + max
                    + (step != null && step != 0 ? ", шаг " + step : "");
        } else {
            hint = "Введите число (тип PTP " + descriptor.dataType + ")";
        }
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(String.valueOf(current));
        input.setHint(hint);
        int type = InputType.TYPE_CLASS_NUMBER;
        if ((min != null && min < 0) || current < 0) {
            type |= InputType.TYPE_NUMBER_FLAG_SIGNED;
        }
        input.setInputType(type);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);
        final Long minValue = min;
        final Long maxValue = max;
        final Long stepValue = step;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(spec.title)
                .setMessage("Текущее значение: " + describeDescriptor(spec.property, descriptor))
                .setView(input)
                .setPositiveButton("Сохранить", null)
                .setNegativeButton("Отмена", null);
        final AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    long value;
                    try {
                        value = Long.parseLong(input.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "Введите число", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (minValue != null && value < minValue) {
                        Toast.makeText(this, "Минимум: " + minValue, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (maxValue != null && value > maxValue) {
                        Toast.makeText(this, "Максимум: " + maxValue, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (stepValue != null && stepValue > 0 && minValue != null
                            && (value - minValue) % stepValue != 0) {
                        Toast.makeText(this, "Шаг изменения: " + stepValue, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    dialog.dismiss();
                    writeDynamicProperty(spec, PtpClient.encodeValue(value, descriptor.dataType));
                }));
        dialog.show();
    }

    private void showDateEditor(SettingSpec spec, PtpClient.DeviceProperty descriptor) {
        String current = decodePtpString(descriptor.currentValue);
        new AlertDialog.Builder(this)
                .setTitle(spec.title)
                .setMessage("Текущее значение: " + current
                        + "\n\nУстановить время с телефона или ввести вручную?\n"
                        + "Ручной формат: YYYYMMDDTHHMMSS")
                .setPositiveButton("С телефона", (dialog, which) -> {
                    String now = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US)
                            .format(new Date());
                    writeDynamicProperty(spec, PtpClient.encodeStringValue(now));
                })
                .setNeutralButton("Вручную", (dialog, which) ->
                        showStringEditor(spec, descriptor, "Формат: YYYYMMDDTHHMMSS", false))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void writeDynamicProperty(SettingSpec spec, byte[] value) {
        statusView.setText("Сохранение " + spec.title + "...");
        executor.execute(() -> {
            try {
                session.setPropertyValue(spec.property, value);
                PtpClient.DeviceProperty updated = null;
                try {
                    updated = session.getDeviceProperty(spec.property);
                    propertyDescriptors.put(spec.property, updated);
                } catch (Throwable t) {
                    Log.d("MySnapBridge", "descriptor after save " + spec.property + ": " + t);
                }
                String label = describeDescriptor(spec.property, updated);
                final String shown = label;
                main.post(() -> {
                    if (shown != null && !"—".equals(shown)) {
                        settingValues.put(spec.property, shown);
                    }
                    unsupportedSettings.remove(spec.property);
                    if (!filesMode && !captureActive) {
                        renderSettingsRows();
                    }
                    statusView.setText("Сохранено: " + spec.title
                            + (shown == null ? "" : " = " + shown));
                });
            } catch (Throwable t) {
                main.post(() -> statusView.setText("Ошибка сохранения " + spec.title + ": " + t));
            }
        });
    }

    private void confirmRemotePairing() {
        new AlertDialog.Builder(this)
                .setTitle("Подключить пульт")
                .setMessage("Подключить камеру к пульту? Вы сможете управлять камерой с пульта дистанционного управления, но не с интеллектуального устройства.\n"
                        + "Восстановление работы интеллектуального устройства: нажмите и удерживайте кнопку Fn на пульте дистанционного управления.")
                .setPositiveButton("OK", (dialog, which) -> registerRemote())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void registerRemote() {
        statusView.setText("Подключение к пульту ДУ...");
        executor.execute(() -> {
            try {
                session.registerRemote();
                main.post(() -> {
                    statusView.setText("Подключение к пульту ДУ");
                    new AlertDialog.Builder(this)
                            .setTitle("Подключение к пульту ДУ")
                            .setMessage("Удерживайте кнопку питания на пульте управления в течение 3 секунд.\n\n"
                                    + "Если пульт не подключается, сначала выберите «Камера и ДУ» в пункте «Выбрать подключение».")
                            .setPositiveButton("OK", null)
                            .show();
                });
            } catch (Throwable t) {
                main.post(() -> statusView.setText("Ошибка подключения пульта: " + t));
            }
        });
    }

    // ------------------------------------------------------------------ capture

    private void initLivePreviewView() {
        WebSettings settings = livePreview.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        livePreview.setBackgroundColor(0xFF000000);
        livePreview.setVerticalScrollBarEnabled(false);
        livePreview.setHorizontalScrollBarEnabled(false);
        livePreview.setOverScrollMode(View.OVER_SCROLL_NEVER);
        livePreview.setLongClickable(false);
        livePreview.setOnLongClickListener(v -> true);
        livePreview.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                Log.d("MySnapBridge", "Pannellum live: " + consoleMessage.message());
                return true;
            }
        });
        livePreview.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                livePanoPageReady = true;
                Log.d("MySnapBridge", "Pannellum live page ready");
            }
        });
        livePanoPageReady = false;
        livePreview.loadUrl("file:///android_asset/pannellum/live_preview.html");
    }

    private void sendLiveFrame(byte[] jpeg, long generation) {
        if (jpeg == null || jpeg.length == 0) return;
        final String dataUrl = "data:image/jpeg;base64,"
                + Base64.encodeToString(jpeg, Base64.NO_WRAP);
        main.post(() -> {
            if (livePreview == null || !livePanoPageReady) return;
            if (!captureActive || !previewActive || generation != previewGeneration) return;
            livePreview.evaluateJavascript(
                    "window.setLiveFrame('" + dataUrl + "');", null);
        });
    }

    private void setLivePreviewActive(boolean active) {
        main.post(() -> {
            if (livePreview == null || !livePanoPageReady) return;
            livePreview.evaluateJavascript(
                    "window.setLiveActive(" + (active ? "true" : "false") + ");", null);
        });
    }

    private void enterCaptureMode() {
        if (captureActive) return;
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        final long generation = ++captureGeneration;
        captureActive = true;
        previewActive = false;
        previewBusy = true;
        captureBusy = false;
        recording = false;
        recordingStartedAt = 0;
        setLivePreviewActive(false);
        updateCaptureUi();
        statusView.setText("Съёмка: подготовка камеры...");
        hintView.setText("Предпросмотр и удалённая съёмка по PTP");
        executor.execute(() -> {
            if (!isCaptureGenerationActive(generation)) return;
            try {
                session.setHostMode(1);
            } catch (Throwable t) {
                Log.d("MySnapBridge", "ChangeCameraMode(1): " + t);
                main.post(() -> {
                    if (isCaptureGenerationActive(generation)) {
                        hintView.setText("Режим съёмки не подтверждён: " + t);
                    }
                });
            }
            if (!isCaptureGenerationActive(generation)) return;
            try {
                session.startLiveView();
            } catch (Throwable t) {
                main.post(() -> {
                    if (!isCaptureGenerationActive(generation)) return;
                    previewBusy = false;
                    previewActive = false;
                    updateCaptureUi();
                    statusView.setText("Предпросмотр недоступен: " + t);
                    hintView.setText("Фото и видео можно попробовать; ошибка предпросмотра — в logcat MySnapBridge.");
                });
                return;
            }
            if (!isCaptureGenerationActive(generation)) {
                try {
                    session.stopLiveView();
                } catch (Throwable ignored) {
                }
                return;
            }
            main.post(() -> {
                if (!isCaptureGenerationActive(generation)) return;
                previewBusy = false;
                previewActive = true;
                updateCaptureUi();
                startPreviewThread();
                statusView.setText("Предпросмотр запущен");
            });
        });
    }

    private boolean isCaptureGenerationActive(long generation) {
        return captureActive && captureGeneration == generation;
    }

    private void leaveCaptureMode() {
        if (!captureActive) {
            updateCaptureUi();
            return;
        }
        final boolean stopRecording = recording || videoStarting;
        final int elapsed = recording
                ? (int) Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 100) : 0;
        captureActive = false;
        captureGeneration++;
        stopPreviewThread();
        previewBusy = false;
        captureBusy = false;
        recording = false;
        videoStarting = false;
        recordingStartedAt = 0;
        updateCaptureUi();
        executor.execute(() -> {
            if (stopRecording) {
                try {
                    session.stopMovieRecording(elapsed);
                } catch (Throwable t) {
                    Log.d("MySnapBridge", "stop movie on leave: " + t);
                }
            }
            try {
                session.stopLiveView();
            } catch (Throwable t) {
                Log.d("MySnapBridge", "stop live view on leave: " + t);
            }
            try {
                session.setHostMode(0);
            } catch (Throwable t) {
                Log.d("MySnapBridge", "restore camera mode on leave: " + t);
            }
        });
    }

    private void updateCaptureUi() {
        if (capturePanel == null) return;
        updateSelectionUi();
        if (!captureActive) {
            capturePanel.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
            return;
        }
        capturePanel.setVisibility(View.VISIBLE);
        listView.setVisibility(View.GONE);
        btnLive.setText(previewBusy ? "..." : (previewActive ? "Стоп" : "Предпросмотр"));
        btnVideo.setText(recording ? "Стоп" : "Видео");
        btnPhoto.setEnabled(connected && !captureBusy);
        btnVideo.setEnabled(connected && !captureBusy);
        btnLive.setEnabled(connected && !previewBusy);
    }

    private void takePhoto() {
        if (!captureActive || captureBusy) return;
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        final long generation = captureGeneration;
        final boolean resumePreview = previewActive;
        if (resumePreview) {
            previewBusy = true;
            stopPreviewThread();
        }
        captureBusy = true;
        updateCaptureUi();
        statusView.setText("Фото: съёмка...");
        executor.execute(() -> {
            if (!isCaptureGenerationActive(generation)) return;
            Throwable captureError = null;
            try {
                session.captureStill();
            } catch (Throwable t) {
                captureError = t;
            }
            boolean previewRestarted = false;
            if (resumePreview && isCaptureGenerationActive(generation)) {
                try {
                    session.stopLiveView();
                } catch (Throwable t) {
                    Log.d("MySnapBridge", "stop live view after photo: " + t);
                }
                for (int attempt = 0; attempt < 5 && isCaptureGenerationActive(generation); attempt++) {
                    try {
                        Thread.sleep(attempt == 0 ? 250 : 400);
                        session.startLiveView();
                        previewRestarted = true;
                        break;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Throwable t) {
                        Log.d("MySnapBridge", "restart live view after photo: " + t);
                    }
                }
            }
            final Throwable photoError = captureError;
            final boolean restarted = previewRestarted;
            main.post(() -> {
                if (!isCaptureGenerationActive(generation)) return;
                captureBusy = false;
                if (resumePreview) {
                    previewBusy = false;
                    if (restarted) {
                        previewActive = true;
                        startPreviewThread();
                    }
                }
                updateCaptureUi();
                if (photoError == null) {
                    statusView.setText(restarted ? "Фото сделано; предпросмотр восстановлен" : "Фото сделано");
                    hintView.setText("Файл появится в списке; откройте «Файлы» или «Обновить».");
                } else {
                    statusView.setText("Ошибка фото: " + ptpErrorText(photoError));
                }
            });
        });
    }

    private void toggleVideo() {
        if (!captureActive || captureBusy) return;
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        final long generation = captureGeneration;
        final boolean stopping = recording;
        final int elapsed = stopping
                ? (int) Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 100) : 0;
        captureBusy = true;
        if (!stopping) videoStarting = true;
        updateCaptureUi();
        statusView.setText(stopping ? "Остановка видео..." : "Запуск видео...");
        executor.execute(() -> {
            if (!isCaptureGenerationActive(generation)) return;
            try {
                if (stopping) {
                    session.stopMovieRecording(elapsed);
                } else {
                    session.startMovieRecording();
                }
            } catch (Throwable t) {
                main.post(() -> {
                    if (!isCaptureGenerationActive(generation)) return;
                    captureBusy = false;
                    videoStarting = false;
                    updateCaptureUi();
                    statusView.setText((stopping ? "Ошибка остановки видео: " : "Ошибка запуска видео: ") + t);
                });
                return;
            }
            main.post(() -> {
                if (!isCaptureGenerationActive(generation)) return;
                captureBusy = false;
                if (stopping) {
                    recording = false;
                    recordingStartedAt = 0;
                    statusView.setText("Видео остановлено");
                } else {
                    videoStarting = false;
                    recording = true;
                    recordingStartedAt = System.currentTimeMillis();
                    statusView.setText("Идёт запись видео");
                    hintView.setText("Нажмите «Стоп» для остановки записи");
                }
                updateCaptureUi();
            });
        });
    }

    private void toggleLivePreview() {
        if (!captureActive || previewBusy) return;
        if (previewActive) {
            previewBusy = true;
            stopPreviewThread();
            updateCaptureUi();
            statusView.setText("Остановка предпросмотра...");
            executor.execute(() -> {
                try {
                    session.stopLiveView();
                } catch (Throwable t) {
                    Log.d("MySnapBridge", "stop live view: " + t);
                }
                main.post(() -> {
                    previewBusy = false;
                    updateCaptureUi();
                    if (captureActive) statusView.setText("Предпросмотр остановлен");
                });
            });
        } else {
            startLivePreview();
        }
    }

    private void startLivePreview() {
        if (!captureActive || previewBusy || previewActive) return;
        final long generation = captureGeneration;
        previewBusy = true;
        updateCaptureUi();
        statusView.setText("Запуск предпросмотра...");
        executor.execute(() -> {
            if (!isCaptureGenerationActive(generation)) return;
            try {
                session.startLiveView();
            } catch (Throwable t) {
                main.post(() -> {
                    if (!isCaptureGenerationActive(generation)) return;
                    previewBusy = false;
                    updateCaptureUi();
                    statusView.setText("Предпросмотр недоступен: " + t);
                });
                return;
            }
            main.post(() -> {
                if (!isCaptureGenerationActive(generation)) return;
                previewBusy = false;
                previewActive = true;
                updateCaptureUi();
                startPreviewThread();
                statusView.setText("Предпросмотр запущен");
            });
        });
    }

    private void stopPreviewThread() {
        previewGeneration++;
        previewActive = false;
        setLivePreviewActive(false);
    }

    private void startPreviewThread() {
        final long generation = ++previewGeneration;
        previewActive = true;
        setLivePreviewActive(true);
        Thread thread = new Thread(() -> {
            int errors = 0;
            while (captureActive && previewActive && generation == previewGeneration) {
                if (!session.isConnected()) break;
                byte[] jpeg;
                try {
                    jpeg = session.getLiveViewJpeg();
                    errors = 0;
                } catch (Throwable t) {
                    errors++;
                    if (errors == 1) {
                        Log.d("MySnapBridge", "LiveView frame error: " + t);
                    }
                    if (errors >= 15) {
                        main.post(() -> {
                            if (generation != previewGeneration || !captureActive) return;
                            previewActive = false;
                            updateCaptureUi();
                            statusView.setText("Предпросмотр остановлен: " + t);
                        });
                        executor.execute(() -> {
                            try {
                                session.stopLiveView();
                            } catch (Throwable ignored) {
                            }
                        });
                        break;
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                sendLiveFrame(jpeg, generation);
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "snapbridge-preview");
        thread.setDaemon(true);
        thread.start();
    }

    private Set<String> findSavedFileNames() {
        Set<String> result = new HashSet<>();
        try {
            File appDir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SnapBridge360");
            addFileNames(appDir, result);
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan app downloads: " + t);
        }
        try {
            File publicDir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SnapBridge360");
            addFileNames(publicDir, result);
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan public downloads: " + t);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try (Cursor cursor = getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                    new String[]{"Download/SnapBridge360%"},
                    null)) {
                if (cursor != null) {
                    while (cursor.moveToNext()) {
                        String name = cursor.getString(0);
                        if (name != null) result.add(name);
                    }
                }
            } catch (Throwable t) {
                Log.d("MySnapBridge", "query saved downloads: " + t);
            }
        }
        try {
            addLocationFileNames(currentSaveLocation, result);
            if (defaultSaveLocation != null
                    && !SaveLocationStore.sameLocation(currentSaveLocation, defaultSaveLocation)) {
                addLocationFileNames(defaultSaveLocation, result);
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan custom save location: " + t);
        }
        return result;
    }

    private Map<String, SavedFileRef> findSavedFileRefs() {
        Map<String, List<SavedFileRef>> all = new LinkedHashMap<>();
        scanSavedFileRefs(all);
        Map<String, SavedFileRef> primary = new LinkedHashMap<>();
        for (Map.Entry<String, List<SavedFileRef>> entry : all.entrySet()) {
            if (!entry.getValue().isEmpty()) primary.put(entry.getKey(), entry.getValue().get(0));
        }
        return primary;
    }

    private List<SavedFileRef> findAllSavedFileRefs(String fileName) {
        Map<String, List<SavedFileRef>> all = new LinkedHashMap<>();
        scanSavedFileRefs(all);
        List<SavedFileRef> refs = all.get(fileName);
        return refs == null ? new ArrayList<>() : new ArrayList<>(refs);
    }

    private void scanSavedFileRefs(Map<String, List<SavedFileRef>> out) {
        try {
            if (currentSaveLocation != null && currentSaveLocation.isTree()) {
                addLocationSavedRefs(currentSaveLocation, out);
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan current tree refs: " + t);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            addMediaStoreSavedRefs(out);
        }
        try {
            if (currentSaveLocation != null && !currentSaveLocation.isTree()) {
                addLocationSavedRefs(currentSaveLocation, out);
            }
            if (defaultSaveLocation != null
                    && !SaveLocationStore.sameLocation(currentSaveLocation, defaultSaveLocation)) {
                addLocationSavedRefs(defaultSaveLocation, out);
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan custom refs: " + t);
        }
        try {
            File appDir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    "SnapBridge360");
            addDirectorySavedRefs(appDir, out);
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan app refs: " + t);
        }
        try {
            File publicDir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SnapBridge360");
            addDirectorySavedRefs(publicDir, out);
        } catch (Throwable t) {
            Log.d("MySnapBridge", "scan public refs: " + t);
        }
    }

    private void addLocationSavedRefs(SaveLocationStore.Location location,
                                      Map<String, List<SavedFileRef>> out) {
        if (location == null) return;
        if (location.isTree()) {
            try {
                String parentId = DocumentsContract.getTreeDocumentId(location.uri);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                        location.uri, parentId);
                try (Cursor cursor = getContentResolver().query(children,
                        new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE},
                        null, null, null)) {
                    if (cursor == null) return;
                    while (cursor.moveToNext()) {
                        String name = cursor.getString(1);
                        String mime = cursor.getString(2);
                        if (name == null || DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                            continue;
                        }
                        String documentId = cursor.getString(0);
                        if (documentId == null) continue;
                        Uri document = DocumentsContract.buildDocumentUriUsingTree(
                                location.uri, documentId);
                        addSavedRef(out, new SavedFileRef(name, null, document, true));
                    }
                }
            } catch (Throwable t) {
                Log.d("MySnapBridge", "query SAF refs: " + t);
            }
            return;
        }
        if (location.path == null) return;
        addDirectorySavedRefs(new File(location.path), out);
    }

    private void addDirectorySavedRefs(File dir, Map<String, List<SavedFileRef>> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile()) {
                addSavedRef(out, new SavedFileRef(child.getName(), child, null, false));
            }
        }
    }

    private void addMediaStoreSavedRefs(Map<String, List<SavedFileRef>> out) {
        if (Build.VERSION.SDK_INT < 29) return;
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{"Download/SnapBridge360%"},
                null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                long id = cursor.getLong(0);
                if (name == null) continue;
                Uri uri = ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                addSavedRef(out, new SavedFileRef(name, null, uri, false));
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "query MediaStore refs: " + t);
        }
    }

    private static void addSavedRef(Map<String, List<SavedFileRef>> out, SavedFileRef ref) {
        List<SavedFileRef> list = out.computeIfAbsent(ref.name, key -> new ArrayList<>());
        for (SavedFileRef existing : list) {
            if (existing.cacheKey().equals(ref.cacheKey())) return;
        }
        list.add(ref);
    }

    private boolean deleteSavedRef(SavedFileRef ref) {
        if (ref == null) return false;
        try {
            if (ref.file != null) {
                return !ref.file.exists() || ref.file.delete();
            }
            if (ref.uri != null) {
                if (ref.treeDocument) {
                    try {
                        return DocumentsContract.deleteDocument(getContentResolver(), ref.uri);
                    } catch (Throwable t) {
                        return getContentResolver().delete(ref.uri, null, null) > 0;
                    }
                }
                return getContentResolver().delete(ref.uri, null, null) > 0;
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "delete local ref: " + t);
        }
        return false;
    }

    private void confirmDeleteFile(PtpClient.PtpObject file) {
        if (file == null) return;
        if (formattingCard) {
            statusView.setText("Идёт форматирование карты памяти...");
            return;
        }
        DownloadState state = downloadStates.get(file.handle);
        if (state != null && (state.state == DL_QUEUED || state.state == DL_DOWNLOADING)) {
            statusView.setText("Файл ещё скачивается; дождитесь завершения");
            return;
        }
        boolean canCamera = connected;
        boolean canDevice = hasLocalCopy(file);
        if (!canCamera && !canDevice) {
            statusView.setText("Нет доступных копий для удаления");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Integer> actions = new ArrayList<>();
        if (canCamera) {
            labels.add("Удалить с карты камеры");
            actions.add(DELETE_CAMERA);
        }
        if (canDevice) {
            labels.add("Удалить с устройства Android");
            actions.add(DELETE_DEVICE);
        }
        if (canCamera && canDevice) {
            labels.add("Удалить с карты и с устройства Android");
            actions.add(DELETE_BOTH);
        }
        new AlertDialog.Builder(this)
                .setTitle("Удалить " + file.name)
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        confirmDeleteAction(file, actions.get(which)))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private boolean hasLocalCopy(PtpClient.PtpObject file) {
        if (file == null) return false;
        DownloadState state = downloadStates.get(file.handle);
        if (state != null && state.state == DL_SAVED) return true;
        return savedFileRefs.containsKey(chooseFileName(file));
    }

    private void confirmDeleteAction(PtpClient.PtpObject file, int action) {
        String target;
        if (action == DELETE_CAMERA) target = "с карты памяти камеры";
        else if (action == DELETE_DEVICE) target = "с устройства Android";
        else target = "с карты памяти камеры и с устройства Android";
        new AlertDialog.Builder(this)
                .setTitle("Подтвердите удаление")
                .setMessage("Файл " + file.name + " будет удалён " + target
                        + ".\n\nЭто действие нельзя отменить.")
                .setPositiveButton("Удалить", (dialog, which) ->
                        performDeleteAction(file, action))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void performDeleteAction(PtpClient.PtpObject file, int action) {
        if ((action == DELETE_CAMERA || action == DELETE_BOTH) && !connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        if ((action == DELETE_DEVICE || action == DELETE_BOTH) && !hasLocalCopy(file)) {
            statusView.setText("Локальная копия не найдена");
            return;
        }
        if (action == DELETE_DEVICE) {
            deleteLocalFile(file, chooseFileName(file));
        } else {
            deleteCameraFile(file, action == DELETE_BOTH);
        }
    }

    private void deleteCameraFile(PtpClient.PtpObject file, boolean thenLocal) {
        if (!connected) {
            statusView.setText("PTP не подключён");
            return;
        }
        DownloadState state = downloadStates.get(file.handle);
        if (state != null && (state.state == DL_QUEUED || state.state == DL_DOWNLOADING)) {
            statusView.setText("Файл ещё скачивается; дождитесь завершения");
            return;
        }
        final String fileName = chooseFileName(file);
        statusView.setText("Удаление с карты камеры: " + file.name + "...");
        executor.execute(() -> {
            Throwable error = null;
            try {
                session.deleteObject(file.handle);
            } catch (Throwable t) {
                error = t;
            }
            final Throwable failure = error;
            main.post(() -> {
                if (failure != null) {
                    statusView.setText("Ошибка удаления с карты: "
                            + ptpErrorText(failure));
                    hintView.setText(String.valueOf(failure));
                    return;
                }
                files.remove(file);
                downloadStates.remove(file.handle);
                if (thenLocal) {
                    deleteLocalFile(file, fileName);
                } else {
                    statusView.setText("Удалено с карты камеры: " + file.name);
                    if (filesMode && !captureActive) renderFilesRows();
                }
            });
        });
    }

    private void deleteLocalFile(PtpClient.PtpObject file, String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        statusView.setText("Удаление с устройства Android: " + fileName + "...");
        Thread thread = new Thread(() -> {
            List<SavedFileRef> refs = findAllSavedFileRefs(fileName);
            List<String> deletedPaths = new ArrayList<>();
            int failed = 0;
            for (SavedFileRef ref : refs) {
                if (ref.file != null) {
                    if (ref.file.exists() && !deleteSavedRef(ref)) {
                        failed++;
                    } else if (!ref.file.exists()) {
                        deletedPaths.add(ref.file.getAbsolutePath());
                    } else {
                        deletedPaths.add(ref.file.getAbsolutePath());
                    }
                } else if (!deleteSavedRef(ref)) {
                    failed++;
                }
                thumbCache.remove(ref.cacheKey());
            }
            List<SavedFileRef> remaining = findAllSavedFileRefs(fileName);
            final SavedFileRef primary = remaining.isEmpty() ? null : remaining.get(0);
            final int failures = failed;
            final String[] paths = deletedPaths.toArray(new String[0]);
            main.post(() -> {
                if (paths.length > 0) {
                    try {
                        MediaScannerConnection.scanFile(CameraActivity.this, paths, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                if (primary == null) {
                    savedFileRefs.remove(fileName);
                    savedFileNames.remove(fileName);
                    DownloadState state = file == null ? null : downloadStates.get(file.handle);
                    if (state != null) {
                        state.state = DL_NONE;
                        state.progress = 0;
                        state.error = null;
                    }
                    thumbCache.remove(fileName);
                } else {
                    savedFileRefs.put(fileName, primary);
                    savedFileNames.add(fileName);
                    DownloadState state = file == null ? null : downloadStates.get(file.handle);
                    if (state != null) {
                        state.state = DL_SAVED;
                        state.progress = 100;
                        state.error = null;
                    }
                }
                if (filesMode && !captureActive) renderFilesRows();
                if (primary == null) {
                    statusView.setText(failures == 0
                            ? "Удалено с устройства Android: " + fileName
                            : "Удаление с устройства завершено с ошибками: " + fileName);
                } else {
                    statusView.setText("Не удалось удалить все копии: " + fileName
                            + " (ошибок " + failures + ")");
                }
            });
        }, "delete-local-photo");
        thread.setDaemon(true);
        thread.start();
    }

    private void addLocationFileNames(SaveLocationStore.Location location,
                                      Set<String> out) {
        if (location == null) return;
        if (location.isTree()) {
            addTreeFileNames(location, out);
        } else if (location.path != null) {
            addFileNames(new File(location.path), out);
        }
    }

    private void addTreeFileNames(SaveLocationStore.Location location, Set<String> out) {
        try {
            String parentId = DocumentsContract.getTreeDocumentId(location.uri);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    location.uri, parentId);
            try (Cursor cursor = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE},
                    null, null, null)) {
                if (cursor == null) return;
                while (cursor.moveToNext()) {
                    String name = cursor.getString(0);
                    String mime = cursor.getString(1);
                    if (name != null && !DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        out.add(name);
                    }
                }
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "query saved SAF tree: " + t);
        }
    }

    private static void addFileNames(File dir, Set<String> out) {
        if (dir == null) return;
        String[] names = dir.list();
        if (names == null) return;
        for (String name : names) {
            if (new File(dir, name).isFile()) out.add(name);
        }
    }

    private Bitmap decodeThumbnail(SavedFileRef ref) {
        if (ref == null) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 8;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        try {
            if (ref.file != null) {
                return BitmapFactory.decodeFile(ref.file.getAbsolutePath(), options);
            }
            if (ref.uri != null) {
                try (InputStream in = getContentResolver().openInputStream(ref.uri)) {
                    if (in == null) return null;
                    return BitmapFactory.decodeStream(in, null, options);
                }
            }
        } catch (Throwable t) {
            Log.d("MySnapBridge", "decode thumbnail " + ref.name + ": " + t);
        }
        return null;
    }

    private void loadThumbnail(SavedFileRef ref, ImageView target) {
        if (ref == null || target == null) return;
        String key = ref.cacheKey();
        target.setTag(key);
        Bitmap cached = thumbCache.get(key);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        target.setImageResource(android.R.drawable.ic_menu_gallery);
        boolean start;
        synchronized (thumbLoading) {
            start = thumbLoading.add(key);
        }
        if (!start) return;
        Thread thread = new Thread(() -> {
            Bitmap bitmap = decodeThumbnail(ref);
            synchronized (thumbLoading) {
                thumbLoading.remove(key);
            }
            if (bitmap != null) thumbCache.put(key, bitmap);
            main.post(() -> {
                if (key.equals(target.getTag()) && bitmap != null) {
                    target.setImageBitmap(bitmap);
                }
            });
        }, "photo-thumbnail");
        thread.setDaemon(true);
        thread.start();
    }

    // ------------------------------------------------------------------ helpers

    private static class Row {
        String title;
        String subtitle;
        Object payload;
    }

    private static final class DownloadState {
        int state = DL_NONE;
        int progress;
        String error;
    }

    private static final class SettingSpec {
        final int property;
        final String title;
        final int fallbackType;
        final boolean registerRemote;
        final boolean remoteConnection;
        final long[] values;
        final String[] labels;
        final boolean dynamic;
        final String action;

        SettingSpec(int property, String title, int fallbackType, boolean registerRemote,
                    boolean remoteConnection, long[] values, String[] labels) {
            this(property, title, fallbackType, registerRemote, remoteConnection,
                    values, labels, false);
        }

        SettingSpec(int property, String title, int fallbackType, boolean registerRemote,
                    boolean remoteConnection, long[] values, String[] labels, boolean dynamic) {
            this(property, title, fallbackType, registerRemote, remoteConnection,
                    values, labels, dynamic, null);
        }

        SettingSpec(int property, String title, String action) {
            this(property, title, 0, false, false, null, null, false, action);
        }

        SettingSpec(int property, String title, int fallbackType, boolean registerRemote,
                    boolean remoteConnection, long[] values, String[] labels,
                    boolean dynamic, String action) {
            this.property = property;
            this.title = title;
            this.fallbackType = fallbackType;
            this.registerRemote = registerRemote;
            this.remoteConnection = remoteConnection;
            this.values = values;
            this.labels = labels;
            this.dynamic = dynamic;
            this.action = action;
        }
    }

    private final class RowAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = LayoutInflater.from(CameraActivity.this)
                        .inflate(R.layout.item_camera_row, parent, false);
            }
            Row row = rows.get(position);
            ((TextView) view.findViewById(R.id.rowTitle)).setText(row.title);
            ((TextView) view.findViewById(R.id.rowSubtitle)).setText(row.subtitle);
            Button download = view.findViewById(R.id.rowDownload);
            CheckBox select = view.findViewById(R.id.rowSelect);
            ImageView thumb = view.findViewById(R.id.rowThumb);
            ImageButton delete = view.findViewById(R.id.rowDelete);
            TextView stateLine = view.findViewById(R.id.rowState);
            ProgressBar progressBar = view.findViewById(R.id.rowProgress);
            if (row.payload instanceof PtpClient.PtpObject) {
                PtpClient.PtpObject file = (PtpClient.PtpObject) row.payload;
                DownloadState state = downloadStates.get(file.handle);
                int downloadState = state == null ? DL_NONE : state.state;
                int progress = state == null ? 0 : state.progress;
                stateLine.setVisibility(View.VISIBLE);
                progressBar.setVisibility(View.VISIBLE);
                if (selectionMode) {
                    select.setVisibility(View.VISIBLE);
                    select.setChecked(selectedHandles.contains(file.handle));
                    download.setVisibility(View.GONE);
                    download.setOnClickListener(null);
                    delete.setVisibility(View.GONE);
                    delete.setOnClickListener(null);
                } else {
                    select.setVisibility(View.GONE);
                    download.setVisibility(View.VISIBLE);
                    download.setOnClickListener(v -> enqueueDownload(file));
                    download.setEnabled(downloadState != DL_QUEUED
                            && downloadState != DL_DOWNLOADING);
                    delete.setVisibility(View.VISIBLE);
                    delete.setOnClickListener(v -> confirmDeleteFile(file));
                }
                String fileName = chooseFileName(file);
                if (downloadState == DL_SAVED && isImageName(file.name)) {
                    SavedFileRef ref = savedFileRefs.get(fileName);
                    if (ref != null) {
                        thumb.setVisibility(View.VISIBLE);
                        loadThumbnail(ref, thumb);
                    } else {
                        thumb.setVisibility(View.GONE);
                        thumb.setTag(null);
                        thumb.setImageDrawable(null);
                    }
                } else {
                    thumb.setVisibility(View.GONE);
                    thumb.setTag(null);
                    thumb.setImageDrawable(null);
                }
                String stateText;
                int color = 0xFFC62828;
                if (downloadState == DL_SAVED) {
                    stateText = isImageName(file.name)
                            ? "Скачано · нажмите для панорамы" : "Скачано";
                    color = 0xFF2E7D32;
                    progress = 100;
                } else if (downloadState == DL_DOWNLOADING) {
                    stateText = "Скачивание " + progress + "%";
                } else if (downloadState == DL_QUEUED) {
                    stateText = "В очереди";
                } else if (downloadState == DL_ERROR) {
                    stateText = "Ошибка загрузки";
                } else {
                    stateText = "Не скачано";
                }
                stateLine.setText(stateText);
                stateLine.setTextColor(color);
                progressBar.setProgress(Math.max(0, Math.min(100, progress)));
            } else {
                select.setVisibility(View.GONE);
                download.setVisibility(View.GONE);
                thumb.setVisibility(View.GONE);
                thumb.setTag(null);
                thumb.setImageDrawable(null);
                delete.setVisibility(View.GONE);
                delete.setOnClickListener(null);
                stateLine.setVisibility(View.GONE);
                progressBar.setVisibility(View.GONE);
                download.setOnClickListener(null);
            }
            return view;
        }
    }

    private static boolean isMediaName(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".nef")
                || lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".avi")
                || lower.endsWith(".mrv") || lower.endsWith(".tif") || lower.endsWith(".tiff")
                || lower.endsWith(".png");
    }

    private static boolean isImageName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".png") || lower.endsWith(".webp");
    }

    private static String typeLabel(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".avi")
                || lower.endsWith(".mrv")) {
            return "Видео";
        }
        return "Фото";
    }

    private static String formatSize(long size) {
        if (size < 1024) return size + " Б";
        if (size < 1024 * 1024) return String.format(Locale.US, "%.1f КБ", size / 1024.0);
        return String.format(Locale.US, "%.1f МБ", size / (1024.0 * 1024.0));
    }

    private static String extensionFor(byte[] data) {
        if (data.length >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            String brand = new String(data, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
            return brand.startsWith("qt") ? ".mov" : ".mp4";
        }
        if (data.length >= 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
            return ".jpg";
        }
        if (data.length >= 4) {
            boolean tiff = (data[0] == 'I' && data[1] == 'I' && (data[2] & 0xFF) == 0x2A && data[3] == 0)
                    || (data[0] == 'M' && data[1] == 'M' && data[2] == 0 && (data[3] & 0xFF) == 0x2A);
            if (tiff) return ".nef";
        }
        return ".bin";
    }

    private static String extensionForFormat(int format) {
        if (format == 0x3801) return ".jpg";
        if (format == 0x300B) return ".mp4";
        if (format == 0x300A) return ".mov";
        return ".bin";
    }

    private static String mimeType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0) {
            String extension = fileName.substring(dot + 1).toLowerCase(Locale.US);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    @Override
    public void onBackPressed() {
        if (selectionMode) {
            exitSelectionMode();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        final boolean wasCapture = captureActive;
        final boolean stopRecording = recording || videoStarting;
        final int elapsed = recording
                ? (int) Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 100) : 0;
        captureActive = false;
        captureGeneration++;
        previewGeneration++;
        previewActive = false;
        previewBusy = false;
        captureBusy = false;
        recording = false;
        videoStarting = false;
        PtpClient s = session;
        if (s != null) {
            executor.execute(() -> {
                if (wasCapture) {
                    if (stopRecording) {
                        try {
                            s.stopMovieRecording(elapsed);
                        } catch (Throwable t) {
                            Log.d("MySnapBridge", "stop movie on destroy: " + t);
                        }
                    }
                    try {
                        s.stopLiveView();
                    } catch (Throwable t) {
                        Log.d("MySnapBridge", "stop live view on destroy: " + t);
                    }
                    try {
                        s.setHostMode(0);
                    } catch (Throwable t) {
                        Log.d("MySnapBridge", "restore camera mode on destroy: " + t);
                    }
                }
                s.close();
            });
        }
        executor.shutdown();
        livePanoPageReady = false;
        if (livePreview != null) {
            livePreview.stopLoading();
            livePreview.loadUrl("about:blank");
            livePreview.destroy();
            livePreview = null;
        }
    }
}
