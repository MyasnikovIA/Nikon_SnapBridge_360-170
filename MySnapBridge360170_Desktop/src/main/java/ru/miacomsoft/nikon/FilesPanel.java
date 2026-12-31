package ru.miacomsoft.nikon;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Camera media list and download queue. */
public final class FilesPanel extends JPanel {
    private static final int DL_NONE = 0;
    private static final int DL_QUEUED = 1;
    private static final int DL_DOWNLOADING = 2;
    private static final int DL_SAVED = 3;
    private static final int DL_ERROR = 4;

    private final AppFrame app;
    private final JTextField saveDirField = new JTextField();
    private final JLabel defaultDirLabel = new JLabel();
    private final JLabel statusLabel = new JLabel("Не подключено");
    private final JLabel hintLabel = new JLabel(" ");
    private final JProgressBar progressBar = new JProgressBar(0, 1000);
    private final JTable table;
    private final DefaultTableModel model;
    private final JButton refreshButton = new JButton("Обновить");
    private final JButton downloadSelectedButton = new JButton("Скачать выбранные");
    private final JButton downloadAllButton = new JButton("Скачать всё");
    private final JButton clearQueueButton = new JButton("Очистить очередь");
    private final JButton browseButton = new JButton("Обзор…");
    private final JButton setDefaultButton = new JButton("Сделать по умолчанию");
    private final JButton useDefaultButton = new JButton("Использовать по умолчанию");

    private final List<PtpClient.PtpObject> files = new ArrayList<>();
    private final Map<Integer, DownloadState> states = new HashMap<>();
    private final Set<String> savedFileNames = new HashSet<>();
    private final List<QueuedDownload> queue = new ArrayList<>();
    private boolean workerRunning;
    private boolean loading;
    private boolean applyingDir;
    private boolean stale;

