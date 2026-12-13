package com.aboezzat.share;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.graphics.Color;

/** Premium Dropyk-inspired in-app sharing experience. The original project is GPL-3.0;
 * this independently adapted screen preserves attribution in the bundled HTML asset. */
public final class FileShareHubActivity extends Activity {
    private WebView webView;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.rgb(14, 19, 42));
        getWindow().setNavigationBarColor(Color.rgb(14, 19, 42));
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(14, 19, 42));
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        webView.setSaveEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setBackgroundColor(Color.rgb(14, 19, 42));
        webView.addJavascriptInterface(new ShareBridge(), "AboShare");
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return true; }
        });
        webView.setWebChromeClient(new WebChromeClient());
        root.addView(webView, new FrameLayout.LayoutParams(-1, -1));
        ProgressBar progress = new ProgressBar(this);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER);
        root.addView(progress, pp);
        setContentView(root);
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return true; }
        });
        if (state != null && webView.restoreState(state) != null) {
            progress.setVisibility(View.GONE);
        } else {
            webView.loadUrl("file:///android_asset/share_hub.html");
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        if (webView != null) webView.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    private final class ShareBridge {
        @JavascriptInterface public void send() { runOnUiThread(() -> openMainAction("open_share_send")); }
        @JavascriptInterface public void receive() { runOnUiThread(() -> openMainAction("open_share_receive")); }
        @JavascriptInterface public void close() { runOnUiThread(FileShareHubActivity.this::finish); }
    }

    private void openMainAction(String action) {
        Intent intent = new Intent(this, MainActivity.class);
        // Bring the existing Cast screen forward without destroying this share hub.
        // Back from the send/receive flow returns the user to the sharing section.
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putExtra(action, true);
        startActivity(intent);
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack(); else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (webView != null) { webView.removeJavascriptInterface("AboShare"); webView.destroy(); webView = null; }
        super.onDestroy();
    }
}
