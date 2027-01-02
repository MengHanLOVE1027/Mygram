package tw.nekomimi.privatechat;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;

import java.io.IOException;
import java.util.Locale;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateApiException;
import tw.nekomimi.privatechat.net.PrivateAuthResult;
import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * Self-service login password change. The server re-encrypts nothing: the client unwraps its
 * identity key with the old password, wraps it again for the new password, and uploads only the
 * new encrypted vault. The current device keeps the freshly rotated token; other devices are
 * asked to sign in again.
 */
public class MygramChangePasswordFragment extends BaseFragment {
    private EditTextBoldCursor oldPasswordField;
    private EditTextBoldCursor newPasswordField;
    private EditTextBoldCursor confirmPasswordField;
    private TextView submitButton;
    private TextView errorView;
    private boolean busy;

    private static String pick(String zh, String en) {
        return MygramStrings.pick(zh, en);
    }

    private static GradientDrawable roundedBackground(int color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(color);
        drawable.setCornerRadius(AndroidUtilities.dp(radiusDp));
        return drawable;
    }

    private static LinearLayout.LayoutParams lp(int width, int height, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.setMargins(AndroidUtilities.dp(left), AndroidUtilities.dp(top), AndroidUtilities.dp(right), AndroidUtilities.dp(bottom));
        return params;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(pick("修改登录密码", "Change login password"));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = root;

        ScrollView scrollView = new ScrollView(context);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(24));
        scrollView.addView(box, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrollView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = new TextView(context);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        title.setText(pick("设置新的登录密码", "Choose a new login password"));
        box.addView(title, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 2, 4, 6));

