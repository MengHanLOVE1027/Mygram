package tw.nekomimi.privatechat;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.PermissionRequest;

import java.util.ArrayList;
import java.util.List;

/** Notification diagnostics and OEM settings shortcuts for ColorOS 17 / HyperOS 3 / HyperOS 4. */
public final class MygramNotificationUi {
    private MygramNotificationUi() {}

    private static final String TEST_CHANNEL_ID = "mygram_banner_test_v1";
    private static final int TEST_NOTIFICATION_ID = 0x4d48;

    private static String pick(String zh, String en) {
        return MygramStrings.pick(zh, en);
    }

    public static void show(Activity activity) {
        if (activity == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(pick("通知诊断与修复", "Notification diagnostics"));
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        container.setPadding(pad, AndroidUtilities.dp(8), pad, AndroidUtilities.dp(8));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(container);
        builder.setView(scroll);
        builder.setNegativeButton(pick("关闭", "Close"), null);
        AlertDialog dialog = builder.create();
        dialog.show();
        rebuild(activity, container);
    }

    private static void rebuild(Activity activity, LinearLayout container) {
        container.removeAllViews();
        Context ctx = activity;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationManagerCompat compat = NotificationManagerCompat.from(ctx);
        PackageManager pm = ctx.getPackageManager();
        boolean enabled = compat.areNotificationsEnabled();

        StringBuilder sb = new StringBuilder();
        sb.append("系统：").append(oemLabel()).append("  Android ").append(Build.VERSION.RELEASE).append("\n");
        sb.append("应用通知总开关：").append(enabled ? "已开启" : "已关闭（系统会丢弃所有通知）").append("\n");
        if (Build.VERSION.SDK_INT >= 33) {
            boolean granted = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            sb.append("通知运行时权限：").append(granted ? "已授权" : "未授权").append("\n");
        } else {
            sb.append("通知运行时权限：Android 13 以下无需授权\n");
        }

        List<NotificationChannel> messageChannels = new ArrayList<>();
        NotificationChannel quietChannel = null;
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            for (NotificationChannel ch : nm.getNotificationChannels()) {
                String id = ch.getId();
                if ("mygram_background_quiet".equals(id) || "mygram_background".equals(id)) {
                    quietChannel = ch;
                } else if (id.startsWith("mygram_banner_test") || id.startsWith("Other")) {
                    // ignore helper channels
                } else {
                    messageChannels.add(ch);
                }
            }
            if (quietChannel != null) {
                sb.append("静默保活渠道：").append(importanceLabel(quietChannel.getImportance())).append("（正常，不弹窗不响铃）\n");
            } else {
                sb.append("静默保活渠道：尚未创建\n");
            }
            if (messageChannels.isEmpty()) {
                sb.append("消息通知渠道：尚未创建（收到第一条消息时由原版 Nekogram 通知链路自动创建，默认高重要性）\n");
            } else {
                sb.append("消息通知渠道：").append(messageChannels.size()).append(" 个\n");
                int shown = 0;
                for (NotificationChannel ch : messageChannels) {
                    if (shown++ >= 3) break;
                    sb.append("  · ").append(ch.getName())
                            .append("：").append(importanceLabel(ch.getImportance()))
                            .append("，声音=").append(ch.getSound() != null ? "有" : "无")
                            .append("，振动=").append(ch.shouldVibrate() ? "有" : "无")
                            .append("\n");
                }
            }
        } else {
            sb.append("消息通知渠道：Android 8 以下使用通知优先级\n");
        }

        boolean ignoringBattery = false;
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager power = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            ignoringBattery = power != null && power.isIgnoringBatteryOptimizations(ctx.getPackageName());
            sb.append("电池优化：").append(ignoringBattery ? "已设为不限制" : "仍受系统优化限制").append("\n");
        }
        sb.append("后台连接服务：").append(MygramConnectionService.isRunning() ? "运行中" : "未运行").append("\n");
        sb.append("\n提示：微信/Telegram 类消息要弹出横幅，需要同时满足：①应用通知总开关开启；②消息渠道为“高/紧急”且系统允许悬浮/横幅通知；③锁屏通知开启；④应用允许后台运行。\n");
        sb.append("日志筛选关键字：MygramNotify、MygramRealtime。");

