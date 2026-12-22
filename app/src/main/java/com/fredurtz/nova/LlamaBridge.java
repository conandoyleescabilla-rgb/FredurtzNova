package com.fredurtz.nova;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LlamaBridge {
    private final Activity activity;
    private final WebView webView;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile boolean loaded = false;
    private volatile boolean generating = false;
    private volatile String activeUri = null;
    private volatile String activeName = "";
    private volatile long activeSize = 0L;

    public interface HostActions {
        void onPickModel();
        void onPickDoc();
        void onPickVision();
    }

    private final HostActions host;

    public LlamaBridge(Activity activity, WebView webView, HostActions host) {
        this.activity = activity;
        this.webView = webView;
        this.host = host;
        try {
            LlamaNative.nativeInit();
        } catch (Throwable ignored) {}
    }

    private File getModelFile() {
        return new File(activity.getFilesDir(), "active_model.gguf");
    }

    public void setSelectedModel(Uri uri, String name, long sizeBytes) {
        executor.execute(() -> {
            unloadInternal();
            File f = getModelFile();
            if (f.exists()) f.delete();
        });
        this.activeUri = uri.toString();
        this.activeName = name != null ? name : "model.gguf";
        this.activeSize = sizeBytes;
        activity.getSharedPreferences("fredurtz_nova", Context.MODE_PRIVATE)
                .edit()
                .putString("model_uri", activeUri)
                .putString("model_name", activeName)
                .putLong("model_size", activeSize)
                .remove("copied_uri")
                .apply();
        emitEvent("modelSelected", activeName);
    }

    public void setSelectedVision(Uri uri, String name) {
        String vName = name != null ? name : "mmproj.gguf";
        activity.getSharedPreferences("fredurtz_nova", Context.MODE_PRIVATE)
                .edit()
                .putString("vision_uri", uri.toString())
                .putString("vision_name", vName)
                .apply();
        emitEvent("visionSelected", vName);
    }

    public void restoreSavedState() {
        SharedPreferences sp = activity.getSharedPreferences("fredurtz_nova", Context.MODE_PRIVATE);
        activeUri = sp.getString("model_uri", null);
        activeName = sp.getString("model_name", "");
        activeSize = sp.getLong("model_size", 0L);
        if (activeUri != null && !activeName.isEmpty()) {
            emitEvent("modelSelected", activeName);
        }
        String vName = sp.getString("vision_name", "");
        if (!vName.isEmpty()) {
            emitEvent("visionSelected", vName);
        }
    }

    @JavascriptInterface
    public void pickModel() { activity.runOnUiThread(host::onPickModel); }

    @JavascriptInterface
    public void pickDoc() { activity.runOnUiThread(host::onPickDoc); }

    @JavascriptInterface
    public void pickVision() { activity.runOnUiThread(host::onPickVision); }

    @JavascriptInterface
    public void loadModel() {
        if (activeUri == null) {
            emitEvent("error", "Pumili muna ng .gguf gamit ang Import.");
            return;
        }
        if (generating) LlamaNative.nativeStop();
        emitEvent("status", "Preparing " + activeName + "...");
        executor.execute(() -> {
            try {
                SharedPreferences sp = activity.getSharedPreferences("fredurtz_nova", Context.MODE_PRIVATE);
                File modelFile = getModelFile();
                String copiedUri = sp.getString("copied_uri", "");

                if (!modelFile.exists() || modelFile.length() == 0 || !activeUri.equals(copiedUri)) {
                    unloadInternal();
                    if (modelFile.exists()) modelFile.delete();
                    Uri uri = Uri.parse(activeUri);
                    try (InputStream is = activity.getContentResolver().openInputStream(uri);
                         FileOutputStream fos = new FileOutputStream(modelFile)) {
                        if (is == null) {
                            emitEvent("error", "Hindi mabuksan ang .gguf. I-Import ulit.");
                            return;
                        }
                        byte[] buf = new byte[1024 * 1024];
                        long total = 0L;
                        int lastPct = -1;
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            fos.write(buf, 0, n);
                            total += n;
                            if (activeSize > 0) {
                                int pct = (int) Math.min(100, (total * 100L) / activeSize);
                                if (pct != lastPct && pct % 5 == 0) {
                                    lastPct = pct;
                                    emitEvent("status", "Copying " + pct + "%...");
                                }
                            } else {
                                emitEvent("status", "Copying " + (total / (1024 * 1024)) + "MB...");
                            }
                        }
                    }
                    sp.edit().putString("copied_uri", activeUri).apply();
                }

                ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (modelFile.length() > (long) (mi.availMem * 0.95)) {
                    emitEvent("error", "Kulang RAM para sa " + activeName);
                    return;
                }

                unloadInternal();
                emitEvent("status", "Loading " + activeName + "...");
                int cores = Runtime.getRuntime().availableProcessors();
                int threads = Math.max(2, Math.min(4, cores - 2));
                boolean ok = LlamaNative.nativeLoad(modelFile.getAbsolutePath(), 2048, threads);
                if (!ok) {
                    emitEvent("error", "Failed to load .gguf");
                    return;
                }
                loaded = true;
                emitEvent("ready", activeName);
            } catch (Throwable t) {
                loaded = false;
                emitEvent("error", t.getMessage() != null ? t.getMessage() : "Load error");
            }
        });
    }

    @JavascriptInterface
    public void generate(String messagesJson) {
        if (!loaded) {
            emitEvent("error", "I-Load muna ang .gguf model.");
            return;
        }
        if (generating) return;
        generating = true;
        emitEvent("genStart", "");

        executor.execute(() -> {
            try {
                JSONArray arr = new JSONArray(messagesJson);
                String[] roles = new String[arr.length()];
                String[] contents = new String[arr.length()];
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    roles[i] = o.optString("role", "user");
                    contents[i] = o.optString("content", "");
                }

                final CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE);
                final ByteArrayOutputStream pending = new ByteArrayOutputStream();

                int res = LlamaNative.nativeGenerate(
                        roles, contents, -1, 0.25f, 0.90f, 40, 0.05f, 1.15f,
                        bytes -> {
                            try {
                                pending.write(bytes);
                                byte[] raw = pending.toByteArray();
                                ByteBuffer bb = ByteBuffer.wrap(raw);
                                CharBuffer cb = CharBuffer.allocate(raw.length + 4);
                                dec.decode(bb, cb, false);
                                cb.flip();
                                String chunk = cb.toString();
                                int consumed = bb.position();
                                pending.reset();
                                if (consumed < raw.length) {
                                    pending.write(raw, consumed, raw.length - consumed);
                                }
                                if (!chunk.isEmpty()) emitEvent("token", chunk);
                            } catch (Exception ignored) {}
                        }
                );

                byte[] tail = pending.toByteArray();
                if (tail.length > 0) emitEvent("token", new String(tail, StandardCharsets.UTF_8));
                if (res < 0) emitEvent("error", "Generation failed (code " + res + ")");
            } catch (Throwable t) {
                emitEvent("error", t.getMessage() != null ? t.getMessage() : "Error");
            } finally {
                generating = false;
                emitEvent("genDone", "");
            }
        });
    }

    @JavascriptInterface
    public void stop() { LlamaNative.nativeStop(); }

    public void shutdown() {
        LlamaNative.nativeStop();
        executor.execute(() -> {
            unloadInternal();
            executor.shutdown();
        });
    }

    public void trimMemory() {
        if (!generating && loaded) {
            executor.execute(() -> {
                unloadInternal();
                emitEvent("status", "Unloaded (low RAM)");
            });
        }
    }

    private void unloadInternal() {
        loaded = false;
        LlamaNative.nativeFree();
    }

    public void emitEvent(String type, String value) {
        String safeType = JSONObject.quote(type);
        String safeVal = JSONObject.quote(value != null ? value : "");
        activity.runOnUiThread(() ->
                webView.evaluateJavascript("window.onNativeEvent&&window.onNativeEvent(" + safeType + "," + safeVal + ");", null)
        );
    }

    public void emitDoc(String name, String text) {
        String safeName = JSONObject.quote(name != null ? name : "file");
        String safeText = JSONObject.quote(text != null ? text : "");
        activity.runOnUiThread(() ->
                webView.evaluateJavascript("window.onDocAttached&&window.onDocAttached(" + safeName + "," + safeText + ");", null)
        );
    }
}
