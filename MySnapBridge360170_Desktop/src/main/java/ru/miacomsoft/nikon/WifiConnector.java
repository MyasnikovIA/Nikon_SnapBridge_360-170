package ru.miacomsoft.nikon;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Joins the PC Wi-Fi adapter to the camera's access point. */
public final class WifiConnector {
    public interface Logger {
        void log(String message);
    }

    private WifiConnector() {
    }

    public static boolean connect(String ssid, String password, Logger logger) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                return connectWindows(ssid, password, logger);
            }
            if (os.contains("linux")) {
                return connectLinux(ssid, password, logger);
            }
            logger.log("Автоматическое подключение Wi-Fi не поддерживается на этой ОС. "
                    + "Подключите сеть " + ssid + " вручную.");
            return false;
        } catch (Exception e) {
            logger.log("Wi-Fi: " + e);
            return false;
        }
    }

    private static boolean connectWindows(String ssid, String password, Logger logger)
            throws Exception {
        File profile = Files.createTempFile("km360-", ".xml").toFile();
        try {
            String auth = password == null || password.isEmpty() ? "open" : "WPA2PSK";
            String encryption = password == null || password.isEmpty() ? "none" : "AES";
            String sharedKey = password == null || password.isEmpty()
                    ? ""
                    : "      <sharedKey>\n"
                    + "        <keyType>passPhrase</keyType>\n"
                    + "        <protected>false</protected>\n"
                    + "        <keyMaterial>" + xml(password) + "</keyMaterial>\n"
                    + "      </sharedKey>\n";
            String xml = "<?xml version=\"1.0\"?>\n"
                    + "<WLANProfile xmlns=\"http://www.microsoft.com/networking/WLAN/profile/v1\">\n"
                    + "  <name>" + xml(ssid) + "</name>\n"
                    + "  <SSIDConfig><SSID><name>" + xml(ssid) + "</name></SSID></SSIDConfig>\n"
                    + "  <connectionType>ESS</connectionType>\n"
                    + "  <connectionMode>manual</connectionMode>\n"
                    + "  <MSM><security><authEncryption>\n"
                    + "    <authentication>" + auth + "</authentication>\n"
                    + "    <encryption>" + encryption + "</encryption>\n"
                    + "    <useOneX>false</useOneX>\n"
                    + "  </authEncryption>\n" + sharedKey
                    + "  </security></MSM>\n"
                    + "</WLANProfile>\n";
            Files.writeString(profile.toPath(), xml);
            logger.log("Wi-Fi: добавляю профиль " + ssid);
            CmdResult add = run(30, "netsh", "wlan", "add", "profile",
                    "filename=" + profile.getAbsolutePath(), "user=current");
            logger.log(add.output.trim());
            if (add.exit != 0) return false;
            List<String> interfaces = interfaces();
            if (interfaces.isEmpty()) interfaces.add("");
            for (String anInterface : interfaces) {
                logger.log("Wi-Fi: пробую интерфейс "
                        + (anInterface.isEmpty() ? "по умолчанию" : anInterface));
                CmdResult connect;
                if (anInterface.isEmpty()) {
                    connect = run(30, "netsh", "wlan", "connect", "name=" + ssid,
                            "ssid=" + ssid);
                } else {
                    connect = run(30, "netsh", "wlan", "connect", "name=" + ssid,
                            "ssid=" + ssid, "interface=" + anInterface);
                }
                logger.log(connect.output.trim());
                if (connect.exit != 0) continue;
                for (int i = 0; i < 8; i++) {
                    Thread.sleep(1000);
                    CmdResult status = run(10, "netsh", "wlan", "show", "interfaces");
                    if (containsSsid(status.output, ssid)) {
                        logger.log("Wi-Fi: подключено к " + ssid);
                        return true;
                    }
                }
            }
            logger.log("Wi-Fi: сеть " + ssid + " не подключилась за 20 секунд");
            return false;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            profile.delete();
        }
    }

    private static List<String> interfaces() throws Exception {
        CmdResult result = run(10, "netsh", "wlan", "show", "interfaces");
        List<String> names = new ArrayList<>();
        for (String line : result.output.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Name") && trimmed.contains(":")) {
                String name = trimmed.substring(trimmed.indexOf(':') + 1).trim();
                if (!name.isEmpty() && !names.contains(name)) names.add(name);
            }
        }
        return names;
    }

    private static boolean containsSsid(String text, String ssid) {
        String lower = text.toLowerCase(Locale.ROOT);
        String wanted = ssid.toLowerCase(Locale.ROOT);
        for (String line : lower.split("\\R")) {
            if (line.contains("ssid") && line.contains(wanted)) return true;
        }
        return false;
    }

    private static boolean connectLinux(String ssid, String password, Logger logger)
            throws Exception {
        List<String> args = new ArrayList<>();
        args.add("nmcli");
        args.add("device");
        args.add("wifi");
        args.add("connect");
        args.add(ssid);
        if (password != null && !password.isEmpty()) {
            args.add("password");
            args.add(password);
        }
        logger.log("Wi-Fi: nmcli device wifi connect " + ssid);
        CmdResult connect = run(60, args.toArray(new String[0]));
        logger.log((connect.output + " " + connect.error).trim());
        if (connect.exit != 0) return false;
        for (int i = 0; i < 20; i++) {
            Thread.sleep(1000);
            CmdResult status = run(10, "nmcli", "-t", "-f", "active,ssid", "dev", "wifi");
            for (String line : status.output.split("\\R")) {
                if (line.startsWith("yes:") && line.substring(4).trim().equals(ssid)) {
                    logger.log("Wi-Fi: подключено к " + ssid);
                    return true;
                }
            }
        }
        logger.log("Wi-Fi: сеть " + ssid + " не подключилась за 20 секунд");
        return false;
    }

    private static CmdResult run(int timeoutSeconds, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return new CmdResult(-1, "timeout");
        }
        String output = new String(process.getInputStream().readAllBytes(), Charset.defaultCharset());
        return new CmdResult(process.exitValue(), output);
    }

    private static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static final class CmdResult {
        final int exit;
        final String output;
        final String error = "";

        CmdResult(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }
}
