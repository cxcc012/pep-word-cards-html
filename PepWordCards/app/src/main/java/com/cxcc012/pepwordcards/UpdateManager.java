package com.cxcc012.pepwordcards;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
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

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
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
    private static final int POLL_INTERVAL_MS = 400;
    // 前 3 秒展示系统下载的真实进度，之后停在 99%，等下载完成再跳到 100%
    private static final long REAL_PROGRESS_WINDOW_MS = 3000L;

    private final Activity activity;
    private final SharedPreferences preferences;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean checking;
    private AlertDialog updateDialog;
    private AlertDialog progressDialog;
    private ProgressBar progressBar;
    private TextView progressText;

    // 下载状态：全部由主线程读写，保证只有一条进度写入路径
    private boolean downloading;
    private long downloadSessionId;
    private long downloadId = -1L;
    private long downloadStartedAt;
    private long maxBytesSeen;
    private long lastSampleBytes;
    private long lastSampleTime;
    private float smoothedSpeedBps;
    private int shownPercent;
    private List<String> mirrors = new ArrayList<>();
    private int mirrorIndex;
    private ReleaseInfo pendingRelease;
    private BroadcastReceiver downloadReceiver;

    private final Runnable progressPoller = new Runnable() {
        @Override
        public void run() {
            if (!downloading) return;
            pollDownload();
            if (downloading) {
                uiHandler.postDelayed(this, POLL_INTERVAL_MS);
            }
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
        // 下载交给系统下载管理器，完成时由广播接收器拉起安装，无需在此恢复
    }

    void destroy() {
        downloading = false;
        uiHandler.removeCallbacksAndMessages(null);
        unregisterDownloadReceiver();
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

    /**
     * 用系统下载管理器下载更新包。
     * 进度显示规则：前 3 秒跟随真实下载进度，之后停在 99%，下载完成时直接跳到 100%。
     */
    private void startDownload(final ReleaseInfo release) {
        if (downloading) return;
        pendingRelease = release;
        mirrors = release.apkUrls;
        mirrorIndex = 0;

        File target = getApkFile(release.versionCode);
        if (target.isFile() && target.length() > 0) {
            // 安装包已下载好：进度条直接拉满并立即安装
            downloading = true;
            showProgressDialog();
            progressBar.setProgress(100);
            progressText.setText("100%  安装包已下载完成，正在打开安装界面…");
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    downloading = false;
                    dismissProgressDialog();
                    installApk(getApkFile(release.versionCode));
                }
            }, 300);
            return;
        }

        downloading = true;
        downloadSessionId++;
        downloadStartedAt = SystemClock.elapsedRealtime();
        maxBytesSeen = 0L;
        lastSampleBytes = 0L;
        lastSampleTime = downloadStartedAt;
        smoothedSpeedBps = 0f;
        shownPercent = 0;
        downloadId = -1L;

        showProgressDialog();
        registerDownloadReceiver();
        if (!enqueueMirror()) {
            failDownload();
            return;
        }
        uiHandler.removeCallbacks(progressPoller);
        uiHandler.post(progressPoller);
    }

    private boolean enqueueMirror() {
        if (mirrorIndex >= mirrors.size()) return false;
        String url = mirrors.get(mirrorIndex);
        try {
            DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) return false;
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle("PepWordCards 更新包");
            request.setDescription("正在下载 " + pendingRelease.versionName);
            request.setMimeType(APK_MIME);
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS,
                    apkFileName(pendingRelease.versionCode));
            downloadId = manager.enqueue(request);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void pollDownload() {
        if (downloadId < 0) return;
        DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null) return;
        Cursor cursor = null;
        try {
            cursor = manager.query(new DownloadManager.Query().setFilterById(downloadId));
            if (cursor == null || !cursor.moveToFirst()) return;
            int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            long done = cursor.getLong(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
            long total = cursor.getLong(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));

            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                completeDownload();
            } else if (status == DownloadManager.STATUS_FAILED) {
                retryOrFail();
            } else {
                renderProgress(done, total);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void renderProgress(long done, long total) {
        if (done > maxBytesSeen) maxBytesSeen = done;
        long shown = maxBytesSeen;

        long now = SystemClock.elapsedRealtime();
        long dt = now - lastSampleTime;
        if (dt >= 700) {
            float instant = dt > 0 ? (shown - lastSampleBytes) * 1000f / dt : 0f;
            if (instant < 0f) instant = 0f;
            smoothedSpeedBps = smoothedSpeedBps == 0f
                    ? instant
                    : smoothedSpeedBps * 0.6f + instant * 0.4f;
            lastSampleBytes = shown;
            lastSampleTime = now;
        }

        long elapsed = now - downloadStartedAt;
        int percent;
        if (elapsed < REAL_PROGRESS_WINDOW_MS) {
            percent = total > 0 ? (int) (shown * 100L / total) : 0;
        } else {
            percent = 99;
        }
        if (percent > 99) percent = 99;
        if (percent < shownPercent) percent = shownPercent;
        shownPercent = percent;

        progressBar.setProgress(percent);
        String downloaded = String.format(Locale.US, "%.2f", shown / 1048576f);
        String speed = smoothedSpeedBps > 0f
                ? String.format(Locale.US, "%.1f MB/s", smoothedSpeedBps / 1048576f)
                : "--";
        String tail;
        if (elapsed < REAL_PROGRESS_WINDOW_MS && total > 0 && smoothedSpeedBps > 0f && total > shown) {
            tail = "剩余 " + formatDuration((long) ((total - shown) / smoothedSpeedBps));
        } else {
            tail = "即将完成，下载好后会自动安装";
        }
        String totalMb = total > 0
                ? String.format(Locale.US, "%.2f MB", total / 1048576f)
                : "获取中";
        progressText.setText(percent + "%  ·  已下载 " + downloaded + " MB / " + totalMb
                + "\n速度 " + speed + "  ·  " + tail);
    }

    private void completeDownload() {
        downloading = false;
        uiHandler.removeCallbacks(progressPoller);
        unregisterDownloadReceiver();
        File apk = getApkFile(pendingRelease.versionCode);
        progressBar.setProgress(100);
        progressText.setText("100%  下载完成，正在打开安装界面…");
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                dismissProgressDialog();
                installApk(getApkFile(pendingRelease.versionCode));
            }
        }, 300);
        if (!apk.isFile() || apk.length() == 0) {
            dismissProgressDialog();
            Toast.makeText(activity, "更新包下载失败，请检查网络后重试", Toast.LENGTH_LONG).show();
        }
    }

    private void retryOrFail() {
        mirrorIndex++;
        if (enqueueMirror()) return;
        failDownload();
    }

    private void failDownload() {
        downloading = false;
        uiHandler.removeCallbacks(progressPoller);
        unregisterDownloadReceiver();
        dismissProgressDialog();
        Toast.makeText(activity, "更新包下载失败，请检查网络后重试", Toast.LENGTH_LONG).show();
    }

    private void registerDownloadReceiver() {
        unregisterDownloadReceiver();
        downloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
                if (id == downloadId && downloading) pollDownload();
            }
        };
        try {
            ContextCompat.registerReceiver(activity, downloadReceiver,
                    new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                    ContextCompat.RECEIVER_EXPORTED);
        } catch (Exception ignored) {
        }
    }

    private void unregisterDownloadReceiver() {
        if (downloadReceiver != null) {
            try {
                activity.unregisterReceiver(downloadReceiver);
            } catch (Exception ignored) {
            }
            downloadReceiver = null;
        }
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
        int pad = dp2(22);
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
        barLp.topMargin = dp2(14);
        layout.addView(progressBar, barLp);

        dismissProgressDialog();
        progressDialog = new AlertDialog.Builder(activity)
                .setTitle("正在下载更新")
                .setView(layout)
                .setCancelable(false)
                .setNegativeButton("后台下载", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        // 只关弹窗，系统下载继续；下载完成后广播会直接拉起安装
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
        applyRoundedWindow(progressDialog);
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
     * 下载完成后直接拉起系统安装器，不做权限提示或二次确认。
     */
    private void installApk(File apkFile) {
        if (apkFile == null || !apkFile.isFile() || apkFile.length() == 0) return;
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
