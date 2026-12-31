package ru.miacomsoft.mysnapbridge360170;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Full-screen equirectangular photo viewer. A downscaled JPEG is embedded into a
 * local Pannellum 2.5.6 page, so it works offline and also with SAF/document URIs.
 */
public final class PanoViewerActivity extends AppCompatActivity {
    public static final String EXTRA_NAME = "pano_name";
    public static final String EXTRA_PATH = "pano_path";
    public static final String EXTRA_URI = "pano_uri";

    private static final int MAX_SIDE = 4096;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView webView;
    private ProgressBar progress;
    private String imageName;
    private String imagePath;
    private Uri imageUri;

    public static void start(Activity activity, String name, File file, Uri uri) {
        Intent intent = new Intent(activity, PanoViewerActivity.class);
        intent.putExtra(EXTRA_NAME, name);
        if (file != null) {
            intent.putExtra(EXTRA_PATH, file.getAbsolutePath());
        } else if (uri != null) {
            intent.putExtra(EXTRA_URI, uri.toString());
        }
        activity.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        imageName = getIntent().getStringExtra(EXTRA_NAME);
        imagePath = getIntent().getStringExtra(EXTRA_PATH);
        String uriText = getIntent().getStringExtra(EXTRA_URI);
        if (uriText != null && !uriText.isEmpty()) {
            try {
                imageUri = Uri.parse(uriText);
            } catch (Exception ignored) {
            }
        }
        if ((imagePath == null || imagePath.isEmpty()) && imageUri == null) {
            Toast.makeText(this, "Файл для просмотра не передан", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        // CSS/JS are inlined into the generated page and the panorama is a data URL.
        // The WebView therefore never needs file:// or network access to display it.
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (progress != null) progress.setVisibility(android.view.View.GONE);
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        progress = new ProgressBar(this);
        FrameLayout.LayoutParams progressParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progressParams.gravity = Gravity.CENTER;
        root.addView(progress, progressParams);

        Button back = new Button(this);
        back.setText("← Назад");
        back.setTextColor(Color.WHITE);
        back.setBackgroundColor(0x66000000);
        FrameLayout.LayoutParams backParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backParams.gravity = Gravity.BOTTOM | Gravity.START;
        int margin = Math.round(12 * getResources().getDisplayMetrics().density);
        backParams.setMargins(margin, margin, 0, 0);
        back.setOnClickListener(v -> finish());
        root.addView(back, backParams);

        setContentView(root);
        if (getSupportActionBar() != null) {
            getSupportActionBar().hide();
        }
        loadPanorama();
    }

    private void loadPanorama() {
        final String name = imageName == null || imageName.isEmpty() ? "Панорама" : imageName;
        Thread thread = new Thread(() -> {
            try {
                String html = buildHtml(name);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    webView.loadDataWithBaseURL("about:blank", html,
                            "text/html", "UTF-8", null);
                });
            } catch (Throwable t) {
                Log.d("MySnapBridge", "panorama decode failed: " + t);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (progress != null) progress.setVisibility(android.view.View.GONE);
                    Toast.makeText(this, "Не удалось открыть панораму: "
                            + t.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "panorama-decode");
        thread.setDaemon(true);
        thread.start();
    }

    private String buildHtml(String name) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        openBitmap(bounds);
        int width = bounds.outWidth;
        int height = bounds.outHeight;
        if (width <= 0 || height <= 0) {
            throw new Exception("не удалось определить размер изображения");
        }
        int sample = 1;
        while (Math.max(width, height) / sample > MAX_SIDE) sample *= 2;

        Bitmap bitmap = null;
        for (int attempt = 0; attempt < 2 && bitmap == null; attempt++) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try {
                bitmap = openBitmap(options);
            } catch (OutOfMemoryError oom) {
                if (attempt == 1) throw oom;
                sample *= 2;
            }
            if (bitmap == null && attempt == 0) {
                sample *= 2;
            }
        }
        if (bitmap == null) throw new Exception("не удалось декодировать изображение");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                throw new Exception("ошибка сжатия JPEG");
            }
        } finally {
            bitmap.recycle();
        }
        String dataUrl = "data:image/jpeg;base64,"
                + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);

        String pannellumCss = readAsset("pannellum/pannellum.css");
        String pannellumJs = readAsset("pannellum/pannellum.js");
        String libPannellumJs = readAsset("pannellum/libpannellum.js");
        return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">"
                + "<title>" + escapeHtml(name) + "</title>"
                + "<style>" + pannellumCss
                + "html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#000;}"
                + "#panorama{position:absolute;inset:0;width:100%;height:100%;background:#000;}"
                + ".pnlm-about-msg{display:none!important;}"
                + "</style></head><body><div id=\"panorama\"></div>"
                + "<script>" + pannellumJs + "</script>"
                + "<script>" + libPannellumJs + "</script>"
                + "<script>"
                + "pannellum.viewer('panorama', {"
                + "type:'equirectangular',"
                + "panorama:'" + dataUrl + "',"
                + "autoLoad:true,"
                + "showControls:true,"
                + "showFullscreenCtrl:true,"
                + "compass:false,"
                + "hfov:100,"
                + "minHfov:30,"
                + "maxHfov:120,"
                + "pitch:0,"
                + "yaw:0,"
                + "backgroundColor:[0,0,0]"
                + "});"
                + "</script></body></html>";
    }

    private String readAsset(String name) throws Exception {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private Bitmap openBitmap(BitmapFactory.Options options) throws Exception {
        if (imagePath != null && !imagePath.isEmpty()) {
            return BitmapFactory.decodeFile(imagePath, options);
        }
        try (InputStream in = getContentResolver().openInputStream(imageUri)) {
            if (in == null) throw new Exception("нет доступа к файлу");
            return BitmapFactory.decodeStream(in, null, options);
        }
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
