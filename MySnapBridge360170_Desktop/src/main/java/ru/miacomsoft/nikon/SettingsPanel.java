package ru.miacomsoft.nikon;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** All supported PTP properties, with the same grouping and value labels as Android. */
public final class SettingsPanel extends JPanel {
    private final AppFrame app;
    private final JTable table;
    private final SettingsTableModel model = new SettingsTableModel();
    private final DefaultTableCellRenderer renderer = new SettingsRenderer();
    private final JLabel statusLabel = new JLabel("Не подключено");
    private final JButton reloadButton = new JButton("Обновить");
    private final JButton syncTimeButton = new JButton("Синхронизировать время");
    private final JButton remoteButton = new JButton("Подключить пульт ML-L6");
    private final JButton formatButton = new JButton("Форматировать карту");
    private final List<Entry> entries = new ArrayList<>();
    private final Map<Integer, PtpClient.DeviceProperty> descriptors = new HashMap<>();
    private final Map<Integer, Integer> types = new HashMap<>();
    private final Map<Integer, String> values = new HashMap<>();
    private final Set<Integer> hidden = new HashSet<>();
    private boolean loading;
    private boolean loaded;
    private boolean formatting;

    public SettingsPanel(AppFrame app) {
        this.app = app;
        setLayout(new BorderLayout(6, 6));
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        toolbar.add(reloadButton);
        toolbar.add(syncTimeButton);
        toolbar.add(remoteButton);
        toolbar.add(formatButton);

        table = new JTable(model);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setRowHeight(24);
        table.getColumnModel().getColumn(0).setPreferredWidth(350);
        table.getColumnModel().getColumn(1).setPreferredWidth(520);
        table.setDefaultRenderer(Object.class, renderer);
        table.setToolTipText("Двойной клик по строке — изменить значение");
        JScrollPane scroll = new JScrollPane(table);

        JLabel hint = new JLabel("Значения записываются в камеру сразу. "
                + "Изменение сетевых параметров может разорвать PTP-подключение.");
        statusLabel.setBorder(BorderFactory.createEmptyBorder(4, 0, 0, 0));

        add(toolbar, BorderLayout.NORTH);
        add(scroll, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(statusLabel, BorderLayout.NORTH);
        bottom.add(hint, BorderLayout.SOUTH);
        add(bottom, BorderLayout.SOUTH);

        reloadButton.addActionListener(e -> loadSettings(true));
        syncTimeButton.addActionListener(e -> syncClock());
        remoteButton.addActionListener(e -> confirmRemote());
        formatButton.addActionListener(e -> confirmFormat());
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    int row = table.rowAtPoint(e.getPoint());
                    if (row >= 0) editEntry(row);
                }
            }
        });
        updateButtons();
    }

    public void onConnected() {
        loaded = false;
        entries.clear();
        descriptors.clear();
        types.clear();
        values.clear();
        hidden.clear();
        model.setEntries(entries);
        statusLabel.setText("PTP подключён");
        updateButtons();
    }

    public void onDisconnected() {
        loaded = false;
        loading = false;
        formatting = false;
        entries.clear();
        descriptors.clear();
        types.clear();
        values.clear();
        hidden.clear();
        model.setEntries(entries);
        statusLabel.setText("Не подключено");
        updateButtons();
    }

    public void onShown() {
        if (app.isConnected() && !loaded && !loading) {
            loadSettings(false);
        }
        updateButtons();
    }

    private void updateButtons() {
        boolean connected = app.isConnected();
        boolean busy = loading || formatting;
        reloadButton.setEnabled(connected && !busy);
        syncTimeButton.setEnabled(connected && !busy);
        remoteButton.setEnabled(connected && !busy);
        formatButton.setEnabled(connected && !busy);
    }

    private void loadSettings(boolean force) {
        if (loading) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        if (loaded && !force) return;
        loading = true;
        updateButtons();
        statusLabel.setText("Чтение свойств камеры…");
        final PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            LinkedHashSet<Integer> ids = new LinkedHashSet<>();
            for (int id : session.getSupportedProperties()) ids.add(id);
            for (int id : SettingsCatalog.EXTRA_PROPERTY_IDS) ids.add(id);
            for (SettingsCatalog.Special special : SettingsCatalog.SPECIALS) ids.add(special.property);

            Map<Integer, SettingValue> read = new LinkedHashMap<>();
            Map<Integer, PtpClient.DeviceProperty> readDescriptors = new HashMap<>();
            Map<Integer, Integer> readTypes = new HashMap<>();
            Map<Integer, String> readValues = new HashMap<>();
            Set<Integer> readHidden = new HashSet<>();
            for (int id : ids) {
                SettingsCatalog.Special special = SettingsCatalog.specialFor(id);
                PtpClient.DeviceProperty descriptor = null;
                try {
                    descriptor = session.getDeviceProperty(id);
                } catch (Throwable ignored) {
                }
                int type = special != null ? special.fallbackType : 0;
                String shown = null;
                if (special != null) {
                    if (descriptor != null) type = descriptor.dataType;
                    try {
                        byte[] raw = session.getPropertyValue(id);
                        long value = PtpClient.decodeValue(raw, type);
                        shown = SettingsCatalog.valueLabel(id, value);
                    } catch (Throwable t) {
                        readHidden.add(id);
                        continue;
                    }
                } else {
                    if (descriptor == null) {
                        readHidden.add(id);
                        continue;
                    }
                    type = descriptor.dataType;
                    shown = describeDescriptor(id, descriptor);
                }
                read.put(id, new SettingValue(id, SettingsCatalog.titleFor(id),
                        SettingsCatalog.groupFor(id), special, type, shown, descriptor));
                if (descriptor != null) readDescriptors.put(id, descriptor);
                readTypes.put(id, type);
                readValues.put(id, shown);
            }

            Map<Integer, List<SettingValue>> groups = new LinkedHashMap<>();
            for (int g = 0; g < SettingsCatalog.GROUP_TITLES.length; g++) {
                groups.put(g, new ArrayList<>());
            }
            for (SettingValue value : read.values()) {
                groups.get(value.group).add(value);
            }
            List<Entry> built = new ArrayList<>();
            for (int g = 0; g < SettingsCatalog.GROUP_TITLES.length; g++) {
                List<SettingValue> list = groups.get(g);
                if (list.isEmpty()) continue;
                Entry header = new Entry();
                header.header = true;
                header.title = SettingsCatalog.GROUP_TITLES[g];
                header.property = 0;
                built.add(header);
                for (SettingValue value : list) {
                    Entry entry = new Entry();
                    entry.property = value.property;
                    entry.title = value.title;
                    entry.group = value.group;
                    entry.special = value.special;
                    entry.descriptor = value.descriptor;
                    entry.type = value.type;
                    entry.shown = value.shown;
                    built.add(entry);
                }
            }
            final List<Entry> result = built;
            final int count = read.size();
            SwingUtilities.invokeLater(() -> {
                loading = false;
                loaded = true;
                entries.clear();
                entries.addAll(result);
                descriptors.clear();
                descriptors.putAll(readDescriptors);
                types.clear();
                types.putAll(readTypes);
                values.clear();
                values.putAll(readValues);
                hidden.clear();
                hidden.addAll(readHidden);
                model.setEntries(entries);
                updateButtons();
                statusLabel.setText("Прочитано свойств: " + count + " (недоступно: " + hidden.size() + ")");
            });
        });
    }

    private static String describeDescriptor(int property, PtpClient.DeviceProperty descriptor) {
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
            return SettingsCatalog.valueLabel(property, value);
        } catch (Throwable t) {
            return "—";
        }
    }

    private static String decodePtpString(byte[] bytes) {
        if (bytes == null) return "";
        String text = new String(bytes, StandardCharsets.UTF_16LE);
        int nul = text.indexOf('\0');
        if (nul >= 0) text = text.substring(0, nul);
        return text;
    }

    private void editEntry(int row) {
        if (row < 0 || row >= entries.size()) return;
        Entry entry = entries.get(row);
        if (entry.header) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        if (entry.property <= 0) return;
        if (entry.special != null) {
            editSpecial(entry);
            return;
        }
        PtpClient.DeviceProperty descriptor = descriptors.get(entry.property);
        if (descriptor == null) {
            descriptor = entry.descriptor;
        }
        if (descriptor == null) {
            statusLabel.setText("Нет описания свойства " + entry.title);
            return;
        }
        if (descriptor.getSet == 0) {
            JOptionPane.showMessageDialog(this,
                    "Только чтение\nТекущее значение: " + describeDescriptor(entry.property, descriptor),
                    entry.title, JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (entry.property == 20497) {
            editDate(entry, descriptor);
            return;
        }
        if (descriptor.formFlag == 2 && descriptor.enumValues != null
                && !descriptor.enumValues.isEmpty()) {
            editEnum(entry, descriptor);
        } else if (descriptor.dataType == 0xFFFF) {
            editString(entry, descriptor);
        } else {
            editNumber(entry, descriptor);
        }
    }

    private void editSpecial(Entry entry) {
        SettingsCatalog.Special special = entry.special;
        String initial = valueLabelFor(entry.property, special);
        Object choice = JOptionPane.showInputDialog(this, "Выберите значение", entry.title,
                JOptionPane.QUESTION_MESSAGE, null, special.labels, initial);
        if (choice == null) return;
        int index = -1;
        for (int i = 0; i < special.labels.length; i++) {
            if (special.labels[i].equals(choice)) {
                index = i;
                break;
            }
        }
        if (index < 0) return;
        long value = special.values[index];
        if (special.remoteConnection && value == 1) {
            int ok = JOptionPane.showConfirmDialog(this,
                    "Вы сможете управлять камерой с пульта, но не с компьютера. Продолжить?\n\n"
                            + "Чтобы восстановить управление с компьютера, нажмите и удерживайте "
                            + "кнопку Fn на пульте дистанционного управления.",
                    "Подключение к пульту ДУ", JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (ok != JOptionPane.OK_OPTION) return;
        }
        if (confirmNetworkWarning(entry.property)) return;
        int type = types.getOrDefault(entry.property, special.fallbackType);
        writeProperty(entry, PtpClient.encodeValue(value, type));
    }

    private String valueLabelFor(int property, SettingsCatalog.Special special) {
        String current = values.get(property);
        if (current != null) return current;
        return special.labels.length == 0 ? null : special.labels[0];
    }

    private void editEnum(Entry entry, PtpClient.DeviceProperty descriptor) {
        int count = descriptor.enumValues.size();
        String[] labels = new String[count];
        long[] enumValues = new long[count];
        String currentLabel = values.get(entry.property);
        for (int i = 0; i < count; i++) {
            byte[] raw = descriptor.enumValues.get(i);
            try {
                if (descriptor.dataType == 0xFFFF) {
                    labels[i] = decodePtpString(raw);
                } else {
                    enumValues[i] = PtpClient.decodeValue(raw, descriptor.dataType);
                    labels[i] = SettingsCatalog.valueLabel(entry.property, enumValues[i]);
                }
            } catch (Throwable t) {
                labels[i] = "?";
            }
            if (labels[i] == null || labels[i].isEmpty()) labels[i] = String.valueOf(enumValues[i]);
        }
        Object choice = JOptionPane.showInputDialog(this, "Выберите значение", entry.title,
                JOptionPane.QUESTION_MESSAGE, null, labels, currentLabel);
        if (choice == null) return;
        int index = -1;
        for (int i = 0; i < labels.length; i++) {
            if (labels[i].equals(choice)) {
                index = i;
                break;
            }
        }
        if (index < 0) return;
        if (confirmNetworkWarning(entry.property)) return;
        if (descriptor.dataType == 0xFFFF) {
            writeProperty(entry, PtpClient.encodeStringValue(labels[index]));
        } else {
            writeProperty(entry, PtpClient.encodeValue(enumValues[index], descriptor.dataType));
        }
    }

    private void editString(Entry entry, PtpClient.DeviceProperty descriptor) {
        String current = decodePtpString(descriptor.currentValue);
        boolean password = entry.property == 54080;
        JTextField input;
        if (password) {
            input = new JPasswordField(current);
        } else {
            input = new JTextField(current);
        }
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.add(new JLabel(password ? "Новый пароль Wi-Fi" : "Введите строку (до 254 символов)"),
                BorderLayout.NORTH);
        panel.add(input, BorderLayout.CENTER);
        if (confirmNetworkWarning(entry.property)) return;
        int ok = JOptionPane.showConfirmDialog(this, panel, entry.title,
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        writeProperty(entry, PtpClient.encodeStringValue(input.getText()));
    }

    private void editNumber(Entry entry, PtpClient.DeviceProperty descriptor) {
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
        String hint = min != null && max != null
                ? "Введите число: от " + min + " до " + max
                + (step != null && step != 0 ? ", шаг " + step : "")
                : "Введите число (тип PTP " + descriptor.dataType + ")";
        while (true) {
            String text = JOptionPane.showInputDialog(this,
                    "Текущее значение: " + describeDescriptor(entry.property, descriptor)
                            + "\n" + hint,
                    entry.title, JOptionPane.QUESTION_MESSAGE);
            if (text == null) return;
            long value;
            try {
                value = Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                JOptionPane.showMessageDialog(this, "Введите число", entry.title,
                        JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (min != null && value < min) {
                JOptionPane.showMessageDialog(this, "Минимум: " + min, entry.title,
                        JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (max != null && value > max) {
                JOptionPane.showMessageDialog(this, "Максимум: " + max, entry.title,
                        JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (step != null && step > 0 && min != null && (value - min) % step != 0) {
                JOptionPane.showMessageDialog(this, "Шаг изменения: " + step, entry.title,
                        JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (confirmNetworkWarning(entry.property)) return;
            writeProperty(entry, PtpClient.encodeValue(value, descriptor.dataType));
            return;
        }
    }

    private void editDate(Entry entry, PtpClient.DeviceProperty descriptor) {
        String current = decodePtpString(descriptor.currentValue);
        Object[] options = {"Сейчас (с ПК)", "Вручную", "Отмена"};
        int choice = JOptionPane.showOptionDialog(this,
                "Текущее значение: " + current
                        + "\n\nУстановить текущее время компьютера или ввести вручную?"
                        + "\nРучной формат: YYYYMMDDTHHMMSS",
                entry.title, JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
                options, options[0]);
        if (choice == 0) {
            String now = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).format(new Date());
            writeProperty(entry, PtpClient.encodeStringValue(now));
        } else if (choice == 1) {
            String text = JOptionPane.showInputDialog(this,
                    "Формат: YYYYMMDDTHHMMSS", current);
            if (text != null) {
                writeProperty(entry, PtpClient.encodeStringValue(text.trim()));
            }
        }
    }

    private boolean confirmNetworkWarning(int property) {
        if (SettingsCatalog.groupFor(property) != SettingsCatalog.GROUP_NETWORK) return false;
        int ok = JOptionPane.showConfirmDialog(this,
                "Изменение сетевого параметра может разорвать текущее подключение к камере. Продолжить?",
                "Сетевая настройка", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        return ok != JOptionPane.OK_OPTION;
    }

    private void writeProperty(Entry entry, byte[] value) {
        if (entry == null) return;
        statusLabel.setText("Сохранение " + entry.title + "…");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            Throwable failure = null;
            PtpClient.DeviceProperty newDescriptor = null;
            String shown = null;
            try {
                session.setPropertyValue(entry.property, value);
                try {
                    newDescriptor = session.getDeviceProperty(entry.property);
                } catch (Throwable ignored) {
                }
                if (entry.special != null) {
                    byte[] raw = session.getPropertyValue(entry.property);
                    int type = types.getOrDefault(entry.property, entry.special.fallbackType);
                    long current = PtpClient.decodeValue(raw, type);
                    shown = SettingsCatalog.valueLabel(entry.property, current);
                } else if (newDescriptor != null) {
                    shown = describeDescriptor(entry.property, newDescriptor);
                } else {
                    byte[] raw = session.getPropertyValue(entry.property);
                    int type = types.getOrDefault(entry.property, entry.type);
                    long current = PtpClient.decodeValue(raw, type);
                    shown = SettingsCatalog.valueLabel(entry.property, current);
                }
            } catch (Throwable t) {
                failure = t;
            }
            final Throwable error = failure;
            final PtpClient.DeviceProperty descriptor = newDescriptor;
            final String finalShown = shown;
            SwingUtilities.invokeLater(() -> {
                if (error != null) {
                    statusLabel.setText("Ошибка сохранения " + entry.title + ": "
                            + PtpErrors.friendly(error));
                    return;
                }
                if (descriptor != null) {
                    descriptors.put(entry.property, descriptor);
                    entry.descriptor = descriptor;
                }
                if (finalShown != null) {
                    values.put(entry.property, finalShown);
                    entry.shown = finalShown;
                }
                hidden.remove(entry.property);
                statusLabel.setText("Сохранено: " + entry.title
                        + (finalShown == null ? "" : " = " + finalShown));
                model.fireTableDataChanged();
            });
        });
    }

    private void syncClock() {
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        String now = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).format(new Date());
        Entry entry = null;
        for (Entry e : entries) {
            if (!e.header && e.property == 20497) {
                entry = e;
                break;
            }
        }
        if (entry == null) {
            // Even if the row was hidden, try the raw property.
            final PtpClient session = app.getSession();
            app.getExecutor().execute(() -> {
                try {
                    session.setPropertyValue(20497, PtpClient.encodeStringValue(now));
                    SwingUtilities.invokeLater(() -> statusLabel.setText("Время камеры установлено: " + now));
                } catch (Throwable t) {
                    SwingUtilities.invokeLater(() -> statusLabel.setText(
                            "Ошибка установки времени: " + PtpErrors.friendly(t)));
                }
            });
            return;
        }
        writeProperty(entry, PtpClient.encodeStringValue(now));
    }

    private void confirmRemote() {
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        int ok = JOptionPane.showConfirmDialog(this,
                "Подключить камеру к пульту ML-L6?\n\n"
                        + "Вы сможете управлять камерой с пульта, но не с компьютера.\n"
                        + "Для восстановления управления с компьютера нажмите и удерживайте "
                        + "кнопку Fn на пульте.",
                "Подключить пульт", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        statusLabel.setText("Регистрация пульта…");
        app.getExecutor().execute(() -> {
            try {
                app.getSession().registerRemote();
                SwingUtilities.invokeLater(() -> {
                    statusLabel.setText("Пульт зарегистрирован");
                    JOptionPane.showMessageDialog(this,
                            "Удерживайте кнопку питания на пульте управления 3 секунды.\n\n"
                                    + "Если пульт не подключается, выберите «Камера и ДУ» "
                                    + "в свойстве «Выбрать подключение».",
                            "Подключение к пульту", JOptionPane.INFORMATION_MESSAGE);
                });
            } catch (Throwable t) {
                SwingUtilities.invokeLater(() -> statusLabel.setText(
                        "Ошибка подключения пульта: " + PtpErrors.friendly(t)));
            }
        });
    }

    private void confirmFormat() {
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        if (formatting) return;
        if (app.hasActiveDownloads()) {
            statusLabel.setText("Сначала дождитесь окончания скачивания");
            JOptionPane.showMessageDialog(this,
                    "Есть активная очередь скачивания. Дождитесь её завершения перед форматированием.",
                    "Форматирование недоступно", JOptionPane.WARNING_MESSAGE);
            return;
        }
        int ok = JOptionPane.showConfirmDialog(this,
                "Все фотографии и видео на карте памяти камеры будут безвозвратно удалены.\n\n"
                        + "Сначала сохраните нужные файлы на компьютер во вкладке «Файлы».\n"
                        + "Остановите запись видео на камере или пульте.\n\n"
                        + "Форматирование нельзя отменить. Продолжить?",
                "Форматировать карту памяти?",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        formatting = true;
        updateButtons();
        statusLabel.setText("Форматирование карты памяти камеры…");
        app.getExecutor().execute(() -> {
            Throwable failure = null;
            try {
                app.getSession().formatCard();
            } catch (Throwable t) {
                failure = t;
            }
            final Throwable error = failure;
            SwingUtilities.invokeLater(() -> {
                formatting = false;
                updateButtons();
                if (error == null) {
                    loaded = false;
                    entries.clear();
                    model.setEntries(entries);
                    statusLabel.setText("Карта памяти камеры отформатирована");
                    app.onCardFormatted();
                    JOptionPane.showMessageDialog(this,
                            "Все фотографии и видео на карте камеры удалены. Теперь можно снимать новые.",
                            "Карта памяти отформатирована", JOptionPane.INFORMATION_MESSAGE);
                } else {
                    statusLabel.setText("Ошибка форматирования: " + PtpErrors.friendly(error));
                    JOptionPane.showMessageDialog(this,
                            PtpErrors.friendly(error) + "\n\n" + String.valueOf(error),
                            "Форматирование не выполнено", JOptionPane.ERROR_MESSAGE);
                }
            });
        });
    }

    private final class SettingsTableModel extends AbstractTableModel {
        private final String[] columns = {"Параметр", "Значение"};
        private List<Entry> entries = new ArrayList<>();

        void setEntries(List<Entry> entries) {
            this.entries = new ArrayList<>(entries);
            fireTableDataChanged();
        }

        @Override
        public int getRowCount() {
            return entries.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            if (rowIndex < 0 || rowIndex >= entries.size()) return "";
            Entry entry = entries.get(rowIndex);
            if (entry.header) return columnIndex == 0 ? entry.title : "";
            return columnIndex == 0 ? entry.title : entry.shown;
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return false;
        }
    }

    private final class SettingsRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus,
                    row, column);
            if (!isSelected) {
                c.setBackground(Color.WHITE);
                c.setForeground(Color.BLACK);
                if (row >= 0 && row < entries.size() && entries.get(row).header) {
                    c.setBackground(new Color(235, 240, 250));
                    c.setFont(c.getFont().deriveFont(Font.BOLD));
                } else {
                    c.setFont(c.getFont().deriveFont(Font.PLAIN));
                }
            }
            return c;
        }
    }

    private static final class Entry {
        boolean header;
        int property;
        String title;
        int group;
        SettingsCatalog.Special special;
        PtpClient.DeviceProperty descriptor;
        int type;
        String shown;
    }

    private static final class SettingValue {
        final int property;
        final String title;
        final int group;
        final SettingsCatalog.Special special;
        final int type;
        final String shown;
        final PtpClient.DeviceProperty descriptor;

        SettingValue(int property, String title, int group, SettingsCatalog.Special special,
                     int type, String shown, PtpClient.DeviceProperty descriptor) {
            this.property = property;
            this.title = title;
            this.group = group;
            this.special = special;
            this.type = type;
            this.shown = shown;
            this.descriptor = descriptor;
        }
    }
}
