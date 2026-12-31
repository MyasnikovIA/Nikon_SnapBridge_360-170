package ru.miacomsoft.nikon;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Main desktop window. */
public final class AppFrame extends JFrame {
    private final AppConfig config = new AppConfig();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "camera-operations");
        t.setDaemon(true);
        return t;
    });

    private final JTextField hostField = new JTextField(config.host(), 18);
    private final JTextField ssidField = new JTextField(config.ssid(), 18);
    private final JPasswordField wifiPasswordField = new JPasswordField(config.ssidPassword(), 18);
    private final JButton connectButton = new JButton("Подключиться");
    private final JButton wifiButton = new JButton("Подключить Wi-Fi камеры");
    private final JLabel ptpStatusLabel = new JLabel("PTP: не подключено");
    private final JLabel wifiStatusLabel = new JLabel("Wi-Fi: не проверялось");
    private final JLabel cameraInfoLabel = new JLabel("Камера не подключена");
    private final JLabel footerStatus = new JLabel("Готово");
    private final JTabbedPane tabs = new JTabbedPane();
    private final FilesPanel filesPanel;
    private final SettingsPanel settingsPanel;
    private final CapturePanel capturePanel;
    private final JTextArea logArea = new JTextArea(15, 100);
    private final JScrollPane logScroll;
    private final int captureTabIndex;
    private volatile PtpClient session;
    private volatile boolean connecting;
    private int previousTab;
    private boolean changingTabs;

    public AppFrame() {
        super("MySnapBridge360170 Desktop — Nikon KeyMission 360 / 360/170");
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(1000, 700));
        setSize(1280, 860);
        setLocationRelativeTo(null);

        filesPanel = new FilesPanel(this);
        settingsPanel = new SettingsPanel(this);
        capturePanel = new CapturePanel(this);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        logScroll = new JScrollPane(logArea);

        JPanel connection = buildConnectionPanel();
        tabs.addTab("Подключение", connection);
        tabs.addTab("Файлы", filesPanel);
        tabs.addTab("Настройки", settingsPanel);
        tabs.addTab("Съёмка", capturePanel);
        tabs.addTab("Журнал", logScroll);
        captureTabIndex = 3;
        previousTab = tabs.getSelectedIndex();
        tabs.addChangeListener(e -> onTabChanged());

        setLayout(new BorderLayout());
        add(tabs, BorderLayout.CENTER);
        JPanel footer = new JPanel(new BorderLayout());
        footer.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        footer.add(footerStatus, BorderLayout.WEST);
        add(footer, BorderLayout.SOUTH);

        connectButton.addActionListener(e -> {
            if (session != null) disconnect();
            else connect();
        });
        wifiButton.addActionListener(e -> connectWifi());
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                shutdown();
            }
        });
        setJMenuBar(buildMenuBar());
        updateConnectionUi();
        updateButtons();
    }

    private JPanel buildConnectionPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        JLabel title = new JLabel("Nikon KeyMission 360 / SnapBridge 360/170");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 20f));
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(title);
        panel.add(Box.createVerticalStrut(6));
        JLabel sub = new JLabel("Управление камерой по Wi-Fi через PTP/IP (порт 15740), "
                + "как в Android-приложении.");
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(sub);
        panel.add(Box.createVerticalStrut(14));

        JPanel wifi = new JPanel(new GridBagLayout());
        wifi.setBorder(BorderFactory.createTitledBorder("Wi-Fi камеры"));
        wifi.setAlignmentX(Component.LEFT_ALIGNMENT);
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.anchor = GridBagConstraints.WEST;
        c.gridx = 0;
        c.gridy = 0;
        wifi.add(new JLabel("SSID:"), c);
        c.gridx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.weightx = 1;
        wifi.add(ssidField, c);
        c.gridx = 0;
        c.gridy = 1;
        c.fill = GridBagConstraints.NONE;
        c.weightx = 0;
        wifi.add(new JLabel("Пароль:"), c);
        c.gridx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.weightx = 1;
        wifi.add(wifiPasswordField, c);
        c.gridx = 0;
        c.gridy = 2;
        c.gridwidth = 2;
        c.fill = GridBagConstraints.HORIZONTAL;
        wifi.add(wifiButton, c);
        c.gridy = 3;
        wifi.add(wifiStatusLabel, c);
        panel.add(wifi);
        panel.add(Box.createVerticalStrut(8));
        JLabel wifiHint = new JLabel("<html>ПК подключается Wi-Fi-адаптером к точке доступа камеры. "
                + "Если сеть камеры не видна, включите камеру и при необходимости запустите "
                + "SnapBridge 360/170 на телефоне (BLE включает Wi-Fi камеры). "
                + "Пароль по умолчанию для KeyMission — NikonKeyMission.</html>");
        wifiHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(wifiHint);
        panel.add(Box.createVerticalStrut(14));

        JPanel ptp = new JPanel(new GridBagLayout());
        ptp.setBorder(BorderFactory.createTitledBorder("PTP/IP"));
        ptp.setAlignmentX(Component.LEFT_ALIGNMENT);
        GridBagConstraints p = new GridBagConstraints();
        p.insets = new Insets(4, 4, 4, 4);
        p.anchor = GridBagConstraints.WEST;
        p.gridx = 0;
        p.gridy = 0;
        ptp.add(new JLabel("Адрес камеры:"), p);
        p.gridx = 1;
        p.fill = GridBagConstraints.HORIZONTAL;
        p.weightx = 1;
        ptp.add(hostField, p);
        p.gridx = 2;
        p.weightx = 0;
        p.fill = GridBagConstraints.NONE;
        ptp.add(new JLabel("порт 15740"), p);
        p.gridx = 0;
        p.gridy = 1;
        p.gridwidth = 3;
        p.fill = GridBagConstraints.HORIZONTAL;
        ptp.add(connectButton, p);
        p.gridy = 2;
        ptp.add(ptpStatusLabel, p);
        p.gridy = 3;
        ptp.add(cameraInfoLabel, p);
        panel.add(ptp);
        panel.add(Box.createVerticalStrut(8));
        JLabel ptpHint = new JLabel("<html>Для KeyMission адрес камеры в её сети обычно "
                + "192.168.0.10. PTP работает только после подключения Wi-Fi к камере. "
                + "Кнопка «Подключиться» выполняет handshake, GetDeviceInfo и OpenSession.</html>");
        ptpHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(ptpHint);
        panel.add(Box.createVerticalStrut(12));

        JLabel bleNote = new JLabel("<html><b>Bluetooth:</b> BLE LSS-сопряжение и включение Wi-Fi "
                + "камеры остаются за SnapBridge/android-приложением. Десктопный клиент работает "
                + "по Wi-Fi/PTP; при уже включённой точке доступа камеры телефон не нужен.</html>");
        bleNote.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(bleNote);
        panel.add(Box.createVerticalGlue());
        return panel;
    }

    private JMenuBar buildMenuBar() {
        JMenuBar bar = new JMenuBar();
        JMenu file = new JMenu("Файл");
        JMenuItem exit = new JMenuItem("Выход");
        exit.addActionListener(e -> shutdown());
        file.add(exit);
        bar.add(file);

        JMenu camera = new JMenu("Камера");
        JMenuItem connect = new JMenuItem("Подключиться / отключиться");
        connect.addActionListener(e -> {
            if (session != null) disconnect();
            else connect();
        });
        camera.add(connect);
        JMenuItem wifi = new JMenuItem("Подключить Wi-Fi камеры");
        wifi.addActionListener(e -> tabs.setSelectedIndex(0));
        camera.add(wifi);
        JMenuItem formats = new JMenuItem("Форматировать карту памяти");
        formats.addActionListener(e -> tabs.setSelectedIndex(2));
        camera.add(formats);
        bar.add(camera);

        JMenu help = new JMenu("Справка");
        JMenuItem about = new JMenuItem("О программе");
        about.addActionListener(e -> JOptionPane.showMessageDialog(this,
                "MySnapBridge360170 Desktop\n\n"
                        + "PTP/IP-клиент и GUI для Nikon KeyMission 360 / SnapBridge 360/170.\n"
                        + "Порт камеры: 15740. Wi-Fi SSID по умолчанию: " + AppConfig.DEFAULT_SSID,
                "О программе", JOptionPane.INFORMATION_MESSAGE));
        help.add(about);
        bar.add(help);
        return bar;
    }

    public AppConfig getConfig() {
        return config;
    }

    public ExecutorService getExecutor() {
        return executor;
    }

    public PtpClient getSession() {
        return session;
    }

    public boolean isConnected() {
        PtpClient s = session;
        return s != null && s.isConnected();
    }

    public boolean hasActiveDownloads() {
        return filesPanel.hasActiveDownloads();
    }

    public void onPhotoTaken() {
        filesPanel.markStale();
    }

    public void onCardFormatted() {
        filesPanel.afterFormat();
        // If capture was somehow active, stop using the old storage state.
        if (tabs.getSelectedIndex() == captureTabIndex) {
            capturePanel.onHidden();
            capturePanel.onShown();
        }
    }

    public void log(String message) {
        if (message == null) return;
        String line = "[" + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date())
                + "] " + message + "\n";
        SwingUtilities.invokeLater(() -> {
            logArea.append(line);
            if (logArea.getDocument().getLength() > 200000) {
                try {
                    logArea.replaceRange("", 0, 20000);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void setFooter(String text) {
        SwingUtilities.invokeLater(() -> footerStatus.setText(text));
    }

    private void connectWifi() {
        config.setSsid(ssidField.getText());
        config.setSsidPassword(new String(wifiPasswordField.getPassword()));
        config.flush();
        wifiButton.setEnabled(false);
        wifiStatusLabel.setText("Wi-Fi: подключение к " + config.ssid() + "…");
        log("Wi-Fi: подключение к " + config.ssid());
        Thread thread = new Thread(() -> {
            boolean ok = WifiConnector.connect(config.ssid(), config.ssidPassword(),
                    this::log);
            SwingUtilities.invokeLater(() -> {
                updateConnectionUi();
                wifiStatusLabel.setText(ok ? "Wi-Fi: подключено к " + config.ssid()
                        : "Wi-Fi: не удалось подключиться к " + config.ssid());
                setFooter(ok ? "Wi-Fi камеры подключено" : "Wi-Fi камеры не подключено");
                if (ok) {
                    log("Wi-Fi готово; теперь нажмите «Подключиться»");
                }
            });
        }, "wifi-connect");
        thread.setDaemon(true);
        thread.start();
    }

    private void connect() {
        if (connecting) return;
        String host = hostField.getText().trim();
        if (host.isEmpty()) {
            ptpStatusLabel.setText("Укажите адрес камеры");
            return;
        }
        config.setHost(host);
        config.setSsid(ssidField.getText());
        config.setSsidPassword(new String(wifiPasswordField.getPassword()));
        config.flush();
        if (session != null) {
            disconnect();
        }
        connecting = true;
        updateConnectionUi();
        ptpStatusLabel.setText("PTP: подключение к " + host + "…");
        cameraInfoLabel.setText("Камера не подключена");
        log("PTP: подключение к " + host + ":15740");

        final PtpClient[] clientRef = new PtpClient[1];
        PtpClient.Listener listener = new PtpClient.Listener() {
            private boolean current() {
                return session == clientRef[0];
            }

            @Override
            public void onLog(String message) {
                log(message);
            }

            @Override
            public void onStatus(String message) {
                log(message);
                if (current()) {
                    setFooter(message);
                    SwingUtilities.invokeLater(() -> ptpStatusLabel.setText(message));
                }
            }

            @Override
            public void onFinished(boolean success, String message) {
                if (success) return;
                if (!current()) return;
                connecting = false;
                session = null;
                SwingUtilities.invokeLater(() -> {
                    ptpStatusLabel.setText("PTP: " + PtpErrors.friendly(new RuntimeException(message)));
                    cameraInfoLabel.setText("Камера не подключена");
                    connectButton.setText("Подключиться");
                    connectButton.setEnabled(true);
                    cameraDisconnectedUi();
                    updateConnectionUi();
                    setFooter("PTP не подключён");
                });
            }

            @Override
            public void onConnected() {
                if (!current()) return;
                connecting = false;
                PtpClient connected = clientRef[0];
                SwingUtilities.invokeLater(() -> {
                    ptpStatusLabel.setText("PTP: подключено");
                    String model = connected.getCameraModel();
                    String serial = connected.getCameraSerial();
                    cameraInfoLabel.setText("Камера: " + (model == null || model.isEmpty() ? "—" : model)
                            + ", SN " + (serial == null || serial.isEmpty() ? "—" : serial));
                    connectButton.setText("Отключиться");
                    connectButton.setEnabled(true);
                    filesPanel.onConnected();
                    settingsPanel.onConnected();
                    capturePanel.onConnected();
                    if (tabs.getSelectedIndex() == 2) settingsPanel.onShown();
                    if (tabs.getSelectedIndex() == captureTabIndex) capturePanel.onShown();
                    if (tabs.getSelectedIndex() == 0) {
                        tabs.setSelectedIndex(1);
                    }
                    setFooter("PTP подключено");
                });
            }
        };
        clientRef[0] = new PtpClient(host, listener, config.workDir(), true);
        session = clientRef[0];
        clientRef[0].start();
    }

    private void disconnect() {
        connecting = false;
        PtpClient old = session;
        session = null;
        if (old != null) {
            Thread closer = new Thread(old::close, "ptp-close");
            closer.setDaemon(true);
            closer.start();
        }
        connectButton.setText("Подключиться");
        connectButton.setEnabled(true);
        ptpStatusLabel.setText("PTP: не подключено");
        cameraInfoLabel.setText("Камера не подключена");
        cameraDisconnectedUi();
        updateConnectionUi();
        setFooter("PTP отключено");
        log("PTP: отключено");
    }

    private void cameraDisconnectedUi() {
        filesPanel.onDisconnected();
        settingsPanel.onDisconnected();
        capturePanel.onDisconnected();
    }

    private void updateConnectionUi() {
        connectButton.setEnabled(!connecting);
        connectButton.setText(session != null && session.isConnected()
                ? "Отключиться" : (connecting ? "Подключение…" : "Подключиться"));
        hostField.setEnabled(!connecting && session == null);
        ssidField.setEnabled(!connecting);
        wifiPasswordField.setEnabled(!connecting);
        wifiButton.setEnabled(!connecting && session == null);
    }

    private void updateButtons() {
        updateConnectionUi();
    }

    private void onTabChanged() {
        if (changingTabs) return;
        int now = tabs.getSelectedIndex();
        if (now == previousTab) return;
        if (previousTab == captureTabIndex) {
            if (capturePanel.isRecording()) {
                int ok = JOptionPane.showConfirmDialog(this,
                        "Идёт запись видео. Остановить запись и перейти на другую вкладку?",
                        "Запись видео", JOptionPane.OK_CANCEL_OPTION,
                        JOptionPane.WARNING_MESSAGE);
                if (ok != JOptionPane.OK_OPTION) {
                    changingTabs = true;
                    tabs.setSelectedIndex(previousTab);
                    changingTabs = false;
                    return;
                }
            }
            capturePanel.onHidden();
        }
        if (now == 1 && isConnected()) filesPanel.onShown();
        if (now == 2 && isConnected()) settingsPanel.onShown();
        if (now == captureTabIndex) capturePanel.onShown();
        previousTab = now;
    }

    private void shutdown() {
        if (capturePanel.isRecording()) {
            int ok = JOptionPane.showConfirmDialog(this,
                    "Идёт запись видео. Остановить запись и выйти?",
                    "Выход", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (ok != JOptionPane.OK_OPTION) return;
        }
        PtpClient old = session;
        session = null;
        config.flush();
        if (old != null) {
            try {
                old.close();
            } catch (Throwable ignored) {
            }
        }
        executor.shutdownNow();
        dispose();
        System.exit(0);
    }
}
