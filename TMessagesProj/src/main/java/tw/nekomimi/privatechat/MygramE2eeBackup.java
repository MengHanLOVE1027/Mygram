package tw.nekomimi.privatechat;

import android.content.Context;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * One-time prompt for accounts that upgraded from builds without encrypted identity backup.
 * After a successful login with the new build the backup is already uploaded and this prompt is skipped.
 */
public final class MygramE2eeBackup {
    private static boolean promptedThisProcess;

    private MygramE2eeBackup() {}

    public static void maybePrompt(LaunchActivity activity) {
        if (activity == null || activity.isFinishing() || promptedThisProcess) return;
        try {
            Context context = activity.getApplicationContext();
            if (!PrivateSession.INSTANCE.isLoggedIn(context)) return;
            PrivateUser user = PrivateSession.INSTANCE.user(context);
            if (user == null || user.getId() <= 0L) return;
            final long uid = user.getId();
            if (MygramE2ee.isBackupSynced(uid) || !MygramE2ee.hasLocalIdentity(uid)) return;
            final String baseUrl = PrivateSession.INSTANCE.baseUrl(context);
            if (baseUrl == null || baseUrl.isEmpty()) return;
            promptedThisProcess = true;

            final EditText input = new EditText(activity);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            input.setHint(MygramStrings.pick("账号密码", "Account password"));
            input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            input.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));

            FrameLayout box = new FrameLayout(activity);
            box.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(8), AndroidUtilities.dp(20), AndroidUtilities.dp(4));
            box.addView(input, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(MygramStrings.pick("启用聊天记录加密备份", "Enable encrypted chat backup"));
            builder.setMessage(MygramStrings.pick(
                    "卸载应用会清除本机解密密钥，导致旧聊天记录和文件无法解密。\n\n请输入账号密码，将当前设备密钥用密码加密备份到服务器。重新安装并登录后可自动恢复历史聊天记录和文件。",
                    "Uninstalling the app removes the local decryption key, so old chats and files cannot be decrypted.\n\nEnter your account password to save the current device key encrypted to the server, so it can be restored after reinstalling and signing in."));
            builder.setView(box);
            builder.setPositiveButton(MygramStrings.pick("启用备份", "Enable backup"), (dialog, which) -> {
                String password = input.getText() == null ? "" : input.getText().toString();
                if (password.isEmpty()) {
                    Toast.makeText(context, MygramStrings.pick("请输入账号密码", "Enter your account password"), Toast.LENGTH_SHORT).show();
                    return;
                }
                new Thread(() -> {
                    try {
                        PrivateApiClient client = new PrivateApiClient(baseUrl);
                        client.login(user.getUsername(), password);
                        client.uploadE2eeBackup(uid, password);
                        AndroidUtilities.runOnUIThread(() -> {
                            Toast.makeText(context, MygramStrings.pick("聊天记录加密备份已启用", "Encrypted chat backup enabled"), Toast.LENGTH_SHORT).show();
                        });
                    } catch (Throwable t) {
                        FileLog.e("MygramE2eeBackup enable failed: " + t.getMessage());
                        final String msg = t.getMessage() == null || t.getMessage().isEmpty()
                                ? MygramStrings.pick("未知错误", "Unknown error") : t.getMessage();
                        AndroidUtilities.runOnUIThread(() -> {
                            Toast.makeText(context, MygramStrings.pick("启用失败：", "Failed: ") + msg, Toast.LENGTH_LONG).show();
                        });
                    }
                }, "MygramE2eeBackup").start();
            });
            builder.setNegativeButton(MygramStrings.pick("稍后", "Later"), null);
            AlertDialog dialog = builder.create();
            dialog.setCancelable(false);
            dialog.setCanceledOnTouchOutside(false);
            dialog.show();
        } catch (Throwable t) {
            FileLog.e("MygramE2eeBackup prompt failed: " + t);
        }
    }
}