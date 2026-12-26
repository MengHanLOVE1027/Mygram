package tw.nekomimi.privatechat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.atomic.AtomicBoolean;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;

/** Keeps the Mygram WebSocket alive while the app is in the background. */
public class MygramConnectionService extends Service {
    private static final String CHANNEL_ID = "mygram_background_quiet";
    private static final String LEGACY_CHANNEL_ID = "mygram_background";
    private static final int NOTIFICATION_ID = 0x4d47;
    private static final AtomicBoolean startRequested = new AtomicBoolean(false);
    private static final AtomicBoolean running = new AtomicBoolean(false);

    public static boolean isRunning() {
        return running.get();
    }

    public static void start(Context context) {
        if (context == null) return;
        if (!startRequested.compareAndSet(false, true)) return;
        try {
            Intent intent = new Intent(context.getApplicationContext(), MygramConnectionService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                context.getApplicationContext().startForegroundService(intent);
            } else {
                context.getApplicationContext().startService(intent);
            }
        } catch (Throwable t) {
            startRequested.set(false);
            FileLog.e("MygramConnectionService start failed: " + t);
        }
    }

    public static void stop(Context context) {
        startRequested.set(false);
        if (context == null) return;
        try {
            context.getApplicationContext().stopService(new Intent(context.getApplicationContext(), MygramConnectionService.class));
        } catch (Throwable ignore) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running.set(true);
        createChannel();
        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            FileLog.e("MygramConnectionService startForeground failed: " + t);
        }
        FileLog.d("MygramConnectionService onCreate");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            boolean enabled = nm != null && nm.areNotificationsEnabled();
            int quietImportance = -1;
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                NotificationChannel quiet = nm.getNotificationChannel(CHANNEL_ID);
                if (quiet != null) quietImportance = quiet.getImportance();
            }
            FileLog.d("MygramConnectionService onStartCommand notificationsEnabled=" + enabled + " quietImportance=" + quietImportance);
            MygramRealtime.ensureStarted(0, getApplicationContext());
            MygramUpdater.autoCheck(getApplicationContext());
        } catch (Throwable t) {
            FileLog.e("MygramConnectionService onStartCommand: " + t);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        startRequested.set(false);
        running.set(false);
        FileLog.d("MygramConnectionService onDestroy");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            try {
                if (nm.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_ID);
                }
            } catch (Throwable ignore) {}
            NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
            if (existing != null) return;
            String name = LocaleController.getString(R.string.MygramBackgroundChannel);
            if (name == null || name.isEmpty() || name.startsWith("MygramBackgroundChannel")) {
                name = "后台连接（静默）";
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_MIN);
            channel.setDescription("保持与 Mygram 服务器的后台连接，不响铃、不弹窗");
            channel.setSound(null, null);
            channel.setShowBadge(false);
            channel.enableLights(false);
            channel.enableVibration(false);
            nm.createNotificationChannel(channel);
        } catch (Throwable t) {
            FileLog.e("MygramConnectionService createChannel: " + t);
        }
    }

    private Notification buildNotification() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent pending = null;
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            pending = PendingIntent.getActivity(this, 0, launch, piFlags);
        }
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
            builder.setPriority(Notification.PRIORITY_MIN);
        }
        String title = LocaleController.getString(R.string.MygramBackgroundTitle);
        if (title == null || title.isEmpty() || title.startsWith("MygramBackgroundTitle")) title = "Mygram";
        String text = LocaleController.getString(R.string.MygramBackgroundText);
        if (text == null || text.isEmpty() || text.startsWith("MygramBackgroundText")) text = "正在后台接收消息";
        builder.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.notification)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
        if (pending != null) builder.setContentIntent(pending);
        return builder.build();
    }
}