        TextView status = new TextView(ctx);
        status.setText(sb.toString());
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setTextColor(0xFFE6E6E6);
        status.setLineSpacing(AndroidUtilities.dp(3), 1f);
        status.setTextIsSelectable(true);
        container.addView(status);

        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            addButton(container, pick("申请通知权限", "Grant notification permission"), () -> {
                try {
                    PermissionRequest.ensurePermission(R.drawable.notifications_settings, R.string.MygramNotificationDiagnosticsInfo, Manifest.permission.POST_NOTIFICATIONS);
                } catch (Throwable t) {
                    FileLog.e("MygramNotificationUi request permission: " + t);
                }
            });
        }

        addButton(container, pick("打开应用通知设置", "Open app notification settings"), () -> openAppNotificationSettings(activity));
        if (!messageChannels.isEmpty() && Build.VERSION.SDK_INT >= 26) {
            addButton(container, pick("打开消息渠道设置（横幅/声音/锁屏）", "Open message channel settings"), () -> openChannelSettings(activity, messageChannels.get(0).getId()));
        }

        addButton(container, pick("电池优化：设为不限制", "Battery optimization: unrestricted"), () -> openBatterySettings(activity));
        addButton(container, pick("自启动 / 后台运行管理", "Auto-start / background management"), () -> openAutoStartSettings(activity));

        addButton(container, pick("发送测试通知（验证横幅）", "Send test notification"), () -> sendTestNotification(activity));
        addButton(container, pick("刷新状态", "Refresh status"), () -> rebuild(activity, container));

        TextView tip = new TextView(ctx);
        tip.setText(pick(
                "如果测试通知能弹横幅但聊天消息不弹：请用右上角日志查看 MygramNotify 开头的记录，并把最后几行发给开发者。",
                "If the test notification banners but chat messages do not, check logs prefixed with MygramNotify and send the last lines to the developer."));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setTextColor(0xFF9AA4B2);
        container.addView(tip, lp(0, 0, 0, 12, 0, 0));
    }

    private static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(AndroidUtilities.dp(l), AndroidUtilities.dp(t), AndroidUtilities.dp(r), AndroidUtilities.dp(b));
        return p;
    }

    private static void addButton(LinearLayout container, String text, Runnable onClick) {
        Context ctx = container.getContext();
        TextView button = new TextView(ctx);
        button.setText(text);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(0xFFFFFFFF);
        button.setGravity(Gravity.CENTER);
        button.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2563EB);
        bg.setCornerRadius(AndroidUtilities.dp(8));
        button.setBackground(bg);
        button.setOnClickListener(v -> {
            try {
                onClick.run();
            } catch (Throwable t) {
                FileLog.e("MygramNotificationUi click: " + t);
                Toast.makeText(ctx, String.valueOf(t), Toast.LENGTH_SHORT).show();
            }
        });
        container.addView(button, lp(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 10, 0, 0));
    }

    private static String importanceLabel(int importance) {
        if (importance >= NotificationManager.IMPORTANCE_MAX) return "紧急（可横幅）";
        if (importance >= NotificationManager.IMPORTANCE_HIGH) return "高（可横幅）";
        if (importance == NotificationManager.IMPORTANCE_DEFAULT) return "默认（通常不横幅）";
        if (importance == NotificationManager.IMPORTANCE_LOW) return "低（静默，不横幅）";
        if (importance == NotificationManager.IMPORTANCE_MIN) return "极低（静默）";
        if (importance == NotificationManager.IMPORTANCE_NONE) return "已关闭";
        return "未知(" + importance + ")";
    }

    private static String systemProp(String key) {
        try {
            Class<?> clazz = Class.forName("android.os.SystemProperties");
            Object value = clazz.getMethod("get", String.class).invoke(null, key);
            return value instanceof String ? (String) value : "";
        } catch (Throwable ignore) {
            return "";
        }
    }

    public static String oemLabel() {
        String who = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase();
        if (who.contains("xiaomi") || who.contains("redmi") || who.contains("poco") || who.contains("blackshark")) {
            String version = systemProp("ro.mi.os.version.name");
            if (TextUtils.isEmpty(version)) version = systemProp("ro.miui.ui.version.name");
            return TextUtils.isEmpty(version) ? "Xiaomi HyperOS/MIUI" : "Xiaomi HyperOS/MIUI " + version;
        }
        if (who.contains("oneplus") || who.contains("oppo") || who.contains("realme")) {
            String version = systemProp("ro.build.version.oplusrom");
            if (TextUtils.isEmpty(version)) version = systemProp("ro.build.version.opporom");
            return TextUtils.isEmpty(version) ? "OnePlus/OPPO ColorOS" : "OnePlus/OPPO ColorOS " + version;
        }
        return Build.MANUFACTURER + " " + Build.MODEL;
    }

    private static void openAppNotificationSettings(Activity activity) {
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= 26) {
                intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
                intent.putExtra("android.provider.extra.APP_PACKAGE", activity.getPackageName());
                intent.putExtra("app_package", activity.getPackageName());
                intent.putExtra("app_uid", activity.getApplicationInfo().uid);
            } else {
                intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName()));
            }
            activity.startActivity(intent);
        } catch (Throwable t) {
            FileLog.e("MygramNotificationUi app settings: " + t);
            openAppDetails(activity);
        }
    }

    private static void openChannelSettings(Activity activity, String channelId) {
        try {
            Intent intent = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
            intent.putExtra(Settings.EXTRA_CHANNEL_ID, channelId);
            intent.putExtra("android.provider.extra.APP_PACKAGE", activity.getPackageName());
            intent.putExtra("app_package", activity.getPackageName());
            intent.putExtra("app_uid", activity.getApplicationInfo().uid);
            activity.startActivity(intent);
        } catch (Throwable t) {
            FileLog.e("MygramNotificationUi channel settings: " + t);
            openAppNotificationSettings(activity);
        }
    }

    private static void openAppDetails(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName()));
            intent.addCategory(Intent.CATEGORY_DEFAULT);
            activity.startActivity(intent);
        } catch (Throwable t) {
            FileLog.e("MygramNotificationUi app details: " + t);
        }
    }

    private static void openBatterySettings(Activity activity) {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
                return;
            } catch (Throwable t) {
                FileLog.e("MygramNotificationUi battery request: " + t);
            }
            try {
                activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return;
            } catch (Throwable t) {
                FileLog.e("MygramNotificationUi battery settings: " + t);
            }
        }
        openAppDetails(activity);
    }

    private static void openAutoStartSettings(Activity activity) {
        String who = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase();
        String[][] candidates;
        if (who.contains("xiaomi") || who.contains("redmi") || who.contains("poco") || who.contains("blackshark")) {
            candidates = new String[][]{
                    {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                    {"com.miui.securitycenter", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"}
            };
        } else if (who.contains("oneplus") || who.contains("oppo") || who.contains("realme")) {
            candidates = new String[][]{
                    {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                    {"com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"},
                    {"com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"}
            };
        } else {
            candidates = new String[0][];
        }
        for (String[] c : candidates) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new android.content.ComponentName(c[0], c[1]));
                intent.putExtra("packageName", activity.getPackageName());
                activity.startActivity(intent);
                return;
            } catch (Throwable ignore) {
            }
        }
        if (who.contains("xiaomi") || who.contains("redmi") || who.contains("poco")) {
            try {
                Intent intent = new Intent("miui.intent.action.OP_AUTO_START");
                intent.addCategory(Intent.CATEGORY_DEFAULT);
                activity.startActivity(intent);
                return;
            } catch (Throwable ignore) {
            }
        }
        openAppDetails(activity);
    }

    private static void sendTestNotification(Activity activity) {
        Context ctx = activity;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationManagerCompat compat = NotificationManagerCompat.from(ctx);
        boolean granted = Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        if (!compat.areNotificationsEnabled() || !granted) {
            Toast.makeText(ctx, pick("通知总开关或权限未开启，请先点“申请通知权限/打开应用通知设置”", "Notifications are disabled; grant permission first"), Toast.LENGTH_LONG).show();
            openAppNotificationSettings(activity);
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                // Reset the test channel so we always test a fresh IMPORTANCE_HIGH channel.
                nm.deleteNotificationChannel(TEST_CHANNEL_ID);
                NotificationChannel channel = new NotificationChannel(TEST_CHANNEL_ID, pick("Mygram 消息通知测试", "Mygram message test"), NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(pick("验证消息横幅、声音和锁屏通知", "Verify message banner, sound and lock-screen notification"));
                channel.enableVibration(true);
                channel.setShowBadge(true);
                channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build();
                channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, attrs);
                nm.createNotificationChannel(channel);
            }
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (launch != null) launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent contentIntent = launch == null ? null : PendingIntent.getActivity(ctx, 0, launch, piFlags);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(ctx, TEST_CHANNEL_ID);
            } else {
                b = new Notification.Builder(ctx);
                b.setPriority(Notification.PRIORITY_HIGH);
                b.setDefaults(Notification.DEFAULT_ALL);
            }
            b.setSmallIcon(R.drawable.notification)
                    .setContentTitle(pick("Mygram 通知测试", "Mygram notification test"))
                    .setContentText(pick("如果你看到横幅并听到提示音，说明系统通知权限正常", "If you see a banner and hear a sound, system notifications work"))
                    .setStyle(new Notification.BigTextStyle().bigText(pick("如果你看到横幅并听到提示音，说明系统通知权限正常。如果只有状态栏图标，请开启悬浮/横幅通知和锁屏通知。", "If you only see a status bar icon, enable heads-up/banner and lock-screen notifications.")))
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setAutoCancel(true)
                    .setShowWhen(true)
                    .setWhen(System.currentTimeMillis())
                    .setVisibility(Notification.VISIBILITY_PUBLIC);
            if (contentIntent != null) b.setContentIntent(contentIntent);
            nm.notify(TEST_NOTIFICATION_ID, b.build());
            Toast.makeText(ctx, pick("已发送测试通知，请观察是否弹出横幅", "Test notification sent"), Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            FileLog.e("MygramNotificationUi test notification: " + t);
            Toast.makeText(ctx, String.valueOf(t), Toast.LENGTH_LONG).show();
        }
    }
}