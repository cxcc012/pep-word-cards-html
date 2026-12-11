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
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class UpdateManager {
    private static final String UPDATE_URL =
            "https://raw.githubusercontent.com/cxcc012/pep-word-cards-html/main/update-v2.json";
    private static final String DOWNLOAD_URL_PREFIX =
            "https://github.com/cxcc012/pep-word-cards-html/releases/download/";
    private static final String PREFS = "app_update";
    private static final String KEY_DOWNLOAD_ID = "download_id";
    private static final String APK_NAME = "PepWordCards-update.apk";
    private static final String APK_MIME = "application/vnd.android.package-archive";

    private final Activity activity;
    private final DownloadManager downloadManager;
    private final SharedPreferences preferences;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private boolean receiverRegistered;
    private boolean installStarted;
    private boolean waitingForInstallPermission;
    private boolean checking;
    private AlertDialog updateDialog;

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            long completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
            if (completedId == preferences.getLong(KEY_DOWNLOAD_ID, -1L)) {
                installStarted = false;
                installIfReady();
            }
        }
    };

    UpdateManager(Activity activity) {
        this.activity = activity;
        this.downloadManager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        this.preferences = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void start() {
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            activity.registerReceiver(downloadReceiver, filter);
        }
        receiverRegistered = true;
        check(false);
    }

    /**
     * 用户点击“检查更新”按钮时调用。
     * 有新版本则弹更新提示；没有新版本或网络失败也会给出明确反馈。
     */
    void checkManually() {
        if (checking) {
            Toast.makeText(activity, "正在检查更新，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show();
        check(true);
    }

    void onResume() {
        if (waitingForInstallPermission) {
            waitingForInstallPermission = false;
            if (canRequestPackageInstalls()) {
                installStarted = false;
                installIfReady();
            } else {
                installStarted = true;
                Toast.makeText(activity, "未允许安装应用，可下次更新时重试", Toast.LENGTH_LONG).show();
            }
        } else {
            installIfReady();
        }
    }

    void destroy() {
        if (updateDialog != null) {
            updateDialog.dismiss();
            updateDialog = null;
        }
        if (receiverRegistered) {
            try {
                activity.unregisterReceiver(downloadReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            receiverRegistered = false;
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
            String apkUrl = object.getString("apkUrl");
            if (!apkUrl.startsWith(DOWNLOAD_URL_PREFIX)) return null;
            return new ReleaseInfo(
                    object.getInt("versionCode"),
                    object.getString("versionName"),
                    apkUrl,
                    object.optString("notes", "修复问题并改进使用体验。"));
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void showUpdateDialog(final ReleaseInfo release) {
        if (activity.isFinishing() || activity.isDestroyed() || updateDialog != null) return;
        String message = "当前版本：" + BuildConfig.VERSION_NAME
                + "\n最新版本：" + release.versionName
                + "\n\n" + release.notes
                + "\n\n同意后将在后台自动下载，完成后打开安装界面。";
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

    private void startDownload(ReleaseInfo release) {
        try {
            long previousId = preferences.getLong(KEY_DOWNLOAD_ID, -1L);
            if (previousId != -1L) downloadManager.remove(previousId);

            File apkFile = getApkFile();
            if (apkFile.exists() && !apkFile.delete()) {
                Toast.makeText(activity, "无法清理旧安装包，请稍后重试", Toast.LENGTH_LONG).show();
                return;
            }

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(release.apkUrl));
            request.setTitle("人教PEP英语单词卡片更新");
            request.setDescription("正在下载版本 " + release.versionName);
            request.setMimeType(APK_MIME);
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(
                    activity, Environment.DIRECTORY_DOWNLOADS, APK_NAME);

            long downloadId = downloadManager.enqueue(request);
            preferences.edit().putLong(KEY_DOWNLOAD_ID, downloadId).apply();
            installStarted = false;
            Toast.makeText(activity, "更新包已开始后台下载", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(activity, "下载启动失败，请稍后重试", Toast.LENGTH_LONG).show();
        }
    }

    private void installIfReady() {
        if (installStarted || waitingForInstallPermission) return;
        long downloadId = preferences.getLong(KEY_DOWNLOAD_ID, -1L);
        if (downloadId == -1L) return;

        Cursor cursor = null;
        try {
            cursor = downloadManager.query(
                    new DownloadManager.Query().setFilterById(downloadId));
            if (cursor == null || !cursor.moveToFirst()) {
                clearPendingDownload();
                return;
            }
            int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                installApk();
            } else if (status == DownloadManager.STATUS_FAILED) {
                clearPendingDownload();
                Toast.makeText(activity, "更新包下载失败，请检查网络后重试", Toast.LENGTH_LONG).show();
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void installApk() {
        File apkFile = getApkFile();
        if (!apkFile.isFile() || apkFile.length() == 0) {
            clearPendingDownload();
            Toast.makeText(activity, "未找到更新安装包，请重新下载", Toast.LENGTH_LONG).show();
            return;
        }

        if (Build.VERSION.SDK_INT >= 26 && !canRequestPackageInstalls()) {
            installStarted = true;
            new AlertDialog.Builder(activity)
                    .setTitle("允许安装应用")
                    .setMessage("首次自动更新需要允许本应用安装未知来源应用。开启后返回，即可继续安装。")
                    .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            waitingForInstallPermission = true;
                            try {
                                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + activity.getPackageName()));
                                activity.startActivity(intent);
                            } catch (Exception e) {
                                activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                            }
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        try {
            Uri apkUri = FileProvider.getUriForFile(
                    activity, activity.getPackageName() + ".updates", apkFile);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, APK_MIME);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            installStarted = true;
            clearPendingDownload();
            activity.startActivity(intent);
        } catch (Exception e) {
            installStarted = false;
            Toast.makeText(activity, "无法打开安装界面，请使用系统文件管理器安装", Toast.LENGTH_LONG).show();
        }
    }

    private boolean canRequestPackageInstalls() {
        return Build.VERSION.SDK_INT < 26
                || activity.getPackageManager().canRequestPackageInstalls();
    }

    private File getApkFile() {
        return new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_NAME);
    }

    private void clearPendingDownload() {
        preferences.edit().remove(KEY_DOWNLOAD_ID).apply();
    }

    private static final class ReleaseInfo {
        final int versionCode;
        final String versionName;
        final String apkUrl;
        final String notes;

        ReleaseInfo(int versionCode, String versionName, String apkUrl, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.notes = notes;
        }
    }
}