        TextView description = new TextView(context);
        description.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        description.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        description.setLineSpacing(AndroidUtilities.dp(3), 1f);
        description.setText(pick(
                "修改后，当前设备会保持登录，其他设备需要用新密码重新登录。\n新密码同时用于加密账号的聊天身份密钥，只保存在本机和服务器的密文中。",
                "This device stays signed in. Other devices will need to sign in again with the new password.\nThe new password also protects your encrypted chat identity; only encrypted data is stored on the server."));
        box.addView(description, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 0, 4, 14));

        oldPasswordField = addField(context, box,
                pick("当前密码", "Current password"),
                pick("输入当前登录密码", "Enter your current login password"),
                EditorInfo.IME_ACTION_NEXT);
        newPasswordField = addField(context, box,
                pick("新密码", "New password"),
                pick("至少 6 个字符", "At least 6 characters"),
                EditorInfo.IME_ACTION_NEXT);
        confirmPasswordField = addField(context, box,
                pick("确认新密码", "Confirm new password"),
                pick("再次输入新密码", "Enter the new password again"),
                EditorInfo.IME_ACTION_DONE);

        errorView = new TextView(context);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setVisibility(View.GONE);
        errorView.setPadding(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4), AndroidUtilities.dp(10));
        box.addView(errorView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        submitButton = new TextView(context);
        submitButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        submitButton.setTypeface(Typeface.DEFAULT_BOLD);
        submitButton.setTextColor(Color.WHITE);
        submitButton.setGravity(Gravity.CENTER);
        submitButton.setClickable(true);
        submitButton.setFocusable(true);
        submitButton.setBackground(roundedBackground(Theme.getColor(Theme.key_featuredStickers_addButton), 12));
        submitButton.setText(pick("确认修改", "Change password"));
        submitButton.setOnClickListener(v -> submit());
        box.addView(submitButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48), 0, 4, 0, 0));

        return root;
    }

    private EditTextBoldCursor addField(Context context, LinearLayout parent, String label, String hint, int imeAction) {
        LinearLayout group = new LinearLayout(context);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(6));
        group.setBackground(roundedBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 12));

        TextView labelView = new TextView(context);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        labelView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        labelView.setText(label);
        group.addView(labelView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setHint(hint);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setImeOptions(imeAction);
        field.setBackground(null);
        field.setPadding(0, AndroidUtilities.dp(5), 0, AndroidUtilities.dp(5));
        field.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        field.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        field.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setTypeface(Typeface.DEFAULT);
        group.addView(field, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(group, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 10));
        return field;
    }

    private void showError(String message) {
        if (errorView == null) return;
        errorView.setText(message);
        errorView.setVisibility(View.VISIBLE);
    }

    private void clearError() {
        if (errorView != null) errorView.setVisibility(View.GONE);
    }

    private void setBusy(boolean value) {
        busy = value;
        if (submitButton != null) {
            submitButton.setEnabled(!value);
            submitButton.setAlpha(value ? 0.6f : 1f);
            submitButton.setText(value ? pick("正在修改…", "Changing…") : pick("确认修改", "Change password"));
        }
        if (oldPasswordField != null) oldPasswordField.setEnabled(!value);
        if (newPasswordField != null) newPasswordField.setEnabled(!value);
        if (confirmPasswordField != null) confirmPasswordField.setEnabled(!value);
    }

    private void submit() {
        if (busy) return;
        clearError();
        String oldPassword = oldPasswordField.getText().toString();
        String newPassword = newPasswordField.getText().toString();
        String confirmPassword = confirmPasswordField.getText().toString();
        if (oldPassword.isEmpty()) {
            showError(pick("请输入当前密码", "Enter your current password"));
            return;
        }
        if (newPassword.length() < 6) {
            showError(pick("新密码至少需要 6 个字符", "New password must be at least 6 characters"));
            return;
        }
        if (newPassword.equals(oldPassword)) {
            showError(pick("新密码不能与当前密码相同", "New password must be different from the current password"));
            return;
        }
        if (!newPassword.equals(confirmPassword)) {
            showError(pick("两次输入的新密码不一致", "The new passwords do not match"));
            return;
        }

        final Context app = ApplicationLoader.applicationContext;
        if (app == null) {
            showError(pick("修改失败，请稍后重试", "Couldn't change password. Please try again"));
            return;
        }
        final String base = PrivateSession.INSTANCE.baseUrl(app);
        final String requestToken = PrivateSession.INSTANCE.token(app);
        PrivateUser self = PrivateSession.INSTANCE.user(app);
        final long uid = self == null ? 0 : self.getId();
        if (base == null || base.isEmpty() || requestToken == null || requestToken.isEmpty() || uid <= 0) {
            showError(pick("请先登录后再修改密码", "Please sign in before changing your password"));
            return;
        }

        final int account = currentAccount;
        final String oldValue = oldPassword;
        final String newValue = newPassword;
        setBusy(true);
        MygramRequestRouter.beginPasswordChange();
        Utilities.globalQueue.postRunnable(() -> {
            try {
                PrivateApiClient client = new PrivateApiClient(base, requestToken);
                PrivateAuthResult result = client.changePassword(uid, oldValue, newValue);
                if (result == null || result.getToken() == null || result.getToken().isEmpty()) {
                    throw new IOException("Mygram server returned an empty session");
                }
                // If the account or server changed while the request was running, never overwrite
                // the newer local session with this response.
                if (!base.equals(PrivateSession.INSTANCE.baseUrl(app))
                        || !requestToken.equals(PrivateSession.INSTANCE.token(app))) {
                    AndroidUtilities.runOnUIThread(() -> setBusy(false));
                    return;
                }
                PrivateSession.INSTANCE.saveAuth(app, base, result);
                MygramRealtime.ensureStarted(account, app);
                MygramRequestRouter.applySelfUser(account, result.getUser());
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (getParentActivity() != null) {
                        Toast.makeText(getParentActivity(), pick("密码已修改，其他设备需重新登录", "Password changed. Other devices need to sign in again"), Toast.LENGTH_LONG).show();
                    }
                    if (getParentActivity() != null) finishFragment();
                });
            } catch (Throwable t) {
                final String message = friendlyError(t);
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (getParentActivity() != null) showError(message);
                });
            } finally {
                MygramRequestRouter.endPasswordChange();
            }
        });
    }

    private static String friendlyError(Throwable t) {
        String raw = t == null ? null : t.getMessage();
        String lower = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (lower.contains("unable to decrypt") || lower.contains("current password is incorrect")) {
            return pick("当前密码不正确", "Current password is incorrect");
        }
        if (lower.contains("password must be at least 6")) {
            return pick("新密码至少需要 6 个字符", "New password must be at least 6 characters");
        }
        if (lower.contains("must be different from the current password")) {
            return pick("新密码不能与当前密码相同", "New password must be different from the current password");
        }
        if (lower.contains("invalid vault data")) {
            return pick("加密备份生成失败，请重试", "Could not prepare the encrypted backup. Please try again");
        }
        if (t instanceof PrivateApiException) {
            PrivateApiException exception = (PrivateApiException) t;
            if (exception.getStatus() == 401) return pick("当前密码不正确", "Current password is incorrect");
            if (exception.getStatus() == 429) return pick("操作过于频繁，请稍后再试", "Too many attempts. Please try again later");
            if (exception.getStatus() >= 500) return pick("服务器暂时不可用，请稍后再试", "The server is temporarily unavailable. Please try again later");
        }
        if (raw == null || raw.trim().isEmpty()) {
            return pick("修改失败，请稍后重试", "Couldn't change password. Please try again");
        }
        return raw;
    }
}
