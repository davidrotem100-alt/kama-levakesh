package com.david.kamalevakesh;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;

public class MainActivity extends Activity {
    private static final int PICK = 1, SAVE = 2, CAMERA = 3, GOOGLE = 4, SHARED = 5;
    private static final String FILE_SCOPE = "https://www.googleapis.com/auth/drive.file";
    private boolean fileAsked;
    /* the page is served from the app's own files under this https address, so the
       offline text reader (web workers and wasm) works as on a normal website */
    static final String HOST = "appassets.androidplatform.net";
    private Uri cameraUri;
    private WebView web;
    private ValueCallback<Uri[]> pickCallback;
    private byte[] pending;
    private String sharedText, sharedBook;
    private static final int MAX_BOOK = 10 * 1024 * 1024;
    private boolean loaded;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { loaded = true; deliverShared(); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                String path = u.getPath() == null || u.getPath().equals("/") ? "index.html" : u.getPath().substring(1);
                try {
                    InputStream in = getAssets().open(path);
                    WebResourceResponse resp = new WebResourceResponse(mime(path), mime(path).startsWith("text") ? "utf-8" : null, in);
                    java.util.Map<String, String> h = new java.util.HashMap<>();
                    h.put("Access-Control-Allow-Origin", "*");
                    resp.setResponseHeaders(h);
                    return resp;
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new java.util.HashMap<>(), new java.io.ByteArrayInputStream(new byte[0]));
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (pickCallback != null) pickCallback.onReceiveValue(null);
                pickCallback = cb;
                boolean images = false;
                for (String t : p.getAcceptTypes()) if (t != null && t.startsWith("image")) images = true;
                try {
                    if (images && p.isCaptureEnabled()) {
                        /* take a photo with the camera app; it writes the full-size picture to our cache */
                        File dir = new File(getCacheDir(), "cam");
                        dir.mkdirs();
                        File[] old = dir.listFiles();
                        if (old != null) for (File f : old) f.delete();
                        cameraUri = Uri.parse("content://" + CamProvider.AUTH + "/photo-" + System.currentTimeMillis() + ".jpg");
                        Intent i = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
                        i.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, cameraUri);
                        i.setClipData(ClipData.newRawUri("", cameraUri));
                        i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivityForResult(i, CAMERA);
                    } else {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        if (images) i.setType("image/*");
                        else {
                            i.setType("*/*");
                            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/plain", "application/pdf", "application/json", "application/octet-stream", "image/*"});
                        }
                        startActivityForResult(i, PICK);
                    }
                } catch (Exception e) { pickCallback = null; toast("לא נמצאה אפליקציה מתאימה"); return false; }
                return true;
            }
        });
        web.loadUrl("https://" + HOST + "/index.html");
        /* Android 15 and up draw the app under the status and navigation bars, so keep the page inside them */
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.addView(web);
        if (Build.VERSION.SDK_INT >= 35) frame.setOnApplyWindowInsetsListener((v, in) -> {
            Insets b = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(frame);
        takeShared(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeShared(intent);
    }

    private void takeShared(Intent intent) {
        if (intent == null) return;
        /* a recipe book file: opened from WhatsApp or mail, or shared to the app */
        Uri book = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) book = intent.getData();
        else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u instanceof Uri) book = (Uri) u;
        }
        if (book != null) { readBook(book); return; }
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            String t = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (t != null && !t.trim().isEmpty()) { sharedText = t; deliverShared(); }
        }
    }

    private void readBook(Uri u) {
        if (!"content".equals(u.getScheme())) { toast("לא הצלחתי לפתוח את הקובץ"); return; }
        new Thread(() -> {
            String t = null;
            try (InputStream in = getContentResolver().openInputStream(u)) {
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while (in != null && (n = in.read(b)) > 0) {
                    o.write(b, 0, n);
                    if (o.size() > MAX_BOOK) throw new java.io.IOException("too big");
                }
                t = new String(o.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
            final String book = t;
            runOnUiThread(() -> {
                if (book == null) { toast("לא הצלחתי לפתוח את הקובץ"); return; }
                sharedBook = book;
                deliverShared();
            });
        }).start();
    }

    private void deliverShared() {
        if (loaded && sharedBook != null) {
            String b = sharedBook;
            sharedBook = null;
            web.evaluateJavascript("window.sharedBook&&window.sharedBook(" + JSONObject.quote(b) + ")", null);
        }
        if (!loaded || sharedText == null) return;
        String t = sharedText;
        sharedText = null;
        web.evaluateJavascript("window.sharedText&&window.sharedText(" + JSONObject.quote(t) + ")", null);
    }

    private volatile boolean waitClip = false;
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || !waitClip || web == null) return;
        String t = "";
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence c = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (c != null) t = c.toString();
            }
        } catch (Exception ignored) {}
        web.evaluateJavascript("window.onClip&&onClip(" + JSONObject.quote(t) + ")", null);
    }

    /* ---- Google sign-in: an access token for the app's hidden Drive folder ---- */
    private void googleToken(boolean interactive, boolean file) {
        java.util.List<Scope> scopes = new java.util.ArrayList<>(java.util.Arrays.asList(
            new Scope("https://www.googleapis.com/auth/drive.appdata"),
            new Scope("https://www.googleapis.com/auth/userinfo.email")));
        if (file) scopes.add(new Scope(FILE_SCOPE)); /* asked for only when a shared book is used */
        fileAsked = file;
        AuthorizationRequest req = AuthorizationRequest.builder().setRequestedScopes(scopes).build();
        Identity.getAuthorizationClient(this).authorize(req)
            .addOnSuccessListener(r -> {
                if (r.hasResolution()) {
                    if (!interactive || r.getPendingIntent() == null) { sendToken(null, "needs_sign_in"); return; }
                    try { startIntentSenderForResult(r.getPendingIntent().getIntentSender(), GOOGLE, null, 0, 0, 0); }
                    catch (Exception e) { sendToken(null, "ui: " + e.getMessage()); }
                } else sendResult(r);
            })
            .addOnFailureListener(e -> sendToken(null, (e instanceof ApiException ? ((ApiException) e).getStatusCode() + ": " : "") + e.getMessage()));
    }

    private void sendResult(AuthorizationResult r) {
        if (fileAsked && !r.getGrantedScopes().contains(FILE_SCOPE)) sendToken(null, "no_file_scope");
        else sendToken(r.getAccessToken(), null);
    }

    /* ---- joining a shared book: Google's own file window gives the app access to the one chosen file ---- */
    private void pickShared(String id, String email) {
        AuthorizationRequest.Builder b = AuthorizationRequest.builder()
            .setRequestedScopes(java.util.Collections.singletonList(new Scope(FILE_SCOPE)))
            .setOptOutIncludingGrantedScopes(true)
            .setPrompt(AuthorizationRequest.Prompt.CONSENT)
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true");
        if (id != null && !id.isEmpty()) b.addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_FILE_IDS, id);
        else b.addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, "application/json");
        if (email != null && !email.isEmpty()) b.setAccount(new android.accounts.Account(email, "com.google"));
        Identity.getAuthorizationClient(this).authorize(b.build())
            .addOnSuccessListener(r -> {
                if (!r.hasResolution() || r.getPendingIntent() == null) { sendPicked(r); return; }
                try { startIntentSenderForResult(r.getPendingIntent().getIntentSender(), SHARED, null, 0, 0, 0); }
                catch (Exception e) { sendPicked("", "ui: " + e.getMessage()); }
            })
            .addOnFailureListener(e -> sendPicked("", String.valueOf(e.getMessage())));
    }

    private void sendPicked(AuthorizationResult r) {
        Bundle p = r.getTokenResponseParams();
        String ids = p == null ? null : p.getString("picked_file_ids");
        sendPicked(ids == null ? "" : ids, ids == null ? "nothing picked" : "");
    }

    private void sendPicked(String ids, String err) {
        web.evaluateJavascript("window.onPicked&&onPicked(" + JSONObject.quote(ids) + "," + JSONObject.quote(err) + ")", null);
    }

    private void sendToken(String token, String err) {
        web.evaluateJavascript("window.onGoogleToken&&onGoogleToken(" + JSONObject.quote(token == null ? "" : token) + ","
            + JSONObject.quote(err == null ? "" : err) + ")", null);
    }

    static String mime(String p) {
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "text/javascript";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private void sendTo(Intent i, String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            Intent d = new Intent(i).setPackage(pkg);
            try { startActivity(d); return; }
            catch (android.content.ActivityNotFoundException e) { toast("האפליקציה לא מותקנת. בוחרים אחרת מהרשימה."); }
        }
        startActivity(Intent.createChooser(i, "שליחה"));
    }

    private void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_LONG).show(); }

    class Bridge {
        @JavascriptInterface public void shareText(String text) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            runOnUiThread(() -> startActivity(Intent.createChooser(i, "שיתוף")));
        }
        @JavascriptInterface public void googleToken(boolean interactive) { runOnUiThread(() -> MainActivity.this.googleToken(interactive, false)); }
        @JavascriptInterface public void googleTokenFile(boolean interactive) { runOnUiThread(() -> MainActivity.this.googleToken(interactive, true)); }
        @JavascriptInterface public void pickShared(String id, String email) { runOnUiThread(() -> MainActivity.this.pickShared(id, email)); }
        /** Opens a mailto: or web address in the right app (mail app, browser). */
        @JavascriptInterface public void openUrl(String url) {
            Uri u = Uri.parse(url);
            Intent i = new Intent("mailto".equals(u.getScheme()) ? Intent.ACTION_SENDTO : Intent.ACTION_VIEW, u);
            runOnUiThread(() -> {
                try { startActivity(i); } catch (Exception e) { toast("לא נמצאה אפליקציה מתאימה"); }
            });
        }
        /** Saves a backup file to Downloads/KamaLevakesh without asking, keeping the newest 10. */
        @JavascriptInterface public boolean autoBackup(String name, String text) {
            try {
                byte[] data = text.getBytes(StandardCharsets.UTF_8);
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentResolver cr = getContentResolver();
                    Uri coll = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                    String dir = android.os.Environment.DIRECTORY_DOWNLOADS + "/KamaLevakesh/";
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json");
                    v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, dir);
                    Uri u = cr.insert(coll, v);
                    if (u == null) return false;
                    try (OutputStream o = cr.openOutputStream(u)) { o.write(data); }
                    /* keep only the newest 10 automatic backups (files this app created) */
                    String[] cols = {android.provider.MediaStore.MediaColumns._ID};
                    try (android.database.Cursor c = cr.query(coll, cols,
                            android.provider.MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                            new String[]{dir, "גיבוי אוטומטי%"}, android.provider.MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                        int k = 0;
                        while (c != null && c.moveToNext()) {
                            if (++k > 10) cr.delete(android.content.ContentUris.withAppendedId(coll, c.getLong(0)), null, null);
                        }
                    } catch (Exception ignored) {}
                } else {
                    File dir = new File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "KamaLevakesh");
                    dir.mkdirs();
                    try (OutputStream o = new java.io.FileOutputStream(new File(dir, name))) { o.write(data); }
                    File[] all = dir.listFiles((d, n) -> n.startsWith("גיבוי אוטומטי"));
                    if (all != null && all.length > 10) {
                        java.util.Arrays.sort(all, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (int k = 10; k < all.length; k++) all[k].delete();
                    }
                }
                return true;
            } catch (Exception e) { return false; }
        }
        /** After sending a photo to an AI app: when we are back, hand the copied answer to the page. */
        @JavascriptInterface public void expectClip(boolean on) { waitClip = on; }
        @JavascriptInterface public void copy(String text) {
            runOnUiThread(() -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("text", text));
            });
        }
        /** Shares a photo (JPEG as base64) together with a request text, for example to the Claude app. */
        /** Sends text straight to one app (by package name); falls back to the share list. */
        @JavascriptInterface public void shareTextTo(String text, String pkg) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            runOnUiThread(() -> sendTo(i, pkg));
        }
        @JavascriptInterface public void shareImage(String b64, String text, String pkg) {
            try {
                File dir = new File(getCacheDir(), "cam");
                dir.mkdirs();
                String name = "share-" + System.currentTimeMillis() + ".jpg";
                try (OutputStream o = new java.io.FileOutputStream(new File(dir, name))) {
                    o.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
                }
                Uri u = Uri.parse("content://" + CamProvider.AUTH + "/" + name);
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("image/jpeg");
                i.putExtra(Intent.EXTRA_STREAM, u);
                i.putExtra(Intent.EXTRA_TEXT, text);
                i.setClipData(ClipData.newRawUri("", u));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> sendTo(i, pkg));
            } catch (Exception e) { runOnUiThread(() -> toast("לא הצלחתי לשתף את התמונה")); }
        }
        /** Shares a recipe book file, for example in WhatsApp. */
        @JavascriptInterface public void shareFile(String name, String text, String msg) {
            try {
                File dir = new File(getCacheDir(), "cam");
                dir.mkdirs();
                File[] old = dir.listFiles((d, n) -> n.endsWith(".json"));
                if (old != null) for (File f : old) f.delete();
                String safe = new File(name).getName();
                try (OutputStream o = new java.io.FileOutputStream(new File(dir, safe))) { o.write(text.getBytes(StandardCharsets.UTF_8)); }
                Uri u = new Uri.Builder().scheme("content").authority(CamProvider.AUTH).appendPath(safe).build();
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_STREAM, u);
                i.putExtra(Intent.EXTRA_TEXT, msg);
                i.setClipData(ClipData.newRawUri("", u));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> startActivity(Intent.createChooser(i, "שיתוף ספר מתכונים")));
            } catch (Exception e) { runOnUiThread(() -> toast("לא הצלחתי לשתף את הספר")); }
        }
        @JavascriptInterface public void saveFile(String name, String text) {
            pending = text.getBytes(StandardCharsets.UTF_8);
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, name);
                startActivityForResult(i, SAVE);
            });
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK) {
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                ClipData c = data.getClipData();
                if (c != null) {
                    out = new Uri[c.getItemCount()];
                    for (int k = 0; k < out.length; k++) out[k] = c.getItemAt(k).getUri();
                } else if (data.getData() != null) out = new Uri[]{data.getData()};
            }
            if (pickCallback != null) pickCallback.onReceiveValue(out);
            pickCallback = null;
        } else if (req == GOOGLE) {
            try {
                AuthorizationResult r = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data);
                sendResult(r);
            } catch (ApiException e) { sendToken(null, e.getStatusCode() + ": " + e.getMessage()); }
            catch (Exception e) { sendToken(null, "cancelled (" + res + ")" + (data == null ? " no-data" : "")); }
        } else if (req == SHARED) {
            try { sendPicked(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)); }
            catch (Exception e) { sendPicked("", "cancelled (" + res + ") " + e.getMessage()); }
        } else if (req == CAMERA) {
            Uri[] out = null;
            if (res == RESULT_OK && cameraUri != null && CamProvider.file(this, cameraUri).length() > 0) out = new Uri[]{cameraUri};
            if (pickCallback != null) pickCallback.onReceiveValue(out);
            pickCallback = null;
        } else if (req == SAVE) {
            if (res == RESULT_OK && data != null && data.getData() != null && pending != null) {
                try (OutputStream o = getContentResolver().openOutputStream(data.getData())) {
                    o.write(pending);
                    toast("הגיבוי נשמר");
                } catch (Exception e) { toast("השמירה נכשלה"); }
            }
            pending = null;
        }
    }

    @Override public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
}
