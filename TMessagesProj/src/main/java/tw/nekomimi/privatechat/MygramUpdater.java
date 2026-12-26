package tw.nekomimi.privatechat;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import tw.nekomimi.privatechat.net.PrivateApiClient;
import org.telegram.ui.ActionBar.AlertDialog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** In-app updater: checks /api/v1/app/update, downloads APK over pinned TLS, verifies SHA-256 and installs it. */
public final class MygramUpdater {
    private static final String PREFS = "mygram_updater";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_LAST_NOTIFIED = "last_notified_version";
    private static final String UPDATE_CHANNEL_ID = "mygram_updates";
    private static final int NOTIFY_ID = 0x4d49;
    private static final long CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static InstallPermissionWatcher sPermissionWatcher;

    private MygramUpdater() {}

    private static String pick(String zh, String en) {
        return MygramStrings.pick(zh, en);
    }

    private static final class UpdateInfo {
        boolean updateAvailable;
        long id;
        long versionCode;
        String versionName = "";
        String changelog = "";
        boolean mandatory;
        long size;
        String sha256 = "";
        String url = "";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static UpdateInfo fetchUpdate(Context context) throws Exception {
        String base = PrivateSession.INSTANCE.normalizeBaseUrl(PrivateSession.INSTANCE.baseUrl(context));
        if (base == null || base.isEmpty()) throw new IOException("未配置 Mygram 服务器");
        if (!base.startsWith("https://")) throw new IOException("Mygram 服务器必须使用 HTTPS");
        String endpoint = base + "/api/v1/app/update?versionCode=" + BuildConfig.BUILD_VERSION;
        OkHttpClient http = PrivateApiClient.sharedHttp();
        Request request = new Request.Builder().url(endpoint).get().build();
        String body;
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("服务器返回 HTTP " + response.code());
            if (response.body() == null) throw new IOException("服务器返回空响应");
            body = response.body().string();
        }
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        UpdateInfo info = new UpdateInfo();
        info.updateAvailable = root.has("updateAvailable") && root.get("updateAvailable").getAsBoolean();
        if (info.updateAvailable && root.has("latest") && root.get("latest").isJsonObject()) {
            JsonObject latest = root.getAsJsonObject("latest");
            info.id = optLong(latest, "id");
            info.versionCode = optLong(latest, "versionCode");
            info.versionName = optString(latest, "versionName");
            info.changelog = optString(latest, "changelog");
            info.mandatory = latest.has("mandatory") && !latest.get("mandatory").isJsonNull() && latest.get("mandatory").getAsBoolean();
            info.size = optLong(latest, "size");
            info.sha256 = optString(latest, "sha256");
            info.url = optString(latest, "url");
        }
        return info;
    }

