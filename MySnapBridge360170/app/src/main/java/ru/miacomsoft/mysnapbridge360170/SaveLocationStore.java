package ru.miacomsoft.mysnapbridge360170;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;

import java.io.File;

/**
 * Persistent current/default download directory. Supports both direct file paths
 * (legacy shared storage, app-specific directories, or all-files access) and
 * Storage Access Framework tree URIs (SD cards and other removable volumes).
 */
public final class SaveLocationStore {
    public static final String MODE_PATH = "path";
    public static final String MODE_TREE = "tree";

    private static final String PREFS = "save_location";

    private final SharedPreferences prefs;

    public SaveLocationStore(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static final class Location {
        public final String mode;
        public final String path;
        public final Uri uri;
        public final String display;

        private Location(String mode, String path, Uri uri, String display) {
            this.mode = mode;
            this.path = path;
            this.uri = uri;
            this.display = display;
        }

        public boolean isTree() {
            return MODE_TREE.equals(mode) && uri != null;
        }
    }

    public static Location pathLocation(String path) {
        String display = path == null ? "" : path;
        return new Location(MODE_PATH, path, null, display);
    }

    public static Location treeLocation(Uri uri) {
        return new Location(MODE_TREE, null, uri, displayPathForTree(uri));
    }

    public Location getCurrent() {
        Location current = load("current");
        if (current != null) return current;
        Location fallback = getDefault();
        setCurrent(fallback);
        return fallback;
    }

    public Location getDefault() {
        Location value = load("default");
        if (value != null) return value;
        Location fallback = standardLocation();
        setDefault(fallback);
        return fallback;
    }

    public void setCurrent(Location location) {
        save("current", location);
    }

    public void setDefault(Location location) {
        save("default", location);
    }

    public Location standardLocation() {
        return pathLocation(standardPath());
    }

    public static String standardPath() {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "SnapBridge360").getAbsolutePath();
    }

    public static boolean sameLocation(Location a, Location b) {
        if (a == null || b == null) return false;
        if (!a.mode.equals(b.mode)) return false;
        if (MODE_TREE.equals(a.mode)) {
            return a.uri != null && b.uri != null && a.uri.equals(b.uri);
        }
        return a.path != null && a.path.equals(b.path);
    }

    private Location load(String prefix) {
        String mode = prefs.getString(prefix + "_mode", null);
        if (mode == null) return null;
        if (MODE_TREE.equals(mode)) {
            String uriText = prefs.getString(prefix + "_uri", null);
            if (uriText == null || uriText.isEmpty()) return null;
            try {
                return treeLocation(Uri.parse(uriText));
            } catch (Exception e) {
                return null;
            }
        }
        String path = prefs.getString(prefix + "_path", null);
        if (path == null || path.isEmpty()) return null;
        String display = prefs.getString(prefix + "_display", path);
        if (display == null || display.isEmpty()) display = path;
        return new Location(MODE_PATH, path, null, display);
    }

    private void save(String prefix, Location location) {
        if (location == null) return;
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString(prefix + "_mode", location.mode);
        editor.putString(prefix + "_path", location.path);
        editor.putString(prefix + "_uri", location.uri == null ? null : location.uri.toString());
        editor.putString(prefix + "_display", location.display);
        editor.apply();
    }

    public static String displayPathForTree(Uri treeUri) {
        if (treeUri == null) return "";
        try {
            String documentId = DocumentsContract.getTreeDocumentId(treeUri);
            int colon = documentId.indexOf(':');
            if (colon < 0) return treeUri.toString();
            String volume = documentId.substring(0, colon);
            String relative = documentId.substring(colon + 1);
            String authority = treeUri.getAuthority();
            if ("com.android.externalstorage.documents".equals(authority)) {
                String root;
                if ("primary".equalsIgnoreCase(volume)) {
                    root = Environment.getExternalStorageDirectory().getAbsolutePath();
                } else {
                    root = "/storage/" + volume;
                }
                return relative.isEmpty() ? root : new File(root, relative).getAbsolutePath();
            }
            if ("com.android.providers.downloads.documents".equals(authority)
                    && "raw".equalsIgnoreCase(volume)) {
                File root = Environment.getExternalStorageDirectory();
                if (relative.startsWith("storage/")) {
                    return "/" + relative;
                }
                if (relative.startsWith("/")) {
                    return relative;
                }
                return relative.isEmpty() ? root.getAbsolutePath()
                        : new File(root, relative).getAbsolutePath();
            }
        } catch (Exception ignored) {
        }
        return treeUri.toString();
    }
}
