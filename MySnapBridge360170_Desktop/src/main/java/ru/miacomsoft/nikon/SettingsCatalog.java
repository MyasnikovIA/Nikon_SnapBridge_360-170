package ru.miacomsoft.nikon;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Titles, groups and value labels mirrored from the Android application. */
public final class SettingsCatalog {
    public static final int GROUP_SHOOT = 0;
    public static final int GROUP_DATE = 1;
    public static final int GROUP_COMMENT = 2;
    public static final int GROUP_NETWORK = 3;
    public static final int GROUP_OTHER = 4;

    public static final String[] GROUP_TITLES = {
            "── Параметры съёмки ──",
            "── Дата и время ──",
            "── Комментарии и копирайт ──",
            "── Wi-Fi и сетевые настройки ──",
            "── Прочие PTP-свойства ──"
    };

    public static final int[] EXTRA_PROPERTY_IDS = {
            20481, 20485, 20494, 20495, 20496, 20497, 20499, 20511,
            53341, 53408, 53418, 53504, 53666, 53668, 53745,
            54019, 54020, 54036, 54049, 54050, 54051, 54052, 54053, 54054,
            54055, 54056, 54057, 54064, 54072, 54073, 54080, 54081, 54082,
            54083, 54085, 54088, 54089, 54279, 57170, 57171, 57172, 57187, 57188
    };

    public static final class Special {
        public final int property;
        public final String title;
        public final int fallbackType;
        public final long[] values;
        public final String[] labels;
        public final boolean remoteConnection;

        Special(int property, String title, int fallbackType, long[] values,
                String[] labels, boolean remoteConnection) {
            this.property = property;
            this.title = title;
            this.fallbackType = fallbackType;
            this.values = values;
            this.labels = labels;
            this.remoteConnection = remoteConnection;
        }
    }

    public static final List<Special> SPECIALS = List.of(
            new Special(54084, "Выбрать подключение", 2, new long[]{0, 1},
                    new String[]{"Камера и смарт-устр.", "Камера и ДУ"}, true),
            new Special(54094, "Удалённая кнопка \"Fn\"", 2, new long[]{0, 1},
                    new String[]{"Добав. тег выделения", "Добав. замедл. съёмку"}, false),
            new Special(54048, "Настройка звука", 2, new long[]{3, 2, 1, 0},
                    new String[]{"Громко", "Нормально", "Тихо", "Выкл."}, false),
            new Special(54065, "Авто выкл.", 4, new long[]{20, 50, 300, 600, 3000},
                    new String[]{"2 секунды", "5 секунд", "30 секунд", "1 минута", "5 минут"}, false),
            new Special(54041, "Перевернуть по вертикали", 2, new long[]{1, 0},
                    new String[]{"Да", "Нет"}, false),
            new Special(54066, "Яркость светодиода", 2, new long[]{30, 20, 10, 0},
                    new String[]{"Высокая", "Средний", "Низкая", "Выкл."}, false),
            new Special(54067, "Зарядка от ПК", 2, new long[]{1, 0},
                    new String[]{"Авто", "Выкл."}, false),
            new Special(54095, "Язык/Language", 2,
                    new long[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10},
                    new String[]{"日本語", "English", "Deutsch", "Français", "Español",
                            "简体中文", "繁體中文", "Nederlands", "Italiano", "한글", "Русский"}, false),
            new Special(54068, "Данные о местополож.", 2, new long[]{0, 1},
                    new String[]{"Нет", "Да"}, false),
            new Special(54090, "Просмотр снимка", 2, new long[]{0, 1},
                    new String[]{"Нет", "Да"}, false),
            new Special(54092, "Информация о фото", 2, new long[]{0, 1, 2, 3},
                    new String[]{"Скрыть", "Авто", "Показать", "Кадр видео+авто"}, false),
            new Special(57189, "Управление", 2, new long[]{0, 1},
                    new String[]{"Выключить", "Включить"}, false),
            new Special(57190, "Автоматическое выключение экрана", 4,
                    new long[]{0, 100, 300, 600, 3000},
                    new String[]{"Выкл.", "10 секунд", "30 секунд", "1 минута", "5 минут"}, false),
            new Special(54069, "Фотографии", 2, new long[]{0, 1},
                    new String[]{"Нет", "Да"}, false),
            new Special(54096, "Парам. автоотпр. сним.", 2, new long[]{0, 1, 2, 3},
                    new String[]{"Нет", "Покадровый", "Непрерывный", "Все"}, false),
            new Special(54086, "Сетевое подключение", 2, new long[]{0, 1},
                    new String[]{"Выключить", "Включить"}, false),
            new Special(54087, "Отсылать при выкл.", 2, new long[]{0, 1},
                    new String[]{"Нет", "Да"}, false)
    );

