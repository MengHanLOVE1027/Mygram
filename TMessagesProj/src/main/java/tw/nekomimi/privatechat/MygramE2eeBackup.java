package tw.nekomimi.privatechat;

import android.content.Context;

import org.telegram.messenger.FileLog;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * Automatically backs up the local E2EE identity key to the server by default.
 * This keeps reinstalling the app able to decrypt the account's previous chats and files.
 */
public final class MygramE2eeBackup {
    private static volatile boolean running;

    private MygramE2eeBackup() {}

    /** Silently uploads the automatic identity backup when a logged-in account has not synced one yet. */
    public static void ensureAutoBackup(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        if (!PrivateSession.INSTANCE.isLoggedIn(app)) return;
        final PrivateUser user = PrivateSession.INSTANCE.user(app);
        if (user == null || user.getId() <= 0L) return;
        final long uid = user.getId();
        if (MygramE2ee.isAutoBackupSynced(uid) || !MygramE2ee.hasLocalIdentity(uid)) return;
        final String baseUrl = PrivateSession.INSTANCE.baseUrl(app);
        final String token = PrivateSession.INSTANCE.token(app);
        if (baseUrl == null || baseUrl.isEmpty() || token == null || token.isEmpty()) return;
        if (running) return;
        running = true;
        new Thread(() -> {
            try {
                PrivateApiClient client = new PrivateApiClient(baseUrl, token);
                client.uploadAutoE2eeBackup(uid);
                FileLog.d("MygramE2eeBackup: automatic server backup saved for uid=" + uid);
            } catch (Throwable t) {
                FileLog.e("MygramE2eeBackup automatic backup failed: " + t.getMessage());
            } finally {
                running = false;
            }
        }, "MygramE2eeAutoBackup").start();
    }
}