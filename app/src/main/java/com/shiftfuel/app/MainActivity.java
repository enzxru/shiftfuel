package com.shiftfuel.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.PermissionController;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import org.json.JSONObject;

import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    /** Live ShiftFuel guide on GitHub Pages. */
    public static final String LIVE_URL = "https://enzxru.github.io/shiftfuel/";

    /** Offline copy bundled in app assets. */
    public static final String FALLBACK_URL = "file:///android_asset/index.html";

    private static final String PAGES_HOST = "enzxru.github.io";

    private static final String TAG = "ShiftFuel";

    /** How often to re-read Health Connect while ShiftFuel is in the foreground. */
    private static final long ACTIVITY_REFRESH_MS = 30_000L;

    /**
     * Paints the Today share line. If this page was published before the line
     * existed, inserts it. The older sync icon stays.
     */
    private static final String SHARE_STATUS_SCRIPT = """
            (function () {
              function clock(epoch) {
                var n = Number(epoch) || 0;
                if (!n) return "";
                try {
                  return new Date(n).toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit" });
                } catch (err) {
                  return "";
                }
              }
              function when(epoch, date) {
                var time = clock(epoch);
                if (!date) return time;
                var now = new Date();
                var month = now.getMonth() + 1;
                var day = now.getDate();
                var today = now.getFullYear() + "-" + (month < 10 ? "0" : "") + month + "-" + (day < 10 ? "0" : "") + day;
                if (date === today) return time;
                return date + " " + time;
              }
              function paint(status) {
                var sentEl = document.getElementById("shareSent");
                var ackEl = document.getElementById("shareAck");
                if (!sentEl || !ackEl) return;
                if (ackEl.classList) ackEl.classList.remove("received");
                if (status && status.installed === false) {
                  sentEl.textContent = "ShiftIron not installed";
                  ackEl.textContent = "Install ShiftIron to sync";
                  return;
                }
                if (!status || status.sent !== true) {
                  sentEl.textContent = "No meal sent";
                  ackEl.textContent = "Not received yet";
                  return;
                }
                var sentWhen = when(status.sent_epoch, status.sent_date);
                sentEl.textContent = sentWhen ? ("Last meal sent " + sentWhen) : "Last meal sent";
                if (status.received === true) {
                  var gotWhen = when(status.received_epoch, status.sent_date);
                  ackEl.textContent = gotWhen ? ("ShiftIron received it " + gotWhen) : "ShiftIron received it";
                  if (ackEl.classList) ackEl.classList.add("received");
                } else {
                  ackEl.textContent = "Not received yet";
                }
              }
              function readStatus() {
                if (!window.ShiftFuel || typeof window.ShiftFuel.getShareStatus !== "function") return null;
                try { return JSON.parse(window.ShiftFuel.getShareStatus()); }
                catch (err) { return null; }
              }
              function runCheck() {
                if (!window.ShiftFuel || typeof window.ShiftFuel.checkShare !== "function") {
                  paint(null);
                  return;
                }
                try { paint(JSON.parse(window.ShiftFuel.checkShare())); }
                catch (err) { paint(null); }
              }
              var today = document.getElementById("viewToday");
              if (today) {
                var block = document.getElementById("shareStatus");
                if (!block) {
                  block = document.createElement("div");
                  block.className = "share-status";
                  block.id = "shareStatus";
                  block.setAttribute("aria-live", "polite");
                  block.innerHTML = '<div class="share-copy" style="flex:1;min-width:0;"><p id="shareSent" style="margin:0;font-size:0.75rem;line-height:1.25;">No meal sent</p><p id="shareAck" style="margin:0;font-size:0.75rem;line-height:1.25;">Not received yet</p></div>';
                }
                if (!block.querySelector("#checkShare")) {
                  var created = document.createElement("button");
                  created.type = "button";
                  created.className = "share-check";
                  created.id = "checkShare";
                  created.textContent = "Check share";
                  block.appendChild(created);
                }
                if (!today.contains(block)) {
                  var title = today.querySelector(".section-title");
                  if (title && title.parentNode) title.parentNode.insertBefore(block, title.nextSibling);
                  else today.insertBefore(block, today.firstChild);
                }
              }
              var button = document.getElementById("checkShare");
              if (button && button.dataset.shareBound !== "1") {
                button.dataset.shareBound = "1";
                button.addEventListener("click", runCheck);
              }
              if (typeof window.ShiftFuelPaintShare !== "function") {
                window.ShiftFuelPaintShare = function () { paint(readStatus()); };
              }
              window.ShiftFuelPaintShare();
            })();
            """;

    private WebView webView;
    private View webHost;
    private int safeTopCss;
    private int safeRightCss;
    private int safeBottomCss;
    private int safeLeftCss;
    private ShiftFuelBridge shiftFuelBridge;
    private ActivityResultLauncher<Set<String>> activityPermissionLauncher;
    private ActivityResultLauncher<Intent> foodScanLauncher;
    private final Handler activityRefreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable activityRefreshTick = new Runnable() {
        @Override
        public void run() {
            refreshActivityOnPage();
            activityRefreshHandler.postDelayed(this, ACTIVITY_REFRESH_MS);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activityPermissionLauncher = registerForActivityResult(
                PermissionController.createRequestPermissionResultContract(),
                granted -> refreshActivityOnPage()
        );
        foodScanLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> deliverFoodScan(result.getData())
        );

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        webHost = findViewById(R.id.webHost);
        webView = findViewById(R.id.webView);

        applyEdgeToEdgeInsets();
        applySystemBarAppearance();
        LogArchive.sync(this);
        configureWebView();
        configureBackNavigation();

        // Pull-to-refresh is off. A downward swipe must not reload the page,
        // including while a sheet is open. Opening the app loads the current page.
        disablePullToRefresh();
        webView.clearCache(true);
        if (isNetworkAvailable()) {
            webView.loadUrl(LIVE_URL);
        } else {
            webView.loadUrl(FALLBACK_URL);
        }
    }

    /**
     * The page paints the whole display, including under the punch hole and the
     * gesture bar. Only the keyboard shrinks the WebView. Safe areas are CSS
     * pixels so the title and tab bar clear those insets.
     */
    private void applyEdgeToEdgeInsets() {
        View content = findViewById(android.R.id.content);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, windowInsets) -> {
            int types = WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout();
            Insets bars = windowInsets.getInsets(types);
            boolean imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime());
            int imeBottom = windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            int keyboard = 0;
            int bottomPx = bars.bottom;
            if (imeVisible && imeBottom > bars.bottom) {
                keyboard = imeBottom;
                bottomPx = 0;
            }
            webHost.setPadding(0, 0, 0, keyboard);
            float density = getResources().getDisplayMetrics().density;
            if (density <= 0f) {
                density = 1f;
            }
            safeTopCss = Math.round(bars.top / density);
            safeRightCss = Math.round(bars.right / density);
            safeBottomCss = Math.round(bottomPx / density);
            safeLeftCss = Math.round(bars.left / density);
            publishScreenInsets();
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(content);
    }

    private void applySystemBarAppearance() {
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean dark = night == Configuration.UI_MODE_NIGHT_YES;
        int canvas = dark ? 0xFF010101 : 0xFFF4F6FA;
        getWindow().setBackgroundDrawable(new ColorDrawable(canvas));
        if (webView != null) {
            webView.setBackgroundColor(canvas);
        }
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(
                getWindow(),
                getWindow().getDecorView()
        );
        controller.setAppearanceLightStatusBars(!dark);
        controller.setAppearanceLightNavigationBars(!dark);
    }

    /**
     * The 1.12 removal dropped SwipeRefreshLayout. This also turns off the
     * WebView's own pull-to-refresh, which otherwise reloads when a sheet
     * pins the page at the top.
     */
    private void disablePullToRefresh() {
        if (webView == null) {
            return;
        }
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.evaluateJavascript(
                "document.documentElement.style.overscrollBehavior='none';"
                        + "if(document.body)document.body.style.overscrollBehavior='none';",
                null
        );
    }

    private void publishScreenInsets() {
        if (webView == null) {
            return;
        }
        String script = "document.documentElement.style.setProperty('--safe-top','" + safeTopCss
                + "px');document.documentElement.style.setProperty('--safe-right','" + safeRightCss
                + "px');document.documentElement.style.setProperty('--safe-bottom','" + safeBottomCss
                + "px');document.documentElement.style.setProperty('--safe-left','" + safeLeftCss
                + "px');";
        webView.evaluateJavascript(script, null);
    }

    @SuppressLint({"SetJavaScriptEnabled", "ObsoleteSdkInt", "AddJavascriptInterface"})
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        if (Build.VERSION.SDK_INT >= 33) {
            settings.setAlgorithmicDarkeningAllowed(false);
        } else if (Build.VERSION.SDK_INT >= 29) {
            settings.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setNestedScrollingEnabled(false);

        shiftFuelBridge = new ShiftFuelBridge(
                getApplicationContext(),
                this::requestActivityAccess,
                this::requestFoodScan,
                this::deliverGemini,
                this::deliverGeminiTest
        );
        webView.addJavascriptInterface(shiftFuelBridge, "ShiftFuel");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(
                    @NonNull WebView view,
                    @NonNull WebResourceRequest request
            ) {
                Uri uri = request.getUrl();
                if (shouldOpenExternally(uri)) {
                    openInBrowser(uri);
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                disablePullToRefresh();
                publishScreenInsets();
                publishShareStatus();
            }

            @Override
            public void onReceivedError(
                    WebView view,
                    WebResourceRequest request,
                    WebResourceError error
            ) {
                if (request != null && request.isForMainFrame()) {
                    if (!isFallbackUrl(request.getUrl())) {
                        view.loadUrl(FALLBACK_URL);
                    }
                }
            }

            @Override
            public void onReceivedHttpError(
                    WebView view,
                    WebResourceRequest request,
                    android.webkit.WebResourceResponse errorResponse
            ) {
                if (request != null && request.isForMainFrame()
                        && errorResponse != null && errorResponse.getStatusCode() >= 400) {
                    if (!isFallbackUrl(request.getUrl())) {
                        view.loadUrl(FALLBACK_URL);
                    }
                }
            }
        });
    }

    private void configureBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    /**
     * Keep GitHub Pages and bundled asset URLs inside the WebView. Restaurant
     * nutrition links (and other off-host http(s) URLs) open in the system browser.
     */
    private boolean shouldOpenExternally(Uri uri) {
        if (uri == null) {
            return false;
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            return false;
        }

        String lower = scheme.toLowerCase(Locale.US);
        if ("file".equals(lower)) {
            return false;
        }

        if ("http".equals(lower) || "https".equals(lower)) {
            String host = uri.getHost();
            return host == null || !PAGES_HOST.equalsIgnoreCase(host);
        }

        return true;
    }

    private boolean isFallbackUrl(Uri uri) {
        return uri != null && FALLBACK_URL.equals(uri.toString());
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager connectivityManager =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null) {
            return false;
        }
        Network network = connectivityManager.getActiveNetwork();
        if (network == null) {
            return false;
        }
        NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    /** Camera scan. Safe to call from the JavaScript bridge thread. */
    void requestFoodScan(String mode) {
        runOnUiThread(() -> {
            Intent intent = new Intent(this, FoodScanActivity.class);
            intent.putExtra(FoodScanActivity.EXTRA_MODE, mode);
            foodScanLauncher.launch(intent);
        });
    }

    private void deliverFoodScan(Intent data) {
        String json = data == null ? null : data.getStringExtra(FoodScanActivity.EXTRA_RESULT);
        if (json == null) {
            json = "{\"ok\":false,\"error\":\"Scan cancelled.\"}";
        }
        String script = "if (window.ShiftFuelOnScan) window.ShiftFuelOnScan(" + JSONObject.quote(json) + ");";
        if (webView != null) {
            webView.post(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(script, null);
                }
            });
        }
    }

    /** Gemini answer for the chat page. Safe to call from a worker thread. */
    void deliverGemini(String json) {
        String payload = json == null
                ? "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Gemini did not answer.\"}"
                : json;
        String script = "if (window.ShiftFuelOnGemini) window.ShiftFuelOnGemini("
                + JSONObject.quote(payload) + ");";
        if (webView != null) {
            webView.post(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(script, null);
                }
            });
        }
    }

    /** Gemini key verification result. Safe to call from a worker thread. */
    void deliverGeminiTest(String json) {
        String payload = json == null
                ? "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Could not verify the Gemini key.\"}"
                : json;
        String script = "if (window.ShiftFuelOnGeminiTest) window.ShiftFuelOnGeminiTest("
                + JSONObject.quote(payload) + ");";
        if (webView != null) {
            webView.post(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(script, null);
                }
            });
        }
    }

    /** Health Connect permission UI. Safe to call from the JavaScript bridge thread. */
    void requestActivityAccess() {
        runOnUiThread(() -> {
            try {
                if (android.os.Build.VERSION.SDK_INT < 28
                        || HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
                    refreshActivityOnPage();
                    return;
                }
                activityPermissionLauncher.launch(ActivityReader.permissions());
            } catch (Throwable ex) {
                Log.w(TAG, "Health Connect permission request did not open", ex);
                refreshActivityOnPage();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        applySystemBarAppearance();
        boolean restored = LogArchive.sync(this);
        if (restored && webView != null) {
            webView.reload();
        }
        if (LogArchive.shouldAsk(this)) {
            LogArchive.markAsked(this);
            LogArchive.ask(this);
        }
        ShiftIronSyncBroadcaster.setShareListener(this::publishShareStatus);
        publishShareStatus();
        activityRefreshHandler.removeCallbacks(activityRefreshTick);
        activityRefreshHandler.post(activityRefreshTick);
    }

    @Override
    protected void onPause() {
        ShiftIronSyncBroadcaster.setShareListener(null);
        activityRefreshHandler.removeCallbacks(activityRefreshTick);
        super.onPause();
    }

    private void publishShareStatus() {
        if (webView == null) {
            return;
        }
        webView.post(() -> {
            if (webView == null) {
                return;
            }
            webView.evaluateJavascript(SHARE_STATUS_SCRIPT, null);
        });
    }

    private void refreshActivityOnPage() {
        if (webView == null) {
            return;
        }
        webView.post(() -> {
            if (webView == null) {
                return;
            }
            webView.evaluateJavascript(
                    "if (window.ShiftFuelRenderActivity) window.ShiftFuelRenderActivity();",
                    null
            );
        });
    }

    private void openInBrowser(Uri uri) {
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        startActivity(intent);
    }

    @Override
    protected void onDestroy() {
        ShiftIronSyncBroadcaster.setShareListener(null);
        activityRefreshHandler.removeCallbacks(activityRefreshTick);
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        if (shiftFuelBridge != null) {
            shiftFuelBridge.close();
            shiftFuelBridge = null;
        }
        super.onDestroy();
    }
}
