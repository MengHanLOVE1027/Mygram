package tw.nekomimi.privatechat;

import android.content.Context;

/**
 * Legacy hook retained for source compatibility only. Passwordless automatic identity
 * backups are intentionally disabled: identities are stored exclusively in the
 * password-encrypted vault API instead of cloud key/value storage.
 */
public final class MygramE2eeBackup {
    private MygramE2eeBackup() {}

    public static void ensureAutoBackup(Context context) {
        // Intentionally a no-op. Never upload a passwordless identity copy.
    }
}
