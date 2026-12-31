package ru.miacomsoft.nikon;

/** Human-readable descriptions for the PTP response codes seen on KeyMission. */
public final class PtpErrors {
    private PtpErrors() {
    }

    public static String friendly(Throwable error) {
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
}
