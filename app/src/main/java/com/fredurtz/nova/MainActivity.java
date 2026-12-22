package com.fredurtz.nova;

import android.app.Activity;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class MainActivity extends Activity implements LlamaBridge.HostActions {
    private static final int REQ_DOC = 101;
    private static final int REQ_MODEL = 102;
    private static final int REQ_VISION = 103;
    private static final int MAX_DOC_CHARS = 12000;

    private WebView webView;
    private LlamaBridge bridge;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        PDFBoxResourceLoader.init(getApplicationContext());

        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF0F172A);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets b = ins.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
            } else {
                v.setPadding(ins.getSystemWindowInsetLeft(), ins.getSystemWindowInsetTop(), ins.getSystemWindowInsetRight(), ins.getSystemWindowInsetBottom());
            }
            return android.view.WindowInsets.CONSUMED;
        });
        webView = new WebView(this);
        root.addView(webView);
        setContentView(root);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setBuiltInZoomControls(false);

        bridge = new LlamaBridge(this, webView, this);
        webView.addJavascriptInterface(bridge, "AndroidAI");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                bridge.restoreSavedState();
            }
        });
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onPickModel() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_MODEL);
    }

    @Override
    public void onPickVision() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_VISION);
    }

    @Override
    public void onPickDoc() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/plain",
                "text/csv",
                "text/comma-separated-values",
                "application/pdf",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        });
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, REQ_DOC);
    }

    @Override
    protected void onActivityResult(int reqCode, int resCode, Intent data) {
        super.onActivityResult(reqCode, resCode, data);
        if (resCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (reqCode == REQ_MODEL) {
            persistRead(uri);
            String name = queryName(uri);
            long size = querySize(uri);
            if (!name.toLowerCase(Locale.ROOT).endsWith(".gguf")) {
                bridge.emitEvent("error", "Pumili ng .gguf model file lang.");
                return;
            }
            bridge.setSelectedModel(uri, name, size);
        } else if (reqCode == REQ_VISION) {
            persistRead(uri);
            String name = queryName(uri);
            if (!name.toLowerCase(Locale.ROOT).endsWith(".gguf")) {
                bridge.emitEvent("error", "Pumili ng matching mmproj*.gguf file.");
                return;
            }
            bridge.setSelectedVision(uri, name);
        } else if (reqCode == REQ_DOC) {
            String name = queryName(uri);
            Executors.newSingleThreadExecutor().execute(() -> {
                try {
                    String text = extractDocument(uri, name);
                    if (text == null || text.trim().isEmpty()) {
                        bridge.emitEvent("error", "Walang mababasang text sa " + name);
                        return;
                    }
                    if (text.length() > MAX_DOC_CHARS) {
                        text = text.substring(0, MAX_DOC_CHARS) + "\n... [truncated]";
                    }
                    bridge.emitDoc(name, text);
                } catch (Throwable t) {
                    bridge.emitEvent("error", "Hindi mabasa ang " + name);
                }
            });
        }
    }

    private String extractDocument(Uri uri, String name) throws Exception {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            try (InputStream is = getContentResolver().openInputStream(uri);
                 PDDocument doc = PDDocument.load(is)) {
                return new PDFTextStripper().getText(doc);
            }
        } else if (lower.endsWith(".docx")) {
            try (InputStream is = getContentResolver().openInputStream(uri);
                 ZipInputStream zis = new ZipInputStream(is)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if ("word/document.xml".equals(entry.getName())) {
                        return parseDocxXml(zis);
                    }
                }
            }
            return "";
        } else if (lower.endsWith(".txt") || lower.endsWith(".csv")) {
            StringBuilder sb = new StringBuilder();
            try (InputStream is = getContentResolver().openInputStream(uri);
                 BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null && sb.length() < MAX_DOC_CHARS + 500) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        }
        throw new IllegalArgumentException("Supported lang: .txt, .pdf, .docx, .csv");
    }

    private String parseDocxXml(InputStream is) throws Exception {
        XmlPullParserFactory f = XmlPullParserFactory.newInstance();
        f.setNamespaceAware(true);
        XmlPullParser xp = f.newPullParser();
        xp.setInput(is, "UTF-8");
        StringBuilder sb = new StringBuilder();
        int ev = xp.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT && sb.length() < MAX_DOC_CHARS + 500) {
            if (ev == XmlPullParser.START_TAG && "t".equals(xp.getName())) {
                sb.append(xp.nextText());
            } else if (ev == XmlPullParser.END_TAG && "p".equals(xp.getName())) {
                sb.append('\n');
            }
            ev = xp.next();
        }
        return sb.toString();
    }

    private void persistRead(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {}
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Throwable ignored) {}
        return "file";
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0) return c.getLong(idx);
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            if (bridge != null) bridge.trimMemory();
        }
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) bridge.shutdown();
        if (webView != null) webView.destroy();
        super.onDestroy();
    }
}