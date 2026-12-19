package com.cxcc012.pepwordcards;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.os.Message;
import android.webkit.WebResourceResponse;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONArray;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String AUDIO_HOST = "dict.youdao.com";
    private static final String AUDIO_DIR = "audio/";
    private static final String REPOSITORY_URL =
            "https://github.com/cxcc012/pep-word-cards-html";
    private static final String DOMESTIC_PAGE_URL =
            "https://37p7p8zqcrvgy7lqiis.traesite.cn/";

    private static final int BUTTON_MARGIN_DP = 16;
    private static final String ADDRESS_PREFS = "address_history";
    private static final String ADDRESS_ITEMS = "items";
    private static final int MAX_ADDRESS_HISTORY = 10;
    private static final long VERSION_TAP_WINDOW_MS = 2000L;

    private WebView webView;
    private WebView browserWebView;
    private TextView settingsButton;
    private TextView versionText;
    private UpdateManager updateManager;
    private int versionTapCount;
    private long lastVersionTapAt;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout rootView = new FrameLayout(this);
        webView = new WebView(this);
        rootView.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        browserWebView = new WebView(this);
        browserWebView.setBackgroundColor(Color.WHITE);
        browserWebView.setVisibility(View.GONE);
        rootView.addView(browserWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        WebSettings browserSettings = browserWebView.getSettings();
        browserSettings.setJavaScriptEnabled(true);
        browserSettings.setDomStorageEnabled(true);
        browserSettings.setAllowFileAccess(false);
        browserSettings.setAllowContentAccess(false);
        browserWebView.setWebViewClient(new WebViewClient());
        browserWebView.setWebChromeClient(new WebChromeClient());

        settingsButton = createSettingsButton();
        FrameLayout.LayoutParams buttonParams = new FrameLayout.LayoutParams(dp(48), dp(48));
        buttonParams.gravity = Gravity.BOTTOM | Gravity.END;
        int margin = dp(BUTTON_MARGIN_DP);
        buttonParams.setMargins(margin, margin, margin, margin);
        rootView.addView(settingsButton, buttonParams);

        versionText = createVersionText();
        FrameLayout.LayoutParams versionParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        versionParams.gravity = Gravity.BOTTOM | Gravity.START;
        versionParams.setMargins(margin, margin, margin, margin);
        rootView.addView(versionText, versionParams);

        setContentView(rootView);
        enterFullscreen();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(Uri.parse(url));
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse local = serveLocalAudio(request.getUrl());
                return local != null ? local : super.shouldInterceptRequest(view, request);
            }

            @Override
            @SuppressWarnings("deprecation")
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                WebResourceResponse local = serveLocalAudio(Uri.parse(url));
                return local != null ? local : super.shouldInterceptRequest(view, url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                          Message resultMsg) {
                WebView popup = new WebView(view.getContext());
                popup.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        openExternal(request.getUrl());
                        return true;
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public boolean shouldOverrideUrlLoading(WebView v, String url) {
                        openExternal(Uri.parse(url));
                        return true;
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(popup);
                resultMsg.sendToTarget();
                return true;
            }
        });

        if (Build.VERSION.SDK_INT >= 35) {
            View.OnApplyWindowInsetsListener insetsListener = new View.OnApplyWindowInsetsListener() {
                @Override
                @SuppressWarnings("deprecation")
                public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                    view.setPadding(
                            insets.getSystemWindowInsetLeft(),
                            insets.getSystemWindowInsetTop(),
                            insets.getSystemWindowInsetRight(),
                            insets.getSystemWindowInsetBottom());
                    if (settingsButton != null) {
                        ViewGroup.LayoutParams params = settingsButton.getLayoutParams();
                        if (params instanceof FrameLayout.LayoutParams) {
                            ((FrameLayout.LayoutParams) params).bottomMargin =
                                    dp(BUTTON_MARGIN_DP) + insets.getSystemWindowInsetBottom();
                            settingsButton.setLayoutParams(params);
                        }
                    }
                    if (versionText != null) {
                        ViewGroup.LayoutParams params = versionText.getLayoutParams();
                        if (params instanceof FrameLayout.LayoutParams) {
                            ((FrameLayout.LayoutParams) params).bottomMargin =
                                    dp(BUTTON_MARGIN_DP) + insets.getSystemWindowInsetBottom();
                            versionText.setLayoutParams(params);
                        }
                    }
                    return insets;
                }
            };
            webView.setOnApplyWindowInsetsListener(insetsListener);
            browserWebView.setOnApplyWindowInsetsListener(insetsListener);
        }

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl("file:///android_asset/index.html");
        }

        updateManager = new UpdateManager(this);
        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (browserWebView.getVisibility() == View.VISIBLE) {
                    showWordCards();
                } else {
                    showSettingsDialog();
                }
            }
        });
        versionText.setOnClickListener(v -> {
            long now = SystemClock.uptimeMillis();
            if (now - lastVersionTapAt > VERSION_TAP_WINDOW_MS) versionTapCount = 0;
            lastVersionTapAt = now;
            versionTapCount++;
            if (versionTapCount >= 5) {
                versionTapCount = 0;
                showAddressDialog();
            }
        });
        updateManager.start();
    }

    private TextView createSettingsButton() {
        TextView button = new TextView(this);
        button.setText("设置");
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        button.setContentDescription("设置");
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(Color.parseColor("#2F6FED"));
        button.setBackground(background);
        button.setElevation(dp(4));
        return button;
    }

    private TextView createVersionText() {
        TextView view = new TextView(this);
        view.setText("v" + BuildConfig.VERSION_NAME);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        view.setTextColor(Color.parseColor("#7A8494"));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(10), dp(8), dp(10), dp(8));
        view.setContentDescription("当前版本 " + BuildConfig.VERSION_NAME);
        return view;
    }

    private void showAddressDialog() {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(8), dp(20), 0);

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        content.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final ArrayList<String> history = getAddressHistory();
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setView(content)
                .setPositiveButton("打开", null)
                .setNegativeButton("取消", null);
        if (!history.isEmpty()) builder.setNeutralButton("删除", null);
        final AlertDialog dialog = builder.create();

        if (!history.isEmpty()) {
            ListView list = new ListView(this);
            list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, history));
            list.setOnItemClickListener((parent, view, position, id) -> {
                dialog.dismiss();
                openAddress(history.get(position));
            });
            content.addView(list, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));
        }

        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String url = normalizeAddress(input.getText().toString());
                if (url == null) {
                    input.setError("请输入有效网址");
                    return;
                }
                dialog.dismiss();
                openAddress(url);
            });
            if (!history.isEmpty()) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    dialog.dismiss();
                    showAddressHistoryManager();
                });
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
        }
    }

    private ArrayList<String> getAddressHistory() {
        ArrayList<String> items = new ArrayList<>();
        try {
            String raw = getSharedPreferences(ADDRESS_PREFS, MODE_PRIVATE)
                    .getString(ADDRESS_ITEMS, "[]");
            JSONArray saved = new JSONArray(raw);
            for (int i = 0; i < saved.length(); i++) {
                String url = saved.optString(i, "");
                if (!url.isEmpty()) items.add(url);
            }
        } catch (Exception ignored) {
        }
        return items;
    }

    private void rememberAddress(String url) {
        ArrayList<String> items = getAddressHistory();
        items.remove(url);
        items.add(0, url);
        while (items.size() > MAX_ADDRESS_HISTORY) items.remove(items.size() - 1);
        saveAddressHistory(items);
    }

    private void saveAddressHistory(ArrayList<String> items) {
        JSONArray saved = new JSONArray();
        for (String item : items) saved.put(item);
        getSharedPreferences(ADDRESS_PREFS, MODE_PRIVATE).edit()
                .putString(ADDRESS_ITEMS, saved.toString()).apply();
    }

    /** 历史记录左下角的删除入口：勾选删除指定条目，或一次性清空全部。 */
    private void showAddressHistoryManager() {
        if (isFinishing() || isDestroyed()) return;
        final ArrayList<String> items = getAddressHistory();
        if (items.isEmpty()) {
            Toast.makeText(this, "暂无历史记录", Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean[] checked = new boolean[items.size()];
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("删除历史记录")
                .setMultiChoiceItems(items.toArray(new String[0]), checked,
                        (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("删除所选", null)
                .setNeutralButton("全部删除", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                ArrayList<String> remain = new ArrayList<>();
                int removed = 0;
                for (int i = 0; i < items.size(); i++) {
                    if (checked[i]) {
                        removed++;
                    } else {
                        remain.add(items.get(i));
                    }
                }
                if (removed == 0) {
                    Toast.makeText(this, "请先勾选要删除的记录", Toast.LENGTH_SHORT).show();
                    return;
                }
                saveAddressHistory(remain);
                dialog.dismiss();
                Toast.makeText(this, "已删除 " + removed + " 条", Toast.LENGTH_SHORT).show();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                saveAddressHistory(new ArrayList<>());
                dialog.dismiss();
                Toast.makeText(this, "已删除全部历史记录", Toast.LENGTH_SHORT).show();
            });
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
        }
    }

    private String normalizeAddress(String input) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) return null;
        if (!value.contains("://")) value = "https://" + value;
        Uri uri = Uri.parse(value);
        if (!isWebLink(uri) || uri.getHost() == null || uri.getHost().trim().isEmpty()) {
            return null;
        }
        return uri.toString();
    }

    private void openAddress(String url) {
        rememberAddress(url);
        browserWebView.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        versionText.setVisibility(View.GONE);
        settingsButton.setText("返回");
        settingsButton.setContentDescription("返回");
        browserWebView.loadUrl(url);
    }

    private void showWordCards() {
        if (browserWebView == null) return;
        boolean wasVisible = browserWebView.getVisibility() == View.VISIBLE;
        browserWebView.stopLoading();
        if (wasVisible) browserWebView.loadUrl("about:blank");
        browserWebView.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        versionText.setVisibility(View.VISIBLE);
        settingsButton.setText("设置");
        settingsButton.setContentDescription("设置");
    }

    private void showSettingsDialog() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int horizontalPadding = dp(20);
        content.setPadding(horizontalPadding, dp(8), horizontalPadding, 0);

        Switch autoCheckSwitch = new Switch(this);
        autoCheckSwitch.setText("自动检查更新");
        autoCheckSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        autoCheckSwitch.setChecked(updateManager.isAutoCheckEnabled());
        autoCheckSwitch.setPadding(0, dp(12), 0, dp(12));
        content.addView(autoCheckSwitch, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        autoCheckSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                updateManager.setAutoCheckEnabled(isChecked));

        TextView manualCheck = new TextView(this);
        manualCheck.setText("手动检查更新");
        manualCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        manualCheck.setTextColor(Color.parseColor("#2F6FED"));
        manualCheck.setPadding(0, dp(12), 0, dp(12));
        content.addView(manualCheck, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView repositoryLink = new TextView(this);
        repositoryLink.setText("访问 GitHub 仓库");
        repositoryLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        repositoryLink.setTextColor(Color.parseColor("#2F6FED"));
        repositoryLink.setPadding(0, dp(12), 0, dp(12));
        content.addView(repositoryLink, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView domesticPage = new TextView(this);
        domesticPage.setText("访问国内下载页");
        domesticPage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        domesticPage.setTextColor(Color.parseColor("#2F6FED"));
        domesticPage.setPadding(0, dp(12), 0, dp(12));
        content.addView(domesticPage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView installPermission = new TextView(this);
        installPermission.setText("安装应用权限");
        installPermission.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        installPermission.setTextColor(Color.parseColor("#2F6FED"));
        installPermission.setPadding(0, dp(12), 0, dp(12));
        content.addView(installPermission, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("设置")
                .setView(content)
                .setPositiveButton("完成", null)
                .show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
        }
        manualCheck.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                updateManager.checkManually();
            }
        });
        repositoryLink.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openExternal(Uri.parse(REPOSITORY_URL));
            }
        });
        domesticPage.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openExternal(Uri.parse(DOMESTIC_PAGE_URL));
            }
        });
        installPermission.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                updateManager.openInstallPermissionSettings();
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * 离线朗读：页面请求有道发音时，直接返回打包在 assets/audio 下的同名 MP3。
     * 文件名使用单词的 MD5，避免中文/特殊字符路径问题。找不到时返回 null，
     * 让 WebView 继续走网络，联网时行为与网页版一致。
     */
    private WebResourceResponse serveLocalAudio(Uri uri) {
        if (uri == null || uri.getHost() == null || !AUDIO_HOST.equalsIgnoreCase(uri.getHost())) {
            return null;
        }
        String word = uri.getQueryParameter("audio");
        if (word == null || word.isEmpty()) {
            return null;
        }
        String assetName = AUDIO_DIR + md5(word) + ".mp3";
        try {
            byte[] data = readAsset(assetName);
            if (data == null || data.length == 0) {
                return null;
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "max-age=86400");
            return new WebResourceResponse("audio/mpeg", null, 200, "OK",
                    headers, new ByteArrayInputStream(data));
        } catch (Exception ignored) {
            return null;
        }
    }

    private byte[] readAsset(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            byte[] buffer = new byte[16 * 1024];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String md5(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private boolean handleNavigation(Uri uri) {
        if (isWebLink(uri)) {
            openExternal(uri);
            return true;
        }
        return false;
    }

    private static boolean isWebLink(Uri uri) {
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private void openExternal(Uri uri) {
        if (!isWebLink(uri)) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
            // No browser is available on this device.
        }
    }

    @Override
    public void onBackPressed() {
        if (browserWebView != null && browserWebView.getVisibility() == View.VISIBLE) {
            showWordCards();
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /**
     * 沉浸式全屏：隐藏状态栏与导航栏，让 WebView 内容铺满整个屏幕；
     * 用户从屏幕边缘滑动可临时显示系统栏，片刻后自动隐藏。
     */
    private void enterFullscreen() {
        Window window = getWindow();
        // 允许内容绘制到系统栏区域（含刘海/挖孔）
        WindowCompat.setDecorFitsSystemWindows(window, false);
        WindowInsetsControllerCompat controller =
                new WindowInsetsControllerCompat(window, window.getDecorView());
        controller.hide(WindowInsetsCompat.Type.systemBars());
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 从安装器/弹窗等回到应用时，重新隐藏系统栏，保持全屏
        if (hasFocus) enterFullscreen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (updateManager != null) updateManager.onResume();
    }

    @Override
    protected void onStop() {
        if (!isChangingConfigurations()) showWordCards();
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        webView.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        if (updateManager != null) updateManager.destroy();
        if (browserWebView != null) {
            browserWebView.stopLoading();
            browserWebView.setWebChromeClient(null);
            browserWebView.setWebViewClient(null);
            browserWebView.destroy();
        }
        if (webView != null) {
            webView.stopLoading();
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            webView.destroy();
        }
        super.onDestroy();
    }
}
