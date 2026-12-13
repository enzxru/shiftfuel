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
                this::requestFoodScan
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
        activityRefreshHandler.removeCallbacks(activityRefreshTick);
        activityRefreshHandler.post(activityRefreshTick);
    }

    @Override
    protected void onPause() {
        activityRefreshHandler.removeCallbacks(activityRefreshTick);
        super.onPause();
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
