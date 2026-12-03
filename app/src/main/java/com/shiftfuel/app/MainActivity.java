package com.shiftfuel.app;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    /** Hosted ShiftFuel guide — replace with your deployed URL before release. */
    public static final String SHIFT_GUIDE_URL = "https://YOUR-HOSTED-URL/index.html";

    private static final Set<String> EXTERNAL_NUTRITION_HOSTS = new HashSet<>(Arrays.asList(
            "www.wawa.com",
            "wawa.com",
            "www.tacobell.com",
            "tacobell.com",
            "www.wingstop.com",
            "wingstop.com",
            "www.chick-fil-a.com",
            "chick-fil-a.com",
            "www.bk.com",
            "bk.com",
            "www.burgerking.com",
            "burgerking.com",
            "www.wendys.com",
            "wendys.com"
    ));

    private WebView webView;
    private SwipeRefreshLayout swipeRefresh;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        swipeRefresh = findViewById(R.id.swipeRefresh);
        webView = findViewById(R.id.webView);

        applyEdgeToEdgeInsets();
        configureWebView();
        configureBackNavigation();

        swipeRefresh.setOnRefreshListener(webView::reload);
        webView.loadUrl(SHIFT_GUIDE_URL);
    }

    private void applyEdgeToEdgeInsets() {
        View content = findViewById(android.R.id.content);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            swipeRefresh.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(content);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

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
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                swipeRefresh.setRefreshing(true);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                swipeRefresh.setRefreshing(false);
            }

            @Override
            public void onReceivedError(
                    WebView view,
                    WebResourceRequest request,
                    WebResourceError error
            ) {
                if (request.isForMainFrame()) {
                    swipeRefresh.setRefreshing(false);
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

    private boolean shouldOpenExternally(Uri uri) {
        if (uri == null) {
            return false;
        }

        String scheme = uri.getScheme();
        if (scheme != null) {
            String lower = scheme.toLowerCase(Locale.US);
            if (!"http".equals(lower) && !"https".equals(lower)) {
                return true;
            }
        }

        if (isShiftGuideUrl(uri)) {
            return false;
        }

        String host = uri.getHost();
        if (host == null) {
            return false;
        }

        String normalized = host.toLowerCase(Locale.US);
        if (EXTERNAL_NUTRITION_HOSTS.contains(normalized)) {
            return true;
        }

        for (String known : EXTERNAL_NUTRITION_HOSTS) {
            if (normalized.endsWith("." + known)) {
                return true;
            }
        }
        return false;
    }

    private boolean isShiftGuideUrl(Uri uri) {
        Uri guide = Uri.parse(SHIFT_GUIDE_URL);
        String guideHost = guide.getHost();
        String host = uri.getHost();
        if (guideHost == null || host == null) {
            return false;
        }
        return guideHost.equalsIgnoreCase(host);
    }

    private void openInBrowser(Uri uri) {
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        startActivity(intent);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
