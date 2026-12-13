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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final int PROGRESS_INTERVAL_MS = 300;

    private final Activity activity;
    private final SharedPreferences preferences;
    // 仅用于“检查更新”的网络请求，与下载线程分离，避免下载时检查被堵住。
    private final ExecutorService checkExecutor = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean checking;
    private AlertDialog updateDialog;

    // 下载状态：downloading 由主线程与下载线程共享，用 volatile 保证可见性。
    private volatile boolean downloading;
    private volatile boolean cancelRequested;
    private volatile long downloadedBytes;
    private volatile long totalBytes;
    private volatile int currentMirror;

    // 当前下载线程与连接，用于“取消”时立刻中断阻塞的读取。
    private Thread downloadThread;
    private volatile HttpURLConnection activeConnection;

    private AlertDialog progressDialog;
    private ProgressBar progressBar;
    private TextView progressText;
    private long maxBytesSeen;
    private long lastSampleBytes;
    private long lastSampleTime;
    private float smoothedSpeedBps;
    private int activeVersionCode; // 当前正在下载的版本，用于取消时删除对应残留文件

    // 唯一进度刷新入口，且只在弹窗仍展示时写 UI，避免空指针崩溃。
    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (!downloading) return;
            renderProgress();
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

    void checkManually() {
        if (downloading) {
            // 下载进行中再点检查更新：明确提示，绝不崩溃、绝不重复发起。
            Toast.makeText(activity, "正在下载更新中，请稍候…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (checking) {
            Toast.makeText(activity, "正在检查更新，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show();
        check(true);
    }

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
        // 下载在应用内进行，完成后直接拉起安装，无需在此恢复。
    }

    void destroy() {
        cancelDownloadInternal();
        uiHandler.removeCallbacksAndMessages(null);
        dismissProgressDialog();
        dismissUpdateDialog();
        checkExecutor.shutdownNow();
    }

    private void dismissUpdateDialog() {
        if (updateDialog != null) {
            try {
                updateDialog.dismiss();
            } catch (Exception ignored) {
            }
            updateDialog = null;
        }
    }

    private void check(final boolean userInitiated) {
        if (checking) return;
        checking = true;
        checkExecutor.execute(new Runnable() {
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
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
        applyRoundedWindow(dialog);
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
            List<String> urls = new ArrayList<>();
            String domestic = object.optString("apkUrlCn", "");
            if (isTrustedApkUrl(domestic)) urls.add(domestic);
            String apkUrl = object.optString("apkUrl", "");
            if (isTrustedApkUrl(apkUrl) && !urls.contains(apkUrl)) urls.add(apkUrl);
            if (urls.isEmpty()) return null;
            return new ReleaseInfo(
                    object.getInt("versionCode"),
                    object.getString("versionName"),
                    urls,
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
        applyRoundedWindow(updateDialog);
    }

    private void startDownload(final ReleaseInfo release) {
        if (downloading) {
            Toast.makeText(activity, "正在下载更新中，请稍候…", Toast.LENGTH_SHORT).show();
            return;
        }

        activeVersionCode = release.versionCode;
        final File target = getApkFile(release.versionCode);
        if (target.isFile() && target.length() > 0) {
            // 安装包已经完整下载过，直接进入安装，不再展示“下载中”的进度条。
            showInstallingDialog();
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    dismissProgressDialog();
                    installApk(getApkFile(release.versionCode));
                }
            }, 300);
            return;
        }

        // 清理可能残留的不完整文件，确保这次是全新下载。
        deleteQuietly(target);

        downloading = true;
        cancelRequested = false;
        downloadedBytes = 0L;
        totalBytes = 0L;
        maxBytesSeen = 0L;
        lastSampleBytes = 0L;
        lastSampleTime = SystemClock.elapsedRealtime();
        smoothedSpeedBps = 0f;
        currentMirror = 0;
        activeConnection = null;

        showProgressDialog();
        uiHandler.removeCallbacks(progressTicker);
        uiHandler.post(progressTicker);

        downloadThread = new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean success = downloadAllMirrors(release);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        onDownloadFinished(release, success);
                    }
                });
            }
        }, "apk-downloader");
        downloadThread.start();
    }

    private void onDownloadFinished(ReleaseInfo release, boolean success) {
        downloading = false;
        downloadThread = null;
        activeConnection = null;
        uiHandler.removeCallbacks(progressTicker);

        if (cancelRequested) {
            // 用户取消：文件已在下载线程中删掉，这里只收尾，不弹失败提示。
            resetDownloadCounters();
            return;
        }
        if (success) {
            setProgressSafely(100);
            setProgressTextSafely("100%  下载完成，正在打开安装界面…");
            final File apk = getApkFile(release.versionCode);
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    dismissProgressDialog();
                    installApk(apk);
                }
            }, 250);
        } else {
            dismissProgressDialog();
            resetDownloadCounters();
            Toast.makeText(activity, "更新包下载失败，请检查网络后重试",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void resetDownloadCounters() {
        downloadedBytes = 0L;
        totalBytes = 0L;
        maxBytesSeen = 0L;
        lastSampleBytes = 0L;
        lastSampleTime = SystemClock.elapsedRealtime();
        smoothedSpeedBps = 0f;
        cancelRequested = false;
        activeVersionCode = 0;
    }

    /**
     * 用户点击“取消”：立刻中断下载、删掉已下载的残留文件、重置状态，
     * 之后再点“立即更新”会从头重新下载。
     */
    private void cancelDownload() {
        if (!downloading) {
            dismissProgressDialog();
            return;
        }
        cancelDownloadInternal();
        Toast.makeText(activity, "已取消下载，残留文件已删除", Toast.LENGTH_SHORT).show();
    }

    private void cancelDownloadInternal() {
        cancelRequested = true;
        downloading = false;
        uiHandler.removeCallbacks(progressTicker);
        // 断开连接，让阻塞在 read() 上的下载线程立刻抛异常退出。
        HttpURLConnection conn = activeConnection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
        Thread t = downloadThread;
        if (t != null) {
            try {
                t.interrupt();
            } catch (Exception ignored) {
            }
        }
        dismissProgressDialog();
        // 删除已下载的残留文件（若有）。
        if (activeVersionCode > 0) {
            deleteQuietly(getApkFile(activeVersionCode));
        }
        resetDownloadCounters();
    }

    /**
     * 按顺序尝试国内源与 GitHub 源，任一成功即完成。
     */
    private boolean downloadAllMirrors(ReleaseInfo release) {
        for (int i = 0; i < release.apkUrls.size(); i++) {
            if (cancelRequested) return false;
            currentMirror = i;
            if (downloadFrom(release.apkUrls.get(i), release.versionCode)) return true;
            if (cancelRequested) return false;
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
     * 应用内下载：直接读 HTTP 流写文件，进度就是真实写入字节，不依赖系统下载管理器。
     */
    private boolean downloadFrom(String apkUrl, int versionCode) {
        File apkFile = getApkFile(versionCode);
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
            connection.setRequestProperty("Accept", "*/*");
            activeConnection = connection;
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
                deleteQuietly(apkFile);
                return false;
            }
            if (length > 0 && written != length) {
                deleteQuietly(apkFile);
                return false;
            }
            if (written <= 0 || apkFile.length() <= 0) {
                deleteQuietly(apkFile);
                return false;
            }
            downloadedBytes = written;
            totalBytes = written;
            return true;
        } catch (Exception e) {
            deleteQuietly(apkFile);
            return false;
        } finally {
            activeConnection = null;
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

    private static void deleteQuietly(File file) {
        try {
            if (file != null && file.exists()) file.delete();
        } catch (Exception ignored) {
        }
    }

    private void renderProgress() {
        if (progressBar == null && progressText == null) return;

        long done = downloadedBytes;
        if (done > maxBytesSeen) maxBytesSeen = done;
        long shown = maxBytesSeen;
        long total = totalBytes;

        long now = SystemClock.elapsedRealtime();
        long dt = now - lastSampleTime;
        if (dt >= 700) {
            float instant = dt > 0 ? (shown - lastSampleBytes) * 1000f / dt : 0f;
            if (instant < 0f) instant = 0f;
            smoothedSpeedBps = smoothedSpeedBps == 0f
                    ? instant
                    : smoothedSpeedBps * 0.55f + instant * 0.45f;
            lastSampleBytes = shown;
            lastSampleTime = now;
        }

        // 拿不到总大小时，进度条用“不确定”模式，但仍显示已下载大小与速度，
        // 让用户明确知道“正在下载”。
        boolean indeterminate = total <= 0;
        setIndeterminateSafely(indeterminate);
        int percent = total > 0 ? (int) (shown * 100L / total) : 0;
        if (percent > 99) percent = 99;
        setProgressSafely(percent);

        String downloaded = String.format(Locale.US, "%.2f", shown / 1048576f);
        String speed = smoothedSpeedBps > 0f
                ? String.format(Locale.US, "%.1f MB/s", smoothedSpeedBps / 1048576f)
                : "--";
        String tail;
        if (indeterminate) {
            tail = "正在下载…";
        } else if (smoothedSpeedBps > 0f && total > shown) {
            tail = "剩余 " + formatDuration((long) ((total - shown) / smoothedSpeedBps));
        } else {
            tail = "计算中…";
        }
        String totalMb = total > 0
                ? String.format(Locale.US, "%.2f MB", total / 1048576f)
                : "获取中";
        setProgressTextSafely(percent + "%  ·  已下载 " + downloaded + " MB / " + totalMb
                + "\n速度 " + speed + "  ·  " + tail);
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

    private void setProgressSafely(int value) {
        ProgressBar bar = progressBar;
        if (bar == null) return;
        try {
            bar.setProgress(value);
        } catch (Exception ignored) {
        }
    }

    private void setIndeterminateSafely(boolean indeterminate) {
        ProgressBar bar = progressBar;
        if (bar == null) return;
        try {
            if (bar.isIndeterminate() != indeterminate) {
                bar.setIndeterminate(indeterminate);
            }
        } catch (Exception ignored) {
        }
    }

    private void setProgressTextSafely(String text) {
        TextView view = progressText;
        if (view == null) return;
        try {
            view.setText(text);
        } catch (Exception ignored) {
        }
    }

    private void showProgressDialog() {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp2(22);
        layout.setPadding(pad, pad, pad, pad);

        progressText = new TextView(activity);
        progressText.setText("正在连接下载服务器…");
        layout.addView(progressText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp2(14);
        layout.addView(progressBar, barLp);

        dismissProgressDialog();
        progressDialog = new AlertDialog.Builder(activity)
                .setTitle("正在下载更新")
                .setView(layout)
                .setCancelable(false)
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelDownload();
                    }
                })
                .show();
        applyRoundedWindow(progressDialog);
    }

    /**
     * 安装包已存在时的提示：明确告诉用户“正在打开安装界面”，不展示下载进度条，
     * 避免被误解为“还在准备下载”。
     */
    private void showInstallingDialog() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        dismissProgressDialog();
        progressDialog = new AlertDialog.Builder(activity)
                .setTitle("正在安装")
                .setMessage("安装包已下载完成，正在打开安装界面…")
                .setCancelable(false)
                .show();
        applyRoundedWindow(progressDialog);
        // 此分支不设置 progressBar/progressText，进度 ticker 也不会误写。
        progressBar = null;
        progressText = null;
    }

    private void applyRoundedWindow(AlertDialog dialog) {
        if (dialog == null || dialog.getWindow() == null) return;
        dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_dialog);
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
     * 下载完成后直接拉起系统安装器。
     */
    private void installApk(File apkFile) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (apkFile == null || !apkFile.isFile() || apkFile.length() == 0) {
            Toast.makeText(activity, "安装包不存在，请重新下载", Toast.LENGTH_LONG).show();
            return;
        }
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

    private static String apkFileName(int versionCode) {
        return "PepWordCards-update-v" + versionCode + ".apk";
    }

    private File getApkFile(int versionCode) {
        return new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                apkFileName(versionCode));
    }

    private static final class ReleaseInfo {
        final int versionCode;
        final String versionName;
        final List<String> apkUrls;
        final String notes;

        ReleaseInfo(int versionCode, String versionName, List<String> apkUrls, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrls = apkUrls;
            this.notes = notes;
        }
    }
}