    private SettingsCatalog() {
    }

    public static List<Integer> allKnownPropertyIds() {
        List<Integer> ids = new ArrayList<>();
        for (int id : EXTRA_PROPERTY_IDS) ids.add(id);
        for (Special s : SPECIALS) ids.add(s.property);
        return ids;
    }

    public static Special specialFor(int property) {
        for (Special s : SPECIALS) {
            if (s.property == property) return s;
        }
        return null;
    }

    public static boolean isSpecial(int property) {
        return specialFor(property) != null;
    }

    public static int groupFor(int property) {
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

    public static String titleFor(int property) {
        switch (property) {
            case 20485: return "Баланс белого";
            case 20496: return "Поправка экспозиции";
            case 20497: return "Дата и время";
            case 20499: return "Режим фотосъемки";
            case 20511: return "Владелец авторских прав";
            case 53408: return "Параметры видео";
            case 53418: return "Подавл. шумов от ветра";
            case 54020: return "Режим видео";
            case 54036: return "Электронный VR";
            case 54049: return "Сюжетный режим";
            case 54050: return "Скорость замедл. видео";
            case 54051: return "Длительность цикличной съемки";
            case 54052: return "Интервал цейтраферной съемки";
            case 54053: return "NTSC/PAL";
            case 54054: return "Размер изображения";
            case 54055: return "Активный D-Lighting";
            case 54056: return "Параметры цвета";
            case 54057: return "Синхрон. со смарт-устр.";
            case 54064: return "Формат даты";
            case 54072: return "SSID Wi-Fi";
            case 54073: return "Защита Wi-Fi";
            case 54080: return "Пароль Wi-Fi";
            case 54081: return "Канал Wi-Fi";
            case 54082: return "DHCP-сервер";
            case 54083: return "Маска подсети";
            case 54085: return "Автоспуск";
            case 54088: return "Длительность видео+фото";
            case 54089: return "Блокировка только АЭ";
            case 57170: return "Копирайт";
            case 57171: return "Добавлять комментарий";
            case 57172: return "Комментарий";
            case 57187: return "Меню парам. сети";
            case 57188: return "Фотограф (копирайт)";
            default:
                Special s = specialFor(property);
                if (s != null) return s.title;
                return String.format(Locale.US, "PTP 0x%04X", property);
        }
    }

    public static String valueLabel(int property, long value) {
        Special special = specialFor(property);
        if (special != null) {
            return labelFrom(value, special.values, special.labels);
        }
        switch (property) {
            case 53408:
                return labelFrom(value,
                        new long[]{10, 20, 30, 40, 50, 60, 70, 80, 90, 100},
                        new String[]{
                                "320/240p (NTSC) / 320/200p (PAL)",
                                "640/120p (NTSC) / 640/100p (PAL)",
                                "HS 720/8×", "960/30p (NTSC) / 960/25p (PAL)",
                                "HS 1080/4×", "1080/60p (NTSC) / 1080/50p (PAL)",
                                "1080/30p (NTSC) / 1080/25p (PAL)", "1920/24p",
                                "2160/24p", "2160/30p (NTSC) / 2160/25p (PAL)"});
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
                        new long[]{2000, 1666, 1333, 1000, 666, 333, 0, -333, -666,
                                -1000, -1333, -1666, -2000},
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
}