    public FilesPanel(AppFrame app) {
        this.app = app;
        setLayout(new BorderLayout(6, 6));
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JPanel dirPanel = new JPanel(new BorderLayout(6, 4));
        dirPanel.setBorder(BorderFactory.createTitledBorder("Каталог сохранения на компьютере"));
        JPanel dirTop = new JPanel(new BorderLayout(6, 0));
        dirTop.add(new JLabel("Текущий:"), BorderLayout.WEST);
        dirTop.add(saveDirField, BorderLayout.CENTER);
        JPanel dirButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        dirButtons.add(browseButton);
        dirButtons.add(setDefaultButton);
        dirButtons.add(useDefaultButton);
        dirTop.add(dirButtons, BorderLayout.EAST);
        dirPanel.add(dirTop, BorderLayout.NORTH);
        dirPanel.add(defaultDirLabel, BorderLayout.SOUTH);

        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        toolbar.add(refreshButton);
        toolbar.add(downloadSelectedButton);
        toolbar.add(downloadAllButton);
        toolbar.add(clearQueueButton);

        model = new DefaultTableModel(new Object[]{"Имя", "Тип", "Размер", "Состояние"}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        table = new JTable(model);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setRowHeight(24);
        table.getColumnModel().getColumn(0).setPreferredWidth(280);
        table.getColumnModel().getColumn(1).setPreferredWidth(70);
        table.getColumnModel().getColumn(2).setPreferredWidth(110);
        table.getColumnModel().getColumn(3).setPreferredWidth(150);
        table.setDefaultRenderer(Object.class, new StatusRenderer());

        JScrollPane scroll = new JScrollPane(table);

        JPanel bottom = new JPanel(new BorderLayout(6, 4));
        JPanel topOfBottom = new JPanel(new BorderLayout(6, 0));
        topOfBottom.add(statusLabel, BorderLayout.WEST);
        topOfBottom.add(progressBar, BorderLayout.CENTER);
        bottom.add(topOfBottom, BorderLayout.NORTH);
        bottom.add(hintLabel, BorderLayout.SOUTH);

        add(dirPanel, BorderLayout.NORTH);
        JPanel center = new JPanel(new BorderLayout(0, 4));
        center.add(toolbar, BorderLayout.NORTH);
        center.add(scroll, BorderLayout.CENTER);
        add(center, BorderLayout.CENTER);
        add(bottom, BorderLayout.SOUTH);

        progressBar.setStringPainted(true);
        progressBar.setString("");
        saveDirField.setText(app.getConfig().currentSaveDir().getAbsolutePath());
        updateDefaultDirLabel();

        saveDirField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                applySaveDirFromField();
            }
        });
        saveDirField.addActionListener(e -> applySaveDirFromField());
        browseButton.addActionListener(e -> chooseSaveDir());
        setDefaultButton.addActionListener(e -> {
            if (!applySaveDirFromField()) return;
            File dir = app.getConfig().currentSaveDir();
            app.getConfig().setDefaultSaveDir(dir);
            app.getConfig().flush();
            updateDefaultDirLabel();
            statusLabel.setText("Каталог по умолчанию: " + dir);
        });
        useDefaultButton.addActionListener(e -> {
            File dir = app.getConfig().defaultSaveDir();
            app.getConfig().setCurrentSaveDir(dir);
            app.getConfig().flush();
            saveDirField.setText(dir.getAbsolutePath());
            applySaveDirFromField();
            statusLabel.setText("Используется каталог по умолчанию: " + dir);
        });

        refreshButton.addActionListener(e -> refresh());
        downloadSelectedButton.addActionListener(e -> downloadSelected());
        downloadAllButton.addActionListener(e -> downloadAll());
        clearQueueButton.addActionListener(e -> clearQueue());

        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    int row = table.rowAtPoint(e.getPoint());
                    if (row >= 0 && row < files.size()) {
                        queueFile(files.get(row), app.getConfig().currentSaveDir());
                    }
                }
            }
        });
        updateButtons();
    }

    public boolean hasActiveDownloads() {
        if (workerRunning) return true;
        synchronized (queue) {
            return !queue.isEmpty();
        }
    }

    public void onConnected() {
        refreshButton.setEnabled(true);
        statusLabel.setText("PTP подключён");
        refresh();
    }

    public void onDisconnected() {
        stopWorkerAndClearQueue();
        files.clear();
        states.clear();
        savedFileNames.clear();
        model.setRowCount(0);
        progressBar.setValue(0);
        progressBar.setString("");
        statusLabel.setText("Не подключено");
        hintLabel.setText(" ");
        updateButtons();
    }

    public void onShown() {
        if (app.isConnected() && (files.isEmpty() || stale) && !loading) {
            refresh();
        }
        updateButtons();
    }

    public void markStale() {
        stale = true;
    }

    public void afterFormat() {
        files.clear();
        states.clear();
        savedFileNames.clear();
        stale = false;
        model.setRowCount(0);
        statusLabel.setText("Карта камеры отформатирована");
        hintLabel.setText("Список файлов на камере пуст.");
        progressBar.setValue(0);
        progressBar.setString("");
        updateButtons();
    }

    private void updateButtons() {
        boolean connected = app.isConnected();
        refreshButton.setEnabled(connected && !loading);
        downloadSelectedButton.setEnabled(connected && !files.isEmpty());
        downloadAllButton.setEnabled(connected && !files.isEmpty());
        clearQueueButton.setEnabled(hasActiveDownloads());
        browseButton.setEnabled(true);
        setDefaultButton.setEnabled(true);
        useDefaultButton.setEnabled(true);
    }

    private void chooseSaveDir() {
        JFileChooser chooser = new JFileChooser(app.getConfig().currentSaveDir());
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("Каталог сохранения");
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File dir = chooser.getSelectedFile();
            saveDirField.setText(dir.getAbsolutePath());
            applySaveDirFromField();
        }
    }

    private boolean applySaveDirFromField() {
        if (applyingDir) return true;
        String text = saveDirField.getText().trim();
        if (text.isEmpty()) return false;
        File dir = resolveDir(text);
        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                // It may be an invalid path or an existing file.
                if (!dir.isDirectory()) {
                    statusLabel.setText("Не удалось создать каталог: " + dir);
                    return false;
                }
            }
        }
        if (!dir.isDirectory()) {
            statusLabel.setText("Это не каталог: " + dir);
            return false;
        }
        app.getConfig().setCurrentSaveDir(dir);
        app.getConfig().flush();
        applyingDir = true;
        String shown = dir.getAbsolutePath();
        if (!shown.equals(saveDirField.getText())) {
            saveDirField.setText(shown);
        }
        applyingDir = false;
        updateDefaultDirLabel();
        updateSavedStateFromDisk();
        return true;
    }

    private File resolveDir(String text) {
        String expanded = text;
        if (expanded.startsWith("~")) {
            expanded = System.getProperty("user.home", ".") + expanded.substring(1);
        }
        File dir = new File(expanded);
        if (!dir.isAbsolute()) {
            dir = new File(System.getProperty("user.home", "."), expanded);
        }
        return dir;
    }

    private void updateDefaultDirLabel() {
        defaultDirLabel.setText("По умолчанию: " + app.getConfig().defaultSaveDir().getAbsolutePath());
    }

    private void updateSavedStateFromDisk() {
        Set<String> saved = findSavedFileNames();
        savedFileNames.clear();
        savedFileNames.addAll(saved);
        for (PtpClient.PtpObject file : files) {
            DownloadState state = states.get(file.handle);
            if (state != null && state.state != DL_QUEUED && state.state != DL_DOWNLOADING) {
                state.state = savedFileNames.contains(file.name) ? DL_SAVED : DL_NONE;
                state.error = null;
            }
        }
        renderFiles();
    }

    private void refresh() {
        if (loading) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        if (hasActiveDownloads()) {
            statusLabel.setText("Идёт скачивание; обновление списка отложено");
            return;
        }
        loading = true;
        updateButtons();
        statusLabel.setText("Чтение списка файлов камеры…");
        hintLabel.setText(" ");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            List<PtpClient.PtpObject> list = null;
            Throwable error = null;
            Set<String> saved = null;
            try {
                list = session.listObjects();
                saved = findSavedFileNames();
            } catch (Throwable t) {
                error = t;
            }
            final List<PtpClient.PtpObject> listed = list;
            final Set<String> savedFiles = saved;
            final Throwable failure = error;
            SwingUtilities.invokeLater(() -> {
                loading = false;
                updateButtons();
                if (failure != null) {
                    statusLabel.setText("Ошибка чтения списка: " + PtpErrors.friendly(failure));
                    hintLabel.setText(String.valueOf(failure));
                    return;
                }
                files.clear();
                files.addAll(listed);
                stale = false;
                savedFileNames.clear();
                if (savedFiles != null) savedFileNames.addAll(savedFiles);
                states.clear();
                for (PtpClient.PtpObject file : files) {
                    DownloadState state = new DownloadState();
                    state.state = savedFileNames.contains(file.name) ? DL_SAVED : DL_NONE;
                    states.put(file.handle, state);
                }
                renderFiles();
                statusLabel.setText("Найдено файлов: " + files.size());
                if (files.isEmpty()) {
                    hintLabel.setText("Камера не отдала список файлов. Проверьте, не идёт ли запись; "
                            + "при ошибке 0x200C карта камеры заполнена.");
                } else {
                    hintLabel.setText("Текущий каталог: " + app.getConfig().currentSaveDir().getAbsolutePath());
                }
            });
        });
    }

    private Set<String> findSavedFileNames() {
        Set<String> names = new LinkedHashSet<>();
        addDirectoryNames(names, app.getConfig().currentSaveDir());
        addDirectoryNames(names, app.getConfig().defaultSaveDir());
        addDirectoryNames(names, AppConfig.systemDefaultSaveDir());
        return names;
    }

    private static void addDirectoryNames(Set<String> names, File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile()) names.add(child.getName());
        }
    }

    private void renderFiles() {
        model.setRowCount(0);
        for (PtpClient.PtpObject file : files) {
            DownloadState state = states.get(file.handle);
            model.addRow(new Object[]{
                    file.name,
                    typeLabel(file.name, file.format),
                    humanSize(file.size),
                    stateText(state)
            });
        }
        updateButtons();
    }

    private static String typeLabel(String name, int format) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "JPG";
        if (lower.endsWith(".mp4")) return "MP4";
        if (lower.endsWith(".mov")) return "MOV";
        if (lower.endsWith(".nef")) return "NEF";
        if (lower.endsWith(".tif") || lower.endsWith(".tiff")) return "TIFF";
        if (lower.endsWith(".avi")) return "AVI";
        return String.format(Locale.US, "0x%04X", format);
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        double value = bytes;
        String[] units = {"КБ", "МБ", "ГБ", "ТБ"};
        for (String unit : units) {
            value /= 1024.0;
            if (value < 1024.0) return String.format(Locale.US, "%.1f %s", value, unit);
        }
        return String.format(Locale.US, "%.1f ПБ", value);
    }

    private static String stateText(DownloadState state) {
        if (state == null) return "";
        switch (state.state) {
            case DL_QUEUED: return "В очереди";
            case DL_DOWNLOADING: {
                if (state.total > 0) {
                    long percent = Math.min(100, state.received * 100 / state.total);
                    return "Скачивание " + percent + "%";
                }
                return "Скачивание…";
            }
            case DL_SAVED: return "Скачано";
            case DL_ERROR: return "Ошибка" + (state.error == null ? "" : ": " + state.error);
            default: return "Не скачано";
        }
    }

    private void downloadSelected() {
        int[] rows = table.getSelectedRows();
        if (rows.length == 0) {
            statusLabel.setText("Выберите файл(ы) в таблице");
            return;
        }
        int queued = 0;
        for (int row : rows) {
            if (row >= 0 && row < files.size()) {
                if (queueFile(files.get(row), resolveQueueDir())) queued++;
            }
        }
        if (queued > 0) statusLabel.setText("Поставлено в очередь: " + queued);
    }

    private void downloadAll() {
        int queued = 0;
        for (PtpClient.PtpObject file : files) {
            DownloadState state = states.get(file.handle);
            if (state != null && (state.state == DL_SAVED || state.state == DL_QUEUED
                    || state.state == DL_DOWNLOADING)) {
                continue;
            }
            if (queueFile(file, resolveQueueDir())) queued++;
        }
        if (queued == 0) {
            statusLabel.setText("Нет новых файлов для скачивания");
        } else {
            statusLabel.setText("Поставлено в очередь: " + queued);
        }
    }

    private File resolveQueueDir() {
        if (!applySaveDirFromField()) return app.getConfig().currentSaveDir();
        return app.getConfig().currentSaveDir();
    }

    private boolean queueFile(PtpClient.PtpObject file, File dir) {
        if (file == null) return false;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return false;
        }
        DownloadState state = states.computeIfAbsent(file.handle, h -> new DownloadState());
        if (state.state == DL_QUEUED || state.state == DL_DOWNLOADING) return false;
        if (dir == null) dir = app.getConfig().currentSaveDir();
        if (!dir.exists() && !dir.mkdirs()) {
            state.state = DL_ERROR;
            state.error = "не удалось создать каталог";
            renderFiles();
            return false;
        }
        state.state = DL_QUEUED;
        state.error = null;
        synchronized (queue) {
            queue.add(new QueuedDownload(file, dir));
        }
        renderFiles();
        startWorkerIfNeeded();
        return true;
    }

    private void startWorkerIfNeeded() {
        synchronized (queue) {
            if (workerRunning) return;
            workerRunning = true;
        }
        Thread thread = new Thread(this::runWorker, "camera-download");
        thread.setDaemon(true);
        thread.start();
    }

    private void runWorker() {
        try {
            while (true) {
                QueuedDownload item;
                synchronized (queue) {
                    if (queue.isEmpty()) {
                        workerRunning = false;
                        break;
                    }
                    item = queue.remove(0);
                }
                downloadOne(item);
            }
        } finally {
            synchronized (queue) {
                workerRunning = false;
                if (!queue.isEmpty()) {
                    workerRunning = true;
                    SwingUtilities.invokeLater(this::startWorkerIfNeeded);
                }
            }
            SwingUtilities.invokeLater(() -> {
                statusLabel.setText("Очередь скачивания обработана");
                updateButtons();
            });
        }
    }

    private void downloadOne(QueuedDownload item) {
        PtpClient.PtpObject file = item.file;
        DownloadState state = states.get(file.handle);
        if (state == null) return;
        state.state = DL_DOWNLOADING;
        state.received = 0;
        state.total = file.size;
        state.error = null;
        SwingUtilities.invokeLater(() -> {
            renderFiles();
            progressBar.setValue(0);
            progressBar.setString("0%");
            statusLabel.setText("Скачивание " + file.name + "…");
        });
        File target = new File(item.dir, sanitizeFileName(file.name, file.handle));
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        boolean success = false;
        try (FileOutputStream out = new FileOutputStream(target)) {
            PtpClient session = app.getSession();
            if (session == null) throw new IOException("PTP не подключён");
            session.downloadObject(file.handle, out, (received, total) -> {
                state.received = received;
                state.total = total > 0 ? total : file.size;
                final int progress = state.total > 0
                        ? (int) Math.min(1000, received * 1000 / state.total)
                        : 0;
                SwingUtilities.invokeLater(() -> {
                    progressBar.setValue(progress);
                    progressBar.setString((progress / 10) + "%");
                });
            });
            success = true;
        } catch (Throwable t) {
            state.state = DL_ERROR;
            state.error = PtpErrors.friendly(t);
        }
        if (success) {
            state.state = DL_SAVED;
            state.received = file.size;
            state.total = file.size;
            savedFileNames.add(target.getName());
        } else {
            // Do not leave a partial file that looks like a completed download.
            if (target.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
        }
        final boolean done = success;
        SwingUtilities.invokeLater(() -> {
            renderFiles();
            if (done) {
                progressBar.setValue(1000);
                progressBar.setString("100%");
                statusLabel.setText("Скачано: " + target.getAbsolutePath());
                hintLabel.setText("Текущий каталог: " + item.dir.getAbsolutePath());
            } else {
                progressBar.setString("");
                statusLabel.setText("Ошибка скачивания " + file.name + ": " + state.error);
            }
            updateButtons();
        });
    }

    private static String sanitizeFileName(String name, int handle) {
        String fileName = name == null ? "" : name.trim();
        if (fileName.isEmpty()) {
            fileName = "object_" + Integer.toHexString(handle);
        }
        fileName = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (fileName.equals(".") || fileName.equals("..")) {
            fileName = "object_" + Integer.toHexString(handle);
        }
        return fileName;
    }

    private void clearQueue() {
        synchronized (queue) {
            for (QueuedDownload q : queue) {
                DownloadState state = states.get(q.file.handle);
                if (state != null && state.state == DL_QUEUED) {
                    state.state = DL_NONE;
                }
            }
            queue.clear();
        }
        renderFiles();
        statusLabel.setText("Очередь очищена");
        updateButtons();
    }

    private void stopWorkerAndClearQueue() {
        synchronized (queue) {
            queue.clear();
        }
    }

    private static final class DownloadState {
        int state = DL_NONE;
        long received;
        long total;
        String error;
    }

    private static final class QueuedDownload {
        final PtpClient.PtpObject file;
        final File dir;

        QueuedDownload(PtpClient.PtpObject file, File dir) {
            this.file = file;
            this.dir = dir;
        }
    }

    private final class StatusRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus,
                    row, column);
            if (!isSelected) {
                c.setForeground(Color.BLACK);
                if (column == 3) {
                    if (row >= 0 && row < files.size()) {
                        DownloadState state = states.get(files.get(row).handle);
                        if (state != null) {
                            if (state.state == DL_SAVED) c.setForeground(new Color(0, 128, 0));
                            else if (state.state == DL_ERROR) c.setForeground(new Color(180, 0, 0));
                            else if (state.state == DL_DOWNLOADING) c.setForeground(new Color(0, 80, 180));
                        }
                    }
                }
            }
            return c;
        }
    }
}
