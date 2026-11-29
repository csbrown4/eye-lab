package au.charlie.eyelab;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Random;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.PrintWriter;
import java.io.StringWriter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.widget.Toast;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;

/** Full-screen wrapper: the test suite runs from the APK's own files, with no browser bars or full-screen notice. */
public class MainActivity extends Activity {
  private static final String HOST = "appassets.androidplatform.net";
  /** Linked to a computer: the page comes from the computer's Eye Lab link through the USB cable (adb reverse makes the
   *  computer's port 8765 this device's localhost:8765). Same origin as the link, so nothing counts as mixed content. */
  private static final String LINK_URL = "http://localhost:8765/?app=1";
  private boolean linkMode = false;
  /** the console server inside the app (see LinkServer): the computer only needs a browser */
  private LinkServer server;
  private String serveErr = "";
  private WebView web;
  private PermissionRequest pending;
  private SharedPreferences prefs;
  private String crashMsg = "";

  /** Crash breadcrumbs. The page marks when the camera is running and which step it has reached; a Java exception's
   *  stack trace is saved before the process dies. If the app is opened again with the camera still marked as running,
   *  the last session died during it (a native crash in the camera or graphics driver can't be caught, but this
   *  catches that it happened and where), and the page is told so it can say what happened instead of crashing again. */
  public class Bridge {
    @JavascriptInterface public void camOn(boolean on) { prefs.edit().putBoolean("camOn", on).putString("stage", on ? "starting" : "").commit(); }
    @JavascriptInterface public void stage(String st) { prefs.edit().putString("stage", st == null ? "" : st).commit(); }
    @JavascriptInterface public String lastCrash() { return crashMsg; }
    @JavascriptInterface public String version() { try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; } }
    @JavascriptInterface public boolean isLink() { return linkMode; }
    @JavascriptInterface public void linkServe(boolean on) { prefs.edit().putBoolean("serve", on).apply(); if (on) startServer(); else stopServer(); }
    @JavascriptInterface public void linkSend(String text) { LinkServer sv = server; if (sv != null && text != null) sv.broadcast(text); }
    @JavascriptInterface public String linkInfo() {
      try {
        JSONObject o = new JSONObject();
        o.put("on", server != null && server.isRunning()); o.put("port", LinkServer.PORT); o.put("pin", pin()); o.put("n", server == null ? 0 : server.clientCount()); o.put("err", serveErr);
        JSONArray a = new JSONArray();
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
          if (!ni.isUp() || ni.isLoopback()) continue;
          String n = ni.getName();
          for (InetAddress ad : Collections.list(ni.getInetAddresses())) {
            if (!(ad instanceof Inet4Address)) continue;
            String kind = n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") ? "USB cable" : n.startsWith("wlan") ? "Wi-Fi" : (n.startsWith("ap") || n.startsWith("swlan") || n.contains("softap")) ? "tablet's hotspot" : n;
            JSONObject q = new JSONObject(); q.put("ip", ad.getHostAddress()); q.put("kind", kind); a.put(q);
          }
        }
        o.put("ips", a);
        return o.toString();
      } catch (Exception e) { return "{\"on\":false,\"err\":\"" + e.getClass().getSimpleName() + "\"}"; }
    }
    @JavascriptInterface public void setLink(final boolean on) { runOnUiThread(() -> { linkMode = on; prefs.edit().putBoolean("link", on).apply(); web.loadUrl(startUrl()); }); }
  }

  private String pin() {
    String p = prefs.getString("pin", "");
    if (p.length() != 4) { p = String.format(java.util.Locale.ROOT, "%04d", new Random().nextInt(10000)); prefs.edit().putString("pin", p).apply(); }
    return p;
  }
  private void toPage(final String js) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); }); }
  private synchronized void startServer() {
    if (server != null && server.isRunning()) return;
    server = new LinkServer(this, pin(), new LinkServer.Listener() {
      @Override public void onMessage(String text) { toPage("window.__linkRecv&&window.__linkRecv(" + JSONObject.quote(text) + ")"); }
      @Override public void onClients(int n) { toPage("window.__linkStatus&&window.__linkStatus(" + n + ")"); }
    });
    try { server.start(); serveErr = ""; } catch (Exception e) { serveErr = "port " + LinkServer.PORT + " busy: " + e.getMessage(); server = null; }
  }
  private synchronized void stopServer() { if (server != null) { server.stop(); server = null; } }

  private String startUrl() { return linkMode ? LINK_URL : "https://" + HOST + "/assets/index.html?app=1"; }
  private static boolean isLocal(Uri u) { String h = u.getHost(); return "localhost".equals(h) || "127.0.0.1".equals(h); }
  /** shown while the computer can't be reached; tries again every 2.5 s */
  private void showWaiting() {
    String html = "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><body style='margin:0;background:#000;color:#ccc;font:17px/1.5 system-ui;display:flex;align-items:center;justify-content:center;height:100vh;text-align:center'>"
      + "<div style='max-width:520px;padding:24px'><b style='font-size:1.25rem;color:#eee'>Eye Lab &middot; waiting for the computer</b><p>On the computer, start <i>Eye Lab link</i> and keep the USB cable plugged in. The first time, allow USB debugging on this tablet when it asks.</p>"
      + "<p style='color:#777;font-size:.9rem'>Trying localhost:8765 &hellip;</p><button onclick='EyeLabApp.setLink(false)' style='margin-top:10px;background:transparent;color:#888;border:1px solid #444;border-radius:999px;padding:8px 16px;font:600 14px system-ui'>Stop linking</button></div>"
      + "<script>setTimeout(function(){location.replace('" + LINK_URL + "')},2500)</script></body>";
    web.loadDataWithBaseURL("https://" + HOST + "/assets/", html, "text/html", "utf-8", null);
  }

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    prefs = getSharedPreferences("crash", MODE_PRIVATE);
    String trace = prefs.getString("trace", "");
    if (prefs.getBoolean("camOn", false)) {
      crashMsg = "The app closed unexpectedly last time while the camera was in use (last step: " + prefs.getString("stage", "unknown") + ").";
      if (trace.length() > 0) crashMsg += " Error: " + trace;
    } else if (trace.length() > 0) crashMsg = "The app closed unexpectedly last time. Error: " + trace;
    prefs.edit().putBoolean("camOn", false).putString("stage", "").putString("trace", "").commit();
    final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
      try { StringWriter w = new StringWriter(); e.printStackTrace(new PrintWriter(w)); String st = w.toString();
        prefs.edit().putString("trace", st.length() > 600 ? st.substring(0, 600) : st).commit(); } catch (Throwable ignored) { }
      if (prev != null) prev.uncaughtException(t, e);
    });
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // no dimming mid-test
    linkMode = prefs.getBoolean("link", false);
    Intent it = getIntent(); if (it != null && it.hasExtra("link")) { linkMode = it.getBooleanExtra("link", false); prefs.edit().putBoolean("link", linkMode).apply(); }
    makeWeb();
    if (prefs.getBoolean("serve", false)) startServer();
    if (b != null) web.restoreState(b); else web.loadUrl(startUrl());
    hideBars();
  }

  private void makeWeb() {
    web = new WebView(this);
    web.setBackgroundColor(0xFF000000);
    web.setLongClickable(false);                     // a long press doesn't select the page or open a menu
    web.setOnLongClickListener(v -> true);
    web.setHapticFeedbackEnabled(false);
    setContentView(web);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);                    // saved settings, calibration and results
    s.setMediaPlaybackRequiresUserGesture(false);
    s.setAllowFileAccess(false);
    s.setTextZoom(100);                              // system font scaling would break physical sizes
    web.addJavascriptInterface(new Bridge(), "EyeLabApp");
    // served from https://appassets.androidplatform.net/assets/ so the page is a secure origin (camera allowed)
    final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
    web.setWebViewClient(new WebViewClient() {
      @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
        Uri u = r.getUrl();
        // linked: the page comes from the computer, but the face tracker's files are inside the app
        if (linkMode && isLocal(u) && u.getPath() != null && u.getPath().startsWith("/mp/")) {
          String p = u.getPath().substring(1);
          if (p.contains("..")) return null;
          String mime = p.endsWith(".js") || p.endsWith(".mjs") ? "text/javascript" : p.endsWith(".wasm") ? "application/wasm" : "application/octet-stream";
          try { InputStream in = getAssets().open(p); return new WebResourceResponse(mime, null, in); } catch (Exception e) { return null; }
        }
        return loader.shouldInterceptRequest(u);
      }
      @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError err) {
        if (linkMode && r.isForMainFrame() && isLocal(r.getUrl())) showWaiting();
      }
      // If the page's renderer dies (a cheap tablet running out of memory under the camera + face tracking), Android
      // would otherwise close the whole app. Rebuild the page instead and say what happened.
      @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
        if (web == v) {
          if (prefs.getBoolean("camOn", false)) prefs.edit().putBoolean("camOn", false).commit();
          crashMsg = "The page's process was stopped by Android (usually running out of memory) and has been restarted.";
          try { ViewGroup pv = (ViewGroup) v.getParent(); if (pv != null) pv.removeView(v); } catch (Exception e) { }
          makeWeb(); try { v.destroy(); } catch (Exception e) { } web.loadUrl(startUrl());
          Toast.makeText(MainActivity.this, "The page ran out of memory and was restarted. Close other apps before camera tests.", Toast.LENGTH_LONG).show(); }
        return true;
      }
      @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
        Uri u = r.getUrl();
        if (HOST.equals(u.getHost()) || (linkMode && isLocal(u))) return false;
        try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
        return true;                                 // outside links open in the browser
      }
    });
    web.setWebChromeClient(new WebChromeClient() {
      @Override public void onPermissionRequest(final PermissionRequest req) {
        runOnUiThread(() -> {
          try {
            if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
              grantVideo(req);
            } else if (pending != null) {
              req.deny();                              // a system dialog is already up for an earlier request
            } else { pending = req; requestPermissions(new String[]{Manifest.permission.CAMERA}, 1); }
          } catch (Exception e) { try { req.deny(); } catch (Exception ignored) { } }
        });
      }
      @Override public void onPermissionRequestCanceled(PermissionRequest req) { if (req == pending) pending = null; }
    });
  }

  /** Grant only the camera, whatever else the page's request listed. */
  private void grantVideo(PermissionRequest req) {
    for (String r : req.getResources()) if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) { req.grant(new String[]{r}); return; }
    req.deny();
  }

  @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
    final PermissionRequest p = pending; pending = null;
    if (p == null) return;
    try { if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) grantVideo(p); else p.deny(); } catch (Exception e) { }
  }

  /** opened again by the computer (adb: am start ... --ez link true) while already running */
  @Override protected void onNewIntent(Intent it) {
    super.onNewIntent(it); setIntent(it);
    if (it != null && it.hasExtra("link")) { boolean on = it.getBooleanExtra("link", false); if (on != linkMode || on) { linkMode = on; prefs.edit().putBoolean("link", on).apply(); web.loadUrl(startUrl()); } }
  }

  @Override protected void onDestroy() { stopServer(); super.onDestroy(); }

  @Override protected void onPause() { super.onPause(); if (web != null) web.onPause(); }
  @Override protected void onResume() { super.onResume(); if (web != null) web.onResume(); }

  @Override public void onWindowFocusChanged(boolean focus) { super.onWindowFocusChanged(focus); if (focus) hideBars(); }
  @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); web.saveState(out); }
  @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }

  /** Hide status and navigation bars; a swipe from the edge shows them briefly. */
  @SuppressWarnings("deprecation")
  private void hideBars() {
    if (Build.VERSION.SDK_INT >= 30) {
      getWindow().setDecorFitsSystemWindows(false);
      WindowInsetsController c = getWindow().getInsetsController();
      if (c != null) {
        c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
      }
    } else {
      getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
          | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
          | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }
  }
}