    private static long optLong(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? 0L : e.getAsLong();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String optString(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? "" : e.getAsString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String versionLabel(String name) {
        String s = name == null ? "" : name.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("v") || s.startsWith("V")) return s;
        return "v" + s;
    }

    /** Manual check from Settings or the update notification. */
    public static void check(Activity activity, boolean manual) {
        if (activity == null) return;
        new Thread(() -> {
            try {
                UpdateInfo info = fetchUpdate(activity);
                activity.runOnUiThread(() -> {
                    if (isDead(activity)) return;
                    if (!info.updateAvailable || info.versionCode <= BuildConfig.BUILD_VERSION || info.url.isEmpty()) {
                        if (manual) showMessage(activity, pick("已是最新版本", "Up to date"),
                                pick("当前版本 " + versionLabel(BuildConfig.BUILD_VERSION_STRING) + "（" + BuildConfig.BUILD_VERSION + "）已是最新。",
                                        "Current version " + versionLabel(BuildConfig.BUILD_VERSION_STRING) + " (" + BuildConfig.BUILD_VERSION + ") is up to date."));
                        return;
                    }
                    showUpdateDialog(activity, info);
                });
            } catch (Throwable t) {
                FileLog.e("MygramUpdater check failed: " + t);
                if (manual) {
                    activity.runOnUiThread(() -> {
                        if (!isDead(activity)) showMessage(activity, pick("检查更新失败", "Update check failed"),
                                pick("无法连接 Mygram 服务器：", "Cannot reach Mygram server: ") + String.valueOf(t.getMessage()));
                    });
                }
            }
        }, "MygramUpdateCheck").start();
    }

    /** Silent periodic check from the background connection service; posts a notification when a new version exists. */
    public static void autoCheck(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (!PrivateSession.INSTANCE.isLoggedIn(app)) return;
        SharedPreferences sp = prefs(app);
        long now = System.currentTimeMillis();
        if (now - sp.getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return;
        sp.edit().putLong(KEY_LAST_CHECK, now).apply();
        new Thread(() -> {
            try {
                UpdateInfo info = fetchUpdate(app);
                if (info.updateAvailable && info.versionCode > BuildConfig.BUILD_VERSION && !info.url.isEmpty()) {
                    long last = sp.getLong(KEY_LAST_NOTIFIED, 0L);
                    if (last != info.versionCode) {
                        postUpdateNotification(app, info);
                        sp.edit().putLong(KEY_LAST_NOTIFIED, info.versionCode).apply();
                    }
                }
            } catch (Throwable t) {
                FileLog.d("MygramUpdater autoCheck: " + t.getMessage());
            }
        }, "MygramUpdateAuto").start();
    }

    private static void postUpdateNotification(Context context, UpdateInfo info) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel existing = nm.getNotificationChannel(UPDATE_CHANNEL_ID);
                if (existing == null) {
                    NotificationChannel channel = new NotificationChannel(UPDATE_CHANNEL_ID,
                            pick("应用更新", "App updates"), NotificationManager.IMPORTANCE_DEFAULT);
                    channel.setDescription(pick("Mygram 新版本下载与安装提醒", "Notifications about new Mygram versions"));
                    nm.createNotificationChannel(channel);
                }
            }
            Intent open = new Intent(context, MygramUpdateActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pending = PendingIntent.getActivity(context, NOTIFY_ID, open, piFlags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, UPDATE_CHANNEL_ID)
                    : new Notification.Builder(context);
            builder.setSmallIcon(R.drawable.notification)
                    .setContentTitle(pick("发现新版本 " + versionLabel(info.versionName), "New version " + versionLabel(info.versionName)))
                    .setContentText(pick("点击查看更新内容并安装", "Tap to view changes and install"))
                    .setAutoCancel(true)
                    .setContentIntent(pending);
            nm.notify(NOTIFY_ID, builder.build());
        } catch (Throwable t) {
            FileLog.e("MygramUpdater notify failed: " + t);
        }
    }

