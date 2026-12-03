package app.hayase;

import android.app.Dialog;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebChromeClient;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.RelativeLayout;
import android.widget.Toast;
import android.util.Log;

import com.android.volley.RequestQueue;
import com.android.volley.toolbox.Volley;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.JSArray;
import androidx.browser.customtabs.CustomTabsClient;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import net.hampoelz.capacitor.nodejs.CapacitorNodeJSPlugin;
import net.hampoelz.capacitor.nodejs.CapacitorNodeJS;

import java.io.IOException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends BridgeActivity {
  private final Map<WebView, Dialog> popupDialogs = new HashMap<>();
  protected RequestQueue queue = null;

  private static final int FILE_CHOOSER_REQUEST_CODE = 61453;
  private static final int CUSTOM_TAB_REQUEST_CODE = 61454;
  private ValueCallback<Uri[]> filePathCallback;
  private boolean isFullscreen = false;
  private boolean isPreloadAtDocumentStart = false;

  private static final long RENDER_PROCESS_RESTART_INTERVAL_MS = 30000;
  private static long lastRenderProcessGoneTime = 0;

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);

    if (requestCode != FILE_CHOOSER_REQUEST_CODE) {
      return;
    }

    if (filePathCallback == null) {
      return;
    }

    Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
    filePathCallback.onReceiveValue(results);
    filePathCallback = null;
  }

  private void startNodeEngineWithCustomArgs() {
    try {
      CapacitorNodeJSPlugin capacitorNodeJS = (CapacitorNodeJSPlugin) getBridge().getPlugin("CapacitorNodeJS")
          .getInstance();

      Field f = CapacitorNodeJSPlugin.class.getDeclaredField("implementation");
      f.setAccessible(true);
      CapacitorNodeJS implementation = (CapacitorNodeJS) f.get(capacitorNodeJS);

      String[] nodeArgs = new String[] {
        "--disallow-code-generation-from-strings",
        "--disable-proto=throw",
        "--frozen-intrinsics",
        "--openssl-legacy-provider"
      };

      Method m = CapacitorNodeJS.class.getDeclaredMethod(
          "startEngine",
          com.getcapacitor.PluginCall.class,
          String.class,
          String.class,
          String[].class,
          Map.class);
      m.setAccessible(true);
      m.invoke(implementation, null, "nodejs", null, nodeArgs, new HashMap<>());
      Log.i("NodeJS", "Started NodeJS engine with custom args");
    } catch (Exception e) {
      Log.e("NodeJS", "Failed to start NodeJS engine with custom args", e);
    }
  }

  @Override
  public void onDestroy() {
    try {
      CapacitorNodeJSPlugin capacitorNodeJS = (CapacitorNodeJSPlugin) getBridge().getPlugin("CapacitorNodeJS")
          .getInstance();
      Field f = CapacitorNodeJSPlugin.class.getDeclaredField("implementation");
      f.setAccessible(true);
      CapacitorNodeJS implementation = (CapacitorNodeJS) f.get(capacitorNodeJS);
      Method m = CapacitorNodeJS.class.getDeclaredMethod("sendMessage", String.class, String.class, JSArray.class);
      m.setAccessible(true);
      m.invoke(implementation, "EVENT_CHANNEL", "destroy", new JSArray());
      Log.i("Destroy", "Sent destroy message to NodeJS");
    } catch (Exception e) {
      Log.e("Destroy", "Failed to send destroy message to NodeJS", e);
    }

    if (queue != null) {
      queue.stop();
    }

    super.onDestroy();
  }

  private static boolean isAppUrl(String url) {
    if (url == null) {
      return false;
    }
    Uri uri = Uri.parse(url);
    String host = uri.getHost();
    return ("https".equals(uri.getScheme()) && "hayase.app".equals(host))
        || ("http".equals(uri.getScheme()) && "localhost".equals(host));
  }

  private static String getHeaderIgnoreCase(Map<String, String> headers, String name) {
    for (Map.Entry<String, String> entry : headers.entrySet()) {
      if (name.equalsIgnoreCase(entry.getKey())) {
        return entry.getValue();
      }
    }
    return null;
  }

  @Override
  public boolean dispatchKeyEvent(android.view.KeyEvent event) {
    WebView webView = getBridge() != null ? getBridge().getWebView() : null;

    boolean isPopupOpen = false;
    for (Dialog dialog : popupDialogs.values()) {
      if (dialog.isShowing()) {
        isPopupOpen = true;
        break;
      }
    }

    if (!isPopupOpen && !isFullscreen && webView != null && !webView.hasFocus()) {
      webView.requestFocus();
    }

    return super.dispatchKeyEvent(event);
  }

  @Override
  public void onCreate(Bundle savedInstanceState) {
    this.queue = Volley.newRequestQueue(this);
    registerPlugin(MediaNotificationPlugin.class);
    // registerPlugin(EngagePlugin.class);
    registerPlugin(FilesystemPlugin.class);
    registerPlugin(CorsProxyPlugin.class);
    registerPlugin(AccentColorPlugin.class);
    // registerPlugin(WakeLockPlugin.class);

    super.onCreate(savedInstanceState);

    // super.onCreate starts the first page load. The page commits only after onCreate returns.
    addPreloadScript(getBridge().getWebView());

    startNodeEngineWithCustomArgs();

    try {
      WebView.setWebContentsDebuggingEnabled(true);
      // Attempt to set command line flags (may not work on all devices/versions, if
      // at all)
      String commandLine = "--enable-blink-features=AudioVideoTracks --enable-experimental-web-platform-features";
      System.setProperty("chromium.command_line", commandLine);
    } catch (Exception e) {
      e.printStackTrace();
    }

    final WebView webView = getBridge().getWebView();
    webView.setBackgroundColor(Color.TRANSPARENT);
    webView.setFocusable(true);
    webView.setFocusableInTouchMode(true);
    webView.requestFocus();
    View webViewParent = (View) webView.getParent();
    if (webViewParent != null) {
      webViewParent.setBackgroundColor(Color.TRANSPARENT);
      // Capacitor 8 SystemBars may apply top/bottom padding to this parent view,
      // which shows up as opaque bars. Keep padding zero so content can extend
      // behind transparent system bars.
      ViewCompat.setOnApplyWindowInsetsListener(webViewParent, (v, insets) -> {
        v.setPadding(0, 0, 0, 0);
        return insets;
      });
      ViewCompat.requestApplyInsets(webViewParent);
    }

    AppUpdater.downloadAndInstallApk(this, "https://api.hayase.watch/latest");

    WebSettings settings = webView.getSettings();
    settings.setSupportMultipleWindows(true);
    settings.setJavaScriptCanOpenWindowsAutomatically(true);
    settings.setMediaPlaybackRequiresUserGesture(false);
    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
    settings.setUseWideViewPort(true);
    settings.setLoadWithOverviewMode(true);
    settings.setTextZoom(100);
    settings.setMinimumFontSize(0);
    settings.setMinimumLogicalFontSize(0);
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(false);
    settings.setSafeBrowsingEnabled(true);

    webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
        try {
        if (url != null && url.startsWith("data:")) {
          handleDataDownload(url, mimeType);
          return;
        }

        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
      } catch (Exception e) {
        Log.e("Download", "Failed to open download URL", e);
      }
    });

    configureSystemBars();

    // Set user agent to include AndroidTV if device supports Leanback or was
    // launched with LEANBACK_LAUNCHER
    boolean isLeanback = getPackageManager().hasSystemFeature("android.software.leanback")
        || getPackageManager().hasSystemFeature("android.software.leanback_only");
    boolean isLeanbackIntent = false;
    if (getIntent() != null && getIntent().getCategories() != null) {
      isLeanbackIntent = getIntent().getCategories().contains("android.intent.category.LEANBACK_LAUNCHER");
    }
    if (isLeanback || isLeanbackIntent) {
      String ua = settings.getUserAgentString();
      if (!ua.contains("AndroidTV")) {
        settings.setUserAgentString(ua + " AndroidTV");
      }
    }

    webView.setWebViewClient(new WebViewClient() {
      // onPageFinished also runs for a load that failed.
      private boolean appLoadFailed = false;

      @Override
      public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
        super.onPageStarted(view, url, favicon);
        // This client replaces BridgeWebViewClient. Remove the plugin listeners of the previous page, as BridgeWebViewClient does.
        getBridge().reset();
        if (isAppUrl(url)) {
          appLoadFailed = false;
        }
      }

      @Override
      public void onPageFinished(WebView view, String url) {
        // Only inject JavaScript for allowed URLs.
        super.onPageFinished(view, url);
        if (isAppUrl(url) && !appLoadFailed) {
          if (!isPreloadAtDocumentStart) {
            injectJavaScript(view);
          }
          configureSystemBars();
          getSharedPreferences("hayase", MODE_PRIVATE).edit().putBoolean("sw_installed", true).apply();
        }
      }

      @Override
      public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) {
          return super.shouldInterceptRequest(view, request);
        }

        String urlString = request.getUrl().toString();

        boolean isMAL = urlString.startsWith("https://myanimelist.net/v1/oauth2")
            || urlString.startsWith("https://api.myanimelist.net/v2/");

        boolean isAL = urlString.startsWith("https://graphql.anilist.co");

        boolean isCorsProxy = CorsProxyPlugin.isCorsEnabled(urlString);

        if (!isMAL && !isAL && !isCorsProxy) {
          return super.shouldInterceptRequest(view, request);
        }

        boolean isOptions = "OPTIONS".equals(request.getMethod());

        if (isAL && !isOptions) {
          return super.shouldInterceptRequest(view, request);
        }

        Map<String, String> requestHeaders = request.getRequestHeaders();

        // A request with credentials does not accept a wildcard, so use the values of the request.
        Map<String, String> corsHeaders = new HashMap<>();
        String origin = getHeaderIgnoreCase(requestHeaders, "Origin");
        if (origin != null) {
          corsHeaders.put("Access-Control-Allow-Origin", origin);
          corsHeaders.put("Access-Control-Allow-Credentials", "true");
          corsHeaders.put("Vary", "Origin");
        } else {
          corsHeaders.put("Access-Control-Allow-Origin", "*");
        }
        String requestedHeaders = getHeaderIgnoreCase(requestHeaders, "Access-Control-Request-Headers");
        corsHeaders.put("Access-Control-Allow-Headers", requestedHeaders != null ? requestedHeaders : "*");
        corsHeaders.put("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS, PATCH");
        corsHeaders.put("Access-Control-Max-Age", "86400");

        // Override MAL and custom CORS preflight requests
        if (isOptions) {
          corsHeaders.put("Cache-Control", "public, max-age=86400");
          return new WebResourceResponse("application/json", "UTF-8", 200, "OK", corsHeaders, null);
        }

        // Rewrite MAL and custom CORS responses
        HttpURLConnection connection = null;
        try {
          String originalUrl = urlString;
          URL url;
          String requestBody = null;

          // Extract query parameters and convert them to request body for POST/PATCH
          // requests, because Android requests don't contain the body in the
          // request object... bruh
          if ("POST".equals(request.getMethod()) || "PATCH".equals(request.getMethod())) {
            java.net.URI uri = new java.net.URI(originalUrl);
            String query = uri.getRawQuery();

            if (query != null && !query.isEmpty()) {
              // Remove query parameters from URL for the actual request
              String baseUrl = originalUrl.substring(0, originalUrl.indexOf('?'));
              url = new URL(baseUrl);

              // Use the query string as the request body
              requestBody = query;
            } else {
              url = new URL(originalUrl);
            }
          } else {
            url = new URL(originalUrl);
          }

          connection = (HttpURLConnection) url.openConnection();
          connection.setConnectTimeout(15000);
          connection.setReadTimeout(30000);

          for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
            // Without this header, the connection decompresses the response itself.
            if ("Accept-Encoding".equalsIgnoreCase(entry.getKey())) {
              continue;
            }
            connection.setRequestProperty(entry.getKey(), entry.getValue());
          }

          // Set the request method
          connection.setRequestMethod(request.getMethod());

          // Send the request body for POST/PATCH requests
          if (requestBody != null && ("POST".equals(request.getMethod()) || "PATCH".equals(request.getMethod()))) {
            connection.setDoOutput(true);

            // Write the request body
            try (java.io.OutputStream os = connection.getOutputStream()) {
              byte[] input = requestBody.getBytes("UTF-8");
              os.write(input, 0, input.length);
            }
          }

          int statusCode = connection.getResponseCode();
          if (statusCode < 100 || (statusCode >= 300 && statusCode < 400)) {
            connection.disconnect();
            return super.shouldInterceptRequest(view, request);
          }

          String reasonPhrase = connection.getResponseMessage();
          if (reasonPhrase == null || reasonPhrase.isEmpty()) {
            reasonPhrase = "Unknown";
          }

          String mimeType = connection.getContentType();
          String encoding = connection.getContentEncoding();

          // Use getErrorStream() for errors, getInputStream() for success
          InputStream responseStream;
          if (statusCode >= 200 && statusCode < 300) {
            responseStream = connection.getInputStream();
          } else {
            responseStream = connection.getErrorStream();
            // If errorStream is also null, create an empty stream
            if (responseStream == null) {
              responseStream = new java.io.ByteArrayInputStream(new byte[0]);
            }
          }

          // Header names have no fixed case. The CORS headers must replace the headers of the server.
          Map<String, String> responseHeaders = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
          responseHeaders.put("Cache-Control", "public, max-age=86400");
          Map<String, List<String>> headerFields = connection.getHeaderFields();
          for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
            if (entry.getKey() != null) {
              responseHeaders.put(entry.getKey(), String.join(", ", entry.getValue()));
            }
          }
          responseHeaders.putAll(corsHeaders);

          return new WebResourceResponse(
              mimeType != null && !mimeType.isEmpty() ? mimeType : "application/json",
              encoding != null ? encoding : "UTF-8",
              statusCode,
              reasonPhrase,
              responseHeaders,
              responseStream);

        } catch (Exception e) {
          Log.e("WebViewClient", "Error occurred while intercepting request", e);
          if (connection != null) {
            connection.disconnect();
          }
          return super.shouldInterceptRequest(view, request);
        }
      }

      private void showErrorPage(WebView view) {
        String errorHtml = "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1'>"
            + "<style>*{margin:0;padding:0;box-sizing:border-box}html,body{height:100%;background:#000;display:flex;align-items:center;justify-content:center;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;padding:24px}"
            + ".msg{color:#fff;text-align:center;max-width:400px}.msg h1{font-size:20px;font-weight:600;margin-bottom:12px;line-height:1.4}"
            + ".msg p{font-size:15px;color:#999;line-height:1.5}</style></head><body>"
            + "<div class='msg'><h1>First load requires an internet connection</h1>"
            + "<p>Please connect to the internet and restart the app to set up Hayase for the first time.</p></div></body></html>";
        view.loadDataWithBaseURL(null, errorHtml, "text/html", "UTF-8", null);
      }

      @Override
      public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        if (request.isForMainFrame() && isAppUrl(request.getUrl().toString())) {
          appLoadFailed = true;
          SharedPreferences prefs = getSharedPreferences("hayase", MODE_PRIVATE);
          if (!prefs.getBoolean("sw_installed", false)) {
            showErrorPage(view);
          }
        }
      }

      @Override
      public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
        Log.e("WebView", "Render process gone for " + view.getUrl() + ". Did it crash? " + detail.didCrash());

        // A WebView without a render process cannot be used again, so make a new activity.
        long now = android.os.SystemClock.elapsedRealtime();
        boolean isRepeatedCrash = lastRenderProcessGoneTime != 0
            && now - lastRenderProcessGoneTime < RENDER_PROCESS_RESTART_INTERVAL_MS;
        lastRenderProcessGoneTime = now;

        if (isRepeatedCrash) {
          Toast.makeText(MainActivity.this, "Hayase stopped because the WebView failed again", Toast.LENGTH_LONG).show();
          finish();
        } else {
          recreate();
        }

        return true; // Prevent the app from crashing
      }
    });

    // make js window.open() work just like in a browser
    webView.setWebChromeClient(new WebChromeClient() {
      // these 2 overrides are needed to re-implement fullscreen mode which breaks by
      // overriding chromeClient
      private View mCustomView;
      private WebChromeClient.CustomViewCallback mCustomViewCallback;
      private int mOriginalSystemUiVisibility;

      @Override
      public void onShowCustomView(View view, CustomViewCallback callback) {
        if (mCustomView != null) {
          callback.onCustomViewHidden();
          return;
        }
        mCustomView = view;
        mCustomViewCallback = callback;

        // Add the custom view to the main content view, not decor view, to preserve
        // insets
        ViewGroup contentView = findViewById(android.R.id.content);
        contentView.addView(mCustomView, new RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.MATCH_PARENT));

        setFullscreenMode(true);
      }

      @Override
      public void onHideCustomView() {
        if (mCustomView == null) {
          return;
        }
        ((ViewGroup) mCustomView.getParent()).removeView(mCustomView);
        mCustomView = null;
        if (mCustomViewCallback != null) {
          mCustomViewCallback.onCustomViewHidden();
        }

        setFullscreenMode(false);
        WebView mainWebView = getBridge() != null ? getBridge().getWebView() : null;
        if (mainWebView != null) {
          mainWebView.requestFocus();
        }
      }

      @Override
      public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
        // The system browser has the cookies and the saved passwords of the user.
        String customTabsPackage = CustomTabsClient.getPackageName(MainActivity.this, null);
        if (customTabsPackage != null) {
          // onCreateWindow does not supply the URL. This WebView receives the first navigation.
          WebView urlCaptureWebView = new WebView(MainActivity.this);
          urlCaptureWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView captureView, WebResourceRequest request) {
              int sheetHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.85);
              CustomTabsIntent customTabsIntent = new CustomTabsIntent.Builder()
                  .setInitialActivityHeightPx(sheetHeight)
                  .setToolbarCornerRadiusDp(16)
                  .setUrlBarHidingEnabled(true)
                  .build();
              customTabsIntent.intent.setPackage(customTabsPackage);
              customTabsIntent.intent.setData(request.getUrl());
              // A browser shows a partial-height tab only for startActivityForResult or a session.
              startActivityForResult(customTabsIntent.intent, CUSTOM_TAB_REQUEST_CODE);
              view.post(captureView::destroy);
              return true;
            }
          });
          ((WebView.WebViewTransport) resultMsg.obj).setWebView(urlCaptureWebView);
          resultMsg.sendToTarget();
          return true;
        }

        WebView popupWebView = new WebView(MainActivity.this);
        WebSettings webSettings = popupWebView.getSettings();

        WebSettings mainSettings = view.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(mainSettings.getDomStorageEnabled()); // AL requires this LOL
        webSettings.setAllowContentAccess(mainSettings.getAllowContentAccess());

        // Set the same WebChromeClient as the main WebView so window.close() works,
        // IMPORTANT
        popupWebView.setWebChromeClient(this);
        popupWebView.setWebViewClient(new WebViewClient() {
          @Override
          public boolean shouldOverrideUrlLoading(WebView popupView, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (!"hayase".equals(uri.getScheme())) return false;

            // Use the same path as a redirect from the system browser.
            MainActivity.this.onNewIntent(new Intent(Intent.ACTION_VIEW, uri));
            Dialog dialog = popupDialogs.get(popupView);
            if (dialog != null) dialog.dismiss();
            return true;
          }

          @Override
          public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            Log.e("WebViewPopup", "Render process gone. Did it crash? " + detail.didCrash());

            Dialog dialog = popupDialogs.get(view);
            if (dialog != null) {
              dialog.dismiss();
            }

            return true; // Prevent the app from crashing
          }
        });

        final Dialog dialog = new Dialog(MainActivity.this);
        dialog.setContentView(popupWebView);
        dialog.show();

        android.view.Window window = dialog.getWindow();
        if (window != null) {
          android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
          int width = (int) (metrics.widthPixels - 30);
          window.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        popupDialogs.put(popupWebView, dialog);

        dialog.setOnDismissListener(dialogInterface -> {
          popupWebView.destroy();
          popupDialogs.remove(popupWebView);
          view.requestFocus();
        });

        // The system needs a WebView to be returned for the window creation.
        // We pass our new popup WebView back via the result message.
        WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
        transport.setWebView(popupWebView);
        resultMsg.sendToTarget();
        // We return true to indicate that we have handled the new window creation.
        return true;
      }

      @Override
      public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
        // Cancel any previous callback.
        if (MainActivity.this.filePathCallback != null) {
          MainActivity.this.filePathCallback.onReceiveValue(null);
        }
        MainActivity.this.filePathCallback = filePathCallback;

        Intent intent;
        try {
          intent = fileChooserParams.createIntent();
        } catch (Exception e) {
          MainActivity.this.filePathCallback = null;
          return false;
        }

        try {
          startActivityForResult(intent, FILE_CHOOSER_REQUEST_CODE);
          return true;
        } catch (ActivityNotFoundException e) {
          MainActivity.this.filePathCallback.onReceiveValue(null);
          MainActivity.this.filePathCallback = null;
          return false;
        }
      }

      // Also handle closing the popup window from JavaScript (e.g., window.close()),
      // might not be needed
      @Override
      public void onCloseWindow(WebView window) {
        super.onCloseWindow(window);
        Dialog dialog = popupDialogs.get(window);
        if (dialog != null && dialog.isShowing()) {
          dialog.dismiss();
        }
      }
    });
  }

  // Keep system bars visible and transparent.
  private void configureSystemBars() {
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      getWindow().setStatusBarContrastEnforced(false);
      getWindow().setNavigationBarContrastEnforced(false);
    }

    setFullscreenMode(isFullscreen);
  }

  private void setFullscreenMode(boolean fullscreen) {
    isFullscreen = fullscreen;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
      if (controller == null) return;

      if (fullscreen) {
        controller.setSystemBarsBehavior(
          WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.statusBars());
        controller.hide(WindowInsetsCompat.Type.navigationBars());
      } else {
        controller.show(WindowInsetsCompat.Type.statusBars());
        controller.show(WindowInsetsCompat.Type.navigationBars());
      }
      return;
    }

    View decorView = getWindow().getDecorView();
    if (fullscreen) {
      decorView.setSystemUiVisibility(
        View.SYSTEM_UI_FLAG_FULLSCREEN
        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    } else {
      decorView.setSystemUiVisibility(
        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
  }

  private void addPreloadScript(WebView webView) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
      Log.w("Preload", "DOCUMENT_START_SCRIPT is not supported, preload.js runs on page finish");
      return;
    }

    String jsCode = readPreloadScript();
    if (jsCode == null) {
      return;
    }

    // Use the same origin rule as the Capacitor bridge script.
    String appOrigin = Uri.parse(getBridge().getAppUrl()).buildUpon().path(null).fragment(null).clearQuery().build().toString();
    try {
      WebViewCompat.addDocumentStartJavaScript(webView, jsCode, Collections.singleton(appOrigin));
      isPreloadAtDocumentStart = true;
    } catch (IllegalArgumentException e) {
      Log.e("Preload", "Failed to add preload.js as a document start script for " + appOrigin, e);
    }
  }

  private String readPreloadScript() {
    try {
      InputStream inputStream = getAssets().open("public/preload.js");
      byte[] buffer = new byte[inputStream.available()];
      inputStream.read(buffer);
      inputStream.close();

      return new String(buffer, StandardCharsets.UTF_8);
    } catch (IOException e) {
      e.printStackTrace();
      return null;
    }
  }

  private void injectJavaScript(WebView webView) {
    String jsCode = readPreloadScript();
    if (jsCode == null) {
      return;
    }

    // The 'null' second argument is a callback that we don't need here.
    webView.evaluateJavascript(jsCode, null);
  }

  private void handleDataDownload(String url, String mimeType) throws Exception {
    int commaIndex = url.indexOf(',');
    if (commaIndex == -1) return;

    String payload = url.substring(commaIndex + 1);
    byte[] bytes = url.substring(5, commaIndex).contains(";base64")
        ? Base64.decode(payload, Base64.DEFAULT)
        : Uri.decode(payload).getBytes(StandardCharsets.UTF_8);

    String extension = mimeType != null && mimeType.contains("/")
        ? mimeType.substring(mimeType.indexOf('/') + 1)
        : "bin";
    String fileName = "download_" + System.currentTimeMillis() + "." + extension;

    File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    downloadDir.mkdirs();
    
    try (FileOutputStream fos = new FileOutputStream(new File(downloadDir, fileName))) {
      fos.write(bytes);
    }

    runOnUiThread(() -> Toast.makeText(this, "Downloaded: " + fileName, Toast.LENGTH_SHORT).show());
  }
}