package com.cxcc012.pepwordcards;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class UpdateManager {
    private static final String UPDATE_URL =
            "https://37p7p8zqcrvgy7lqiis.traesite.cn/update-v2.json";
    private static final String DOWNLOAD_URL_PREFIX =
            "https://github.com/cxcc012/pep-word-cards-html/releases/download/";
    private static final String DOMESTIC_URL_PREFIX =
            "https://37p7p8zqcrvgy7lqiis.traesite.cn/";
    private static final String PREFS = "app_update";
    private static final String KEY_AUTO_CHECK = "auto_check";
    private static final String APK_NAME = "PepWordCards-update.apk";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final int PROGRESS_INTERVAL_MS = 400;

    private final Activity activity;
    private final SharedPreferences preferences;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean checking;
    private AlertDialog updateDialog;

    // 下载状态（由后台线程写、主线程读，全部用 volatile 保证可见性）
    private volatile boolean downloading;
    private volatile boolean cancelRequested;
    private volatile long downloadedBytes;
    private volatile long totalBytes;

    // 进度界面（弹窗可被“后台下载”关闭，此时下载继续，完成后直接安装）
    private AlertDialog progressDialog;
    private ProgressBar progressBar;
    private TextView progressText;
    private long maxBytesSeen;
    private long lastSampleBytes;
    private long lastSampleTime;
    private float smoothedSpeedBps;

    // 唯一进度刷新入口：定时读计数并渲染，避免多路写入导致跳动
    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (!downloading) return;
            renderFromCounters();
            uiHandler.postDelayed(this, PROGRESS_INTERVAL_MS);
        }
    };

    UpdateManager(Activity activity) {
        this.activity = activity;
        this.preferences = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void start() {
        if (isAutoCheckEnabled()) check(false);
    }

    boolean isAutoCheckEnabled() {
        return preferences.getBoolean(KEY_AUTO_CHECK, true);
    }

    void setAutoCheckEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_AUTO_CHECK, enabled).apply();
    }

    /**
     * 用户手动检查更新。有新版本则弹更新提示；没有新版本或网络失败也会给出明确反馈。
     */
    void checkManually() {
        if (checking) {
            Toast.makeText(activity, "正在检查更新，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show();
        check(true);
    }

    /**
     * 打开系统的“安装未知应用”权限页。部分国产系统没有该入口，
     * 依次回退到应用详情页与安全设置页。
     */
    void openInstallPermissionSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            return;
        } catch (Exception ignored) {
        }
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            return;
        } catch (Exception ignored) {
        }
        try {
            activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
        } catch (Exception ignored) {
        }
    }

    void onResume() {
        // 下载与安装在后台线程完成后直接拉起安装器，无需在此恢复状态
    }

    void destroy() {
        downloading = false;
        cancelRequested = true;
        uiHandler.removeCallbacksAndMessages(null);
        dismissProgressDialog();
        if (updateDialog != null) {
            updateDialog.dismiss();
            updateDialog = null;
        }
        executor.shutdownNow();
    }

    private void check(final boolean userInitiated) {
        if (checking) return;
        checking = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final ReleaseInfo release = fetchReleaseInfo();
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        checking = false;
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (release == null) {
                            if (userInitiated) {
                                showMessage("检查失败", "无法连接更新服务器，请检查网络后重试。");
                            }
                            return;
                        }
                        if (release.versionCode > BuildConfig.VERSION_CODE) {
                            showUpdateDialog(release);
                        } else if (userInitiated) {
                            showMessage("已是最新版本",
                                    "当前版本 " + BuildConfig.VERSION_NAME + " 已是最新版本。");
                        }
                    }
                });
            }
        });
    }

    private void showMessage(String title, String message) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    private ReleaseInfo fetchReleaseInfo() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(UPDATE_URL).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "PepWordCards-Android-Updater");
            connection.setRequestProperty("Accept", "application/json");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;

            InputStream input = connection.getInputStream();
            String json;
            try {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                json = output.toString("UTF-8");
            } finally {
                input.close();
            }

            JSONObject object = new JSONObject(json);
            java.util.List<String> mirrors = new java.util.ArrayList<>();
            String domestic = object.optString("apkUrlCn", "");
            if (isTrustedApkUrl(domestic)) mirrors.add(domestic);
            String apkUrl = object.optString("apkUrl", "");
            if (isTrustedApkUrl(apkUrl) && !mirrors.contains(apkUrl)) mirrors.add(apkUrl);
            if (mirrors.isEmpty()) return null;
            return new ReleaseInfo(
                    object.getInt("versionCode"),
                    object.getString("versionName"),
                    mirrors,
                    object.optString("notes", "修复问题并改进使用体验。"));
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static boolean isTrustedApkUrl(String url) {
        if (url == null) return false;
        return url.startsWith(DOWNLOAD_URL_PREFIX) || url.startsWith(DOMESTIC_URL_PREFIX);
    }

    private void showUpdateDialog(final ReleaseInfo release) {
        if (activity.isFinishing() || activity.isDestroyed() || updateDialog != null) return;
        String message = "当前版本：" + BuildConfig.VERSION_NAME
                + "\n最新版本：" + release.versionName
                + "\n\n" + release.notes
                + "\n\n点击“立即更新”开始下载，下载完成后会自动打开安装界面。";
        updateDialog = new AlertDialog.Builder(activity)
                .setTitle("发现新版本")
                .setMessage(message)
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startDownload(release);
                    }
                })
                .setNegativeButton("稍后再说", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface dialog) {
                        updateDialog = null;
                    }
                })
                .show();
    }

    private void startDownload(final ReleaseInfo release) {
        if (downloading) return;
        downloading = true;
        cancelRequested = false;
        downloadedBytes = 0L;
        totalBytes = 0L;
        maxBytesSeen = 0L;
        lastSampleBytes = 0L;
        lastSampleTime = SystemClock.elapsedRealtime();
        smoothedSpeedBps = 0f;

        showProgressDialog();
        uiHandler.post(progressTicker);

        executor.execute(new Runnable() {
            @Override
            public void run() {
                boolean success = downloadApk(release.apkUrls);
                final boolean result = success;
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!downloading) return;
                        downloading = false;
                        uiHandler.removeCallbacks(progressTicker);
                        dismissProgressDialog();
                        if (result) {
                            renderCompleted();
                            installApk();
                        } else if (!cancelRequested) {
                            Toast.makeText(activity, "更新包下载失败，请检查网络后重试",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        });
    }

    /**
     * 依次尝试各个下载源（国内优先，GitHub 兜底）。任一源成功即返回 true。
     */
    private boolean downloadApk(java.util.List<String> urls) {
        for (String url : urls) {
            if (cancelRequested) return false;
            if (downloadFrom(url)) return true;
            if (cancelRequested) return false;
            // 换下一个源前重置进度计数，避免沿用失败源的字节数
            downloadedBytes = 0L;
            totalBytes = 0L;
            maxBytesSeen = 0L;
            lastSampleBytes = 0L;
            lastSampleTime = SystemClock.elapsedRealtime();
            smoothedSpeedBps = 0f;
        }
        return false;
    }

    /**
     * 后台线程下载。用 HttpURLConnection 自己读写字节，进度直接来自实际写入量，
     * 不依赖系统下载管理器（部分国产系统上其进度长期为 0，导致进度条卡住不动）。
     */
    private boolean downloadFrom(String apkUrl) {
        File apkFile = getApkFile();
        File parent = apkFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        if (apkFile.exists() && !apkFile.delete()) return false;

        HttpURLConnection connection = null;
        InputStream input = null;
        FileOutputStream output = null;
        try {
            connection = (HttpURLConnection) new URL(apkUrl).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "PepWordCards-Android-Updater");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return false;

            long length = -1L;
            String header = connection.getHeaderField("Content-Length");
            if (header != null) {
                try {
                    length = Long.parseLong(header.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            totalBytes = length;

            input = connection.getInputStream();
            output = new FileOutputStream(apkFile);
            byte[] buffer = new byte[64 * 1024];
            long written = 0L;
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (cancelRequested) break;
                output.write(buffer, 0, count);
                written += count;
                downloadedBytes = written;
            }
            output.flush();

            if (cancelRequested) {
                if (apkFile.exists()) apkFile.delete();
                return false;
            }
            if (length > 0 && written != length) {
                if (apkFile.exists()) apkFile.delete();
                return false;
            }
            return written > 0 && apkFile.length() > 0;
        } catch (Exception e) {
            if (apkFile.exists()) apkFile.delete();
            return false;
        } finally {
            if (output != null) {
                try {
                    output.close();
                } catch (Exception ignored) {
                }
            }
            if (input != null) {
                try {
                    input.close();
                } catch (Exception ignored) {
                }
            }
            if (connection != null) connection.disconnect();
        }
    }

    private void renderFromCounters() {
        long done = downloadedBytes;
        if (done > maxBytesSeen) maxBytesSeen = done;
        long display = maxBytesSeen;
        long total = totalBytes;

        long now = SystemClock.elapsedRealtime();
        long dt = now - lastSampleTime;
        if (dt >= 800) {
            float instant = dt > 0 ? (display - lastSampleBytes) * 1000f / dt : 0f;
            if (instant < 0f) instant = 0f;
            smoothedSpeedBps = smoothedSpeedBps == 0f
                    ? instant
                    : smoothedSpeedBps * 0.6f + instant * 0.4f;
            lastSampleBytes = display;
            lastSampleTime = now;
        }

        int percent = total > 0 ? (int) (display * 100L / total) : 0;
        if (percent > 99) percent = 99;
        renderProgress(display, total, percent);
    }

    private void renderCompleted() {
        if (progressBar != null) progressBar.setProgress(100);
    }

    private void renderProgress(long done, long total, int percent) {
        if (progressBar != null) progressBar.setProgress(percent);
        if (progressText == null) return;
        String doneMb = String.format(java.util.Locale.US, "%.2f", done / 1048576f);
        String text;
        if (total > 0) {
            String totalMb = String.format(java.util.Locale.US, "%.2f", total / 1048576f);
            String speed = smoothedSpeedBps > 0f
                    ? String.format(java.util.Locale.US, "%.1f", smoothedSpeedBps / 1048576f) + " MB/s"
                    : "--";
            long etaSec = -1L;
            if (smoothedSpeedBps > 0f && total > done) {
                etaSec = (long) ((total - done) / smoothedSpeedBps);
            }
            String eta = etaSec >= 0 ? formatDuration(etaSec) : "--";
            text = percent + "%  已下载 " + doneMb + " / " + totalMb + " MB"
                    + "\n速度 " + speed + "  ·  剩余 " + eta;
        } else {
            text = "已下载 " + doneMb + " MB（正在获取文件大小…）";
        }
        progressText.setText(text);
    }

    private static String formatDuration(long sec) {
        if (sec < 0) sec = 0;
        if (sec < 60) return sec + " 秒";
        long m = sec / 60, s = sec % 60;
        if (m < 60) return m + " 分 " + s + " 秒";
        long h = m / 60;
        m = m % 60;
        return h + " 时 " + m + " 分";
    }

    private void showProgressDialog() {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp2(20);
        layout.setPadding(pad, pad, pad, pad);

        progressText = new TextView(activity);
        progressText.setText("0%  正在准备下载…");
        layout.addView(progressText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp2(12);
        layout.addView(progressBar, barLp);

        dismissProgressDialog();
        progressDialog = new AlertDialog.Builder(activity)
                .setTitle("正在下载更新")
                .setView(layout)
                .setCancelable(false)
                .setNegativeButton("后台下载", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        // 只关弹窗，下载线程继续；完成后自动打开安装界面
                        progressBar = null;
                        progressText = null;
                        progressDialog = null;
                        try {
                            dialog.dismiss();
                        } catch (Exception ignored) {
                        }
                    }
                })
                .show();
    }

    private void dismissProgressDialog() {
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Exception ignored) {
            }
            progressDialog = null;
        }
        progressBar = null;
        progressText = null;
    }

    private int dp2(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    /**
     * 下载完成后直接拉起系统安装器，不做权限提示或二次确认。
     */
    private void installApk() {
        File apkFile = getApkFile();
        if (!apkFile.isFile() || apkFile.length() == 0) return;
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    activity, activity.getPackageName() + ".updates", apkFile);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, APK_MIME);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(activity, "无法打开安装界面，请在设置中允许安装应用后重试",
                    Toast.LENGTH_LONG).show();
        }
    }

    private File getApkFile() {
        return new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_NAME);
    }

    private static final class ReleaseInfo {
        final int versionCode;
        final String versionName;
        final java.util.List<String> apkUrls;
        final String notes;

        ReleaseInfo(int versionCode, String versionName, java.util.List<String> apkUrls, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrls = apkUrls;
            this.notes = notes;
        }
    }
}
