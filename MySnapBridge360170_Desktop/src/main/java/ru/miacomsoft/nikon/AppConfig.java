package ru.miacomsoft.nikon;

import java.io.File;
import java.util.prefs.Preferences;

/** User settings for the desktop client. */
public final class AppConfig {
    public static final String DEFAULT_HOST = "192.168.0.10";
    public static final String DEFAULT_SSID = "KM360_40027363";
    public static final String DEFAULT_SSID_PASSWORD = "NikonKeyMission";

    private final Preferences prefs = Preferences.userNodeForPackage(AppConfig.class);

    public String host() {
        return prefs.get("host", DEFAULT_HOST);
    }

    public void setHost(String host) {
        prefs.put("host", host == null ? DEFAULT_HOST : host.trim());
    }

    public String ssid() {
        return prefs.get("ssid", DEFAULT_SSID);
    }

    public void setSsid(String ssid) {
        prefs.put("ssid", ssid == null ? "" : ssid.trim());
    }

    public String ssidPassword() {
        return prefs.get("ssidPassword", DEFAULT_SSID_PASSWORD);
    }

    public void setSsidPassword(String password) {
        prefs.put("ssidPassword", password == null ? "" : password);
    }

    public static File systemDefaultSaveDir() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) home = ".";
        return new File(new File(home, "Pictures"), "SnapBridge360");
    }

    public File currentSaveDir() {
        return new File(prefs.get("currentSaveDir", systemDefaultSaveDir().getAbsolutePath()));
    }

    public void setCurrentSaveDir(File dir) {
        prefs.put("currentSaveDir", dir.getAbsolutePath());
    }

    public File defaultSaveDir() {
        return new File(prefs.get("defaultSaveDir", systemDefaultSaveDir().getAbsolutePath()));
    }

    public void setDefaultSaveDir(File dir) {
        prefs.put("defaultSaveDir", dir.getAbsolutePath());
    }

    public File workDir() {
        File dir = new File(System.getProperty("user.home", "."), ".mysnapbridge360");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public void flush() {
        try {
            prefs.flush();
        } catch (Exception ignored) {
        }
    }
}