    private static void showMessage(Activity activity, String title, String message) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setPositiveButton(pick("知道了", "OK"), null);
        builder.setOnDismissListener(d -> finishIfUpdateActivity(activity));
        AlertDialog dialog = builder.create();
        dialog.show();
    }

    private static void showUpdateDialog(Activity activity, UpdateInfo info) {
        final boolean[] proceeding = new boolean[]{false};
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(pick("发现新版本 " + versionLabel(info.versionName), "New version " + versionLabel(info.versionName)));
        StringBuilder msg = new StringBuilder();
        if (info.size > 0) {
            msg.append(pick("安装包大小：", "Package size: ")).append(formatBytes(info.size)).append("\n");
        }
        msg.append(pick("版本号：", "Build: ")).append(info.versionCode).append("\n\n");
        if (info.mandatory) {
            msg.append(pick("此版本为强制更新，建议立即安装。\n\n", "This is a mandatory update; installing now is recommended.\n\n"));
        }
        String log = info.changelog == null ? "" : info.changelog.trim();
        msg.append(log.isEmpty() ? pick("包含稳定性改进与问题修复。", "Includes stability improvements and bug fixes.") : log);
        builder.setMessage(msg.toString());
        builder.setPositiveButton(pick("立即更新", "Update now"), (dialog, which) -> {
            proceeding[0] = true;
            startDownloadAndInstall(activity, info);
        });
        if (!info.mandatory) {
            builder.setNegativeButton(pick("稍后", "Later"), null);
        }
        builder.setOnDismissListener(d -> {
            if (!proceeding[0]) finishIfUpdateActivity(activity);
        });
        AlertDialog dialog = builder.create();
        dialog.setCancelable(!info.mandatory);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
    }

    private static void startDownloadAndInstall(Activity activity, UpdateInfo info) {
        File updatesDir = new File(activity.getFilesDir(), "updates");
        File cachedApk = new File(updatesDir, "Mygram-" + info.versionCode + ".apk");
        if (isCachedApkValid(cachedApk, info.sha256)) {
            installApk(activity, cachedApk);
            return;
        }
        final boolean[] cancelled = new boolean[]{false};
        AlertDialog.Builder pb = new AlertDialog.Builder(activity);
        pb.setTitle(pick("正在下载更新", "Downloading update"));
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, AndroidUtilities.dp(10), pad, AndroidUtilities.dp(16));
        TextView status = new TextView(activity);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setText(pick("正在连接服务器…", "Connecting to server…"));
        box.addView(status, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = AndroidUtilities.dp(14);
        box.addView(bar, barLp);
        pb.setView(box);
        pb.setNegativeButton(pick("取消", "Cancel"), (d, w) -> cancelled[0] = true);
        AlertDialog dialog = pb.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        new Thread(() -> {
            File tmp = null;
            try {
                String base = PrivateSession.INSTANCE.normalizeBaseUrl(PrivateSession.INSTANCE.baseUrl(activity));
                String url = info.url.startsWith("http://") || info.url.startsWith("https://")
                        ? info.url
                        : base + (info.url.startsWith("/") ? info.url : "/" + info.url);
                if (!url.startsWith("https://")) throw new IOException("更新地址必须使用 HTTPS");
                File dir = new File(activity.getFilesDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建更新目录");
                File apk = new File(dir, "Mygram-" + info.versionCode + ".apk");
                tmp = new File(dir, "Mygram-" + info.versionCode + ".apk.tmp");
                if (tmp.exists()) tmp.delete();

                OkHttpClient http = PrivateApiClient.sharedHttp();
                Request request = new Request.Builder().url(url).get().build();
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long total;
                try (Response response = http.newCall(request).execute()) {
                    if (!response.isSuccessful()) throw new IOException("下载失败 HTTP " + response.code());
                    if (response.body() == null) throw new IOException("下载响应为空");
                    total = response.body().contentLength();
                    byte[] buffer = new byte[128 * 1024];
                    long done = 0;
                    int lastPct = -1;
                    long lastUi = 0;
                    try (InputStream in = response.body().byteStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            if (cancelled[0]) throw new IOException("已取消下载");
                            out.write(buffer, 0, n);
                            digest.update(buffer, 0, n);
                            done += n;
                            int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
                            long now = System.currentTimeMillis();
                            if (pct != lastPct || now - lastUi > 250) {
                                lastPct = pct;
                                lastUi = now;
                                final long doneF = done;
                                final long totalF = total;
                                activity.runOnUiThread(() -> {
                                    if (isDead(activity) || !dialog.isShowing()) return;
                                    if (totalF > 0) {
                                        bar.setProgress(Math.max(0, Math.min(100, pct)));
                                        status.setText(pick("正在下载 " + formatBytes(doneF) + " / " + formatBytes(totalF),
                                                "Downloading " + formatBytes(doneF) + " / " + formatBytes(totalF)));
                                    } else {
                                        status.setText(pick("正在下载 " + formatBytes(doneF), "Downloading " + formatBytes(doneF)));
                                    }
                                });
                            }
                        }
                    }
                }
                String sha = hex(digest.digest());
                if (info.sha256 != null && !info.sha256.isEmpty() && !sha.equalsIgnoreCase(info.sha256)) {
                    throw new IOException("SHA-256 校验失败，安装包可能已损坏");
                }
                if (apk.exists()) apk.delete();
                if (!tmp.renameTo(apk)) throw new IOException("保存安装包失败");
                tmp = null;
                final File finalApk = apk;
                activity.runOnUiThread(() -> {
                    dismissQuietly(dialog);
                    if (isDead(activity)) return;
                    installApk(activity, finalApk);
                });
            } catch (Throwable t) {
                if (tmp != null && tmp.exists()) tmp.delete();
                final boolean wasCancelled = cancelled[0];
                FileLog.e("MygramUpdater download failed: " + t);
                activity.runOnUiThread(() -> {
                    dismissQuietly(dialog);
                    if (isDead(activity)) return;
                    if (wasCancelled) {
                        finishIfUpdateActivity(activity);
                    } else {
                        showMessage(activity, pick("下载更新失败", "Download failed"), String.valueOf(t.getMessage()));
                    }
                });
            }
        }, "MygramUpdateDownload").start();
    }

    private static boolean isCachedApkValid(File apk, String expectedSha) {
        if (apk == null || !apk.isFile() || apk.length() == 0L) return false;
        if (expectedSha == null || expectedSha.isEmpty()) return true;
        try (InputStream in = new FileInputStream(apk)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[128 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
            return hex(digest.digest()).equalsIgnoreCase(expectedSha);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void installApk(Activity activity, File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            promptInstallPermission(activity, apk);
            return;
        }
        cancelPermissionWatcher();
        try {
            Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            finishIfUpdateActivity(activity);
        } catch (Throwable t) {
            FileLog.e("MygramUpdater install failed: " + t);
            showMessage(activity, pick("安装失败", "Install failed"), String.valueOf(t.getMessage()));
        }
    }

    private static void promptInstallPermission(Activity activity, File apk) {
        final boolean[] openingSettings = new boolean[]{false};
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(pick("需要允许安装未知应用", "Allow unknown app installs"));
        builder.setMessage(pick("请在系统设置中允许 Mygram 安装应用，授权后返回会自动继续安装。",
                "Allow Mygram to install apps in system settings; installation will continue automatically when you return."));
        builder.setPositiveButton(pick("去设置", "Open settings"), (d, w) -> {
            try {
                openingSettings[0] = true;
                watchInstallPermission(activity, apk);
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
            } catch (Throwable t) {
                openingSettings[0] = false;
                cancelPermissionWatcher();
                Toast.makeText(activity, String.valueOf(t.getMessage()), Toast.LENGTH_LONG).show();
                finishIfUpdateActivity(activity);
            }
        });
        builder.setNegativeButton(pick("取消", "Cancel"), null);
        builder.setOnDismissListener(d -> {
            if (!openingSettings[0]) finishIfUpdateActivity(activity);
        });
        AlertDialog dialog = builder.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
    }

    private static void watchInstallPermission(Activity activity, File apk) {
        cancelPermissionWatcher();
        InstallPermissionWatcher watcher = new InstallPermissionWatcher(activity, apk);
        sPermissionWatcher = watcher;
        watcher.register();
    }

    private static void cancelPermissionWatcher() {
        InstallPermissionWatcher watcher = sPermissionWatcher;
        sPermissionWatcher = null;
        if (watcher != null) watcher.unregister();
    }

    private static final class InstallPermissionWatcher implements Application.ActivityLifecycleCallbacks {
        private final Activity target;
        private final File apk;
        private final Application app;
        private boolean registered;

        InstallPermissionWatcher(Activity target, File apk) {
            this.target = target;
            this.apk = apk;
            this.app = target.getApplication();
        }

        void register() {
            if (registered) return;
            app.registerActivityLifecycleCallbacks(this);
            registered = true;
        }

        void unregister() {
            if (!registered) return;
            registered = false;
            try {
                app.unregisterActivityLifecycleCallbacks(this);
            } catch (Throwable ignore) {}
            if (sPermissionWatcher == this) sPermissionWatcher = null;
        }

        @Override
        public void onActivityResumed(Activity activity) {
            if (activity != target) return;
            unregister();
            if (isDead(target)) return;
            boolean allowed = Build.VERSION.SDK_INT < 26 || target.getPackageManager().canRequestPackageInstalls();
            Handler main = new Handler(Looper.getMainLooper());
            if (!allowed) {
                main.postDelayed(() -> {
                    if (!isDead(target)) promptInstallPermission(target, apk);
                }, 150);
                return;
            }
            main.postDelayed(() -> {
                if (isDead(target)) return;
                Toast.makeText(target, pick("已允许安装，正在打开安装程序", "Permission granted, opening installer"), Toast.LENGTH_SHORT).show();
                installApk(target, apk);
            }, 200);
        }

        @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
        @Override
        public void onActivityDestroyed(Activity activity) {
            if (activity == target) unregister();
        }
    }

    private static void finishIfUpdateActivity(Activity activity) {
        if (activity instanceof MygramUpdateActivity) {
            try {
                activity.finish();
            } catch (Throwable ignore) {}
        }
    }

    private static void dismissQuietly(AlertDialog dialog) {
        try {
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
        } catch (Throwable ignore) {}
    }

    private static boolean isDead(Activity activity) {
        if (activity == null || activity.isFinishing()) return true;
        if (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return true;
        return false;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }
}