package org.telegram.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Components.SlideView;

import java.util.ArrayList;
import java.util.List;

import tw.nekomimi.privatechat.MygramServers;
import tw.nekomimi.privatechat.MygramStrings;

/** Mygram authentication using the original Nekogram login controls and animations. */
public class MygramServerLoginView extends SlideView {

    public interface Listener {
        void onSubmit(MygramServerLoginView view);
        void onError(String message);
    }

    private final Listener listener;
    private final RLottieImageView imageView;
    private final TextView titleView;
    private final TextView subtitleView;
    private final TextView toggleView;
    private final EditTextBoldCursor serverField;
    private final EditTextBoldCursor identifierField;
    private final EditTextBoldCursor emailField;
    private final EditTextBoldCursor phoneField;
    private final EditTextBoldCursor usernameField;
    private final EditTextBoldCursor displayNameField;
    private final EditTextBoldCursor passwordField;
    private final EditTextBoldCursor inviteField;
    private final OutlineTextContainerView identifierOutline;
    private final OutlineTextContainerView emailOutline;
    private final OutlineTextContainerView phoneOutline;
    private final OutlineTextContainerView usernameOutline;
    private final OutlineTextContainerView displayNameOutline;
    private final OutlineTextContainerView inviteOutline;
    private final ArrayList<OutlineTextContainerView> outlines = new ArrayList<>();
    private final ArrayList<EditTextBoldCursor> fields = new ArrayList<>();
    private boolean registerMode;
    private boolean busy;

    public MygramServerLoginView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);

        imageView = new RLottieImageView(context);
        imageView.setAnimation(R.raw.tsv_setup_intro, 104, 104);
        imageView.setAutoRepeat(false);
        addView(imageView, LayoutHelper.createLinear(104, 104, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 8));

        titleView = new TextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setGravity(Gravity.CENTER);
        addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 4, 24, 0));

        subtitleView = new TextView(context);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setLineSpacing(AndroidUtilities.dp(3), 1f);
        subtitleView.setText(MygramStrings.pick("仅支持连接自建服务器\n使用用户名、邮箱或手机号登录", "Self-hosted servers only\nSign in with username, email or phone"));
        addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 28, 10, 28, 22));

        OutlineTextContainerView serverOutline = addOutline(MygramStrings.pick("服务器（点击添加/切换）", "Server (tap to add/switch)"));
        serverField = (EditTextBoldCursor) serverOutline.getAttachedEditText();
        serverField.setFocusable(false);
        serverField.setClickable(true);
        serverField.setLongClickable(false);
        serverField.setInputType(InputType.TYPE_NULL);
        serverField.setImeOptions(EditorInfo.IME_ACTION_NONE);
        serverField.setOnClickListener(v -> {
            if (!busy) showServerPicker();
        });
        refreshServerField();

        identifierOutline = addOutline(MygramStrings.pick("用户名 / 邮箱 / 手机号", "Username / Email / Phone"));
        identifierField = (EditTextBoldCursor) identifierOutline.getAttachedEditText();
        identifierField.setHint(MygramStrings.pick("输入用户名、邮箱或手机号", "Enter username, email or phone"));
        configureField(identifierField, InputType.TYPE_CLASS_TEXT, false);

        usernameOutline = addOutline(MygramStrings.pick("用户名（必填）", "Username (required)"));
        usernameField = (EditTextBoldCursor) usernameOutline.getAttachedEditText();
        usernameField.setHint(MygramStrings.pick("3–32 位字母、数字或下划线", "3–32 letters, digits or underscores"));
        configureField(usernameField, InputType.TYPE_CLASS_TEXT, false);

        emailOutline = addOutline(MygramStrings.pick("邮箱（选填，无需验证码）", "Email (optional, no verification)"));
        emailField = (EditTextBoldCursor) emailOutline.getAttachedEditText();
        emailField.setHint(MygramStrings.pick("例如 name@example.com", "e.g. name@example.com"));
        configureField(emailField, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, false);

        phoneOutline = addOutline(MygramStrings.pick("手机号（选填）", "Phone number (optional)"));
        phoneField = (EditTextBoldCursor) phoneOutline.getAttachedEditText();
        phoneField.setHint(MygramStrings.pick("例如 +86 138 0000 0000", "e.g. +86 138 0000 0000"));
        configureField(phoneField, InputType.TYPE_CLASS_PHONE, false);

        displayNameOutline = addOutline(MygramStrings.pick("显示名称（选填）", "Display name (optional)"));
        displayNameField = (EditTextBoldCursor) displayNameOutline.getAttachedEditText();
        configureField(displayNameField, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false);
        passwordField = addField(MygramStrings.pick("密码", "Password"), MygramStrings.pick("至少 6 位", "At least 6 characters"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        inviteOutline = addOutline(MygramStrings.pick("邀请码（服务器开启时必填）", "Invite code (required if enabled by server)"));
        inviteField = (EditTextBoldCursor) inviteOutline.getAttachedEditText();
        configureField(inviteField, InputType.TYPE_CLASS_TEXT, false);

        toggleView = new TextView(context);
        toggleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        toggleView.setTypeface(AndroidUtilities.bold());
        toggleView.setGravity(Gravity.CENTER);
        toggleView.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(18), AndroidUtilities.dp(16), AndroidUtilities.dp(22));
        toggleView.setOnClickListener(v -> {
            if (!busy) {
                setRegisterMode(!registerMode);
            }
        });
        addView(toggleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        setRegisterMode(false);
        updateColors();
    }

    private void refreshServerField() {
        String current = MygramServers.currentUrl(getContext());
        serverField.setHint(MygramStrings.pick("点击添加自建服务器", "Tap to add a self-hosted server"));
        serverField.setText(current);
    }

    private void showServerPicker() {
        final Context context = getContext();
        final List<MygramServers.ServerEntry> servers = MygramServers.getAll(context);
        final String current = MygramServers.currentUrl(context);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(8);
        container.setPadding(0, pad, 0, pad);

        if (servers.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            empty.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            empty.setGravity(Gravity.CENTER);
            empty.setText(MygramStrings.pick("还没有自建服务器\n点击下方“添加服务器”输入地址", "No self-hosted servers yet\nTap “Add server” below to enter an address"));
            empty.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(18), AndroidUtilities.dp(20), AndroidUtilities.dp(18));
            container.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        for (MygramServers.ServerEntry entry : servers) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(10), AndroidUtilities.dp(16), AndroidUtilities.dp(10));
            row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
            row.setOnClickListener(v -> {
                if (MygramServers.select(context, entry.url)) {
                    refreshServerField();
                    Toast.makeText(context, MygramStrings.pick("已选择 ", "Selected ") + entry.name, Toast.LENGTH_SHORT).show();
                }
            });

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(context);
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            name.setTypeface(entry.url.equals(current) ? AndroidUtilities.bold() : Typeface.DEFAULT);
            name.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            name.setText(entry.name);
            texts.addView(name, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            TextView url = new TextView(context);
            url.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            url.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            url.setSingleLine(true);
            url.setText(entry.url);
            texts.addView(url, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView delete = new TextView(context);
            delete.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            delete.setTypeface(AndroidUtilities.bold());
            delete.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
            delete.setText(MygramStrings.pick("删除", "Delete"));
            delete.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
            delete.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
            delete.setOnClickListener(v -> confirmDeleteServer(context, entry));
            row.addView(delete, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            container.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(MygramStrings.pick("选择自建服务器", "Select self-hosted server"));
        builder.setSubtitle(servers.isEmpty() ? MygramStrings.pick("仅支持自建服务器，请先添加", "Self-hosted servers only. Please add one first.") : MygramStrings.pick("仅支持自建服务器，点击即可切换", "Self-hosted servers only. Tap to switch."));
        builder.setView(container);
        builder.setNeutralButton(MygramStrings.pick("添加服务器", "Add server"), (dialog, which) -> showAddServerDialog(context));
        builder.setNegativeButton(MygramStrings.pick("关闭", "Close"), null);
        builder.create().show();
    }

    private void showAddServerDialog(Context context) {
        EditTextBoldCursor input = new EditTextBoldCursor(context);
        input.setHint(MygramStrings.pick("例如 https://example.com", "e.g. https://example.com"));
        input.setEllipsize(null);
        input.setHorizontallyScrolling(true);
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
        input.setCursorSize(AndroidUtilities.dp(20));
        input.setCursorWidth(1.5f);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setBackground(null);
        int padding = AndroidUtilities.dp(16);
        input.setPadding(padding, padding, padding, padding);

        FrameLayout box = new FrameLayout(context);
        box.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 16, 12, 16, 4));

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(MygramStrings.pick("添加自建服务器", "Add self-hosted server"));
        builder.setView(box);
        builder.setPositiveButton(MygramStrings.pick("添加", "Add"), (dialog, which) -> {
            String raw = input.getText().toString().trim();
            String normalized = MygramServers.normalize(raw);
            if (normalized == null) {
                Toast.makeText(context, MygramStrings.pick("请输入有效的服务器地址", "Enter a valid server address"), Toast.LENGTH_SHORT).show();
                return;
            }
            if (MygramServers.isTelegramOfficial(normalized)) {
                Toast.makeText(context, MygramStrings.pick("仅支持自建服务器，不支持 Telegram 官方地址", "Self-hosted servers only. Telegram official addresses are not supported."), Toast.LENGTH_SHORT).show();
                return;
            }
            if (!MygramServers.addCustom(context, normalized)) {
                Toast.makeText(context, MygramStrings.pick("这个服务器已经在列表中", "This server is already in the list"), Toast.LENGTH_SHORT).show();
                return;
            }
            MygramServers.select(context, normalized);
            refreshServerField();
            Toast.makeText(context, MygramStrings.pick("已添加并切换到该服务器", "Added and switched to this server"), Toast.LENGTH_SHORT).show();
        });
        builder.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
        builder.create().show();
    }

    private void confirmDeleteServer(Context context, MygramServers.ServerEntry entry) {
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(MygramStrings.pick("删除服务器", "Delete server"));
        builder.setMessage(MygramStrings.pick("确定删除“", "Delete “") + entry.name + MygramStrings.pick("”吗？删除后需要重新添加才能再次使用。", "”? You will need to add it again to use it."));
        builder.setPositiveButton(MygramStrings.pick("删除", "Delete"), (dialog, which) -> {
            if (MygramServers.removeCustom(context, entry.url)) {
                refreshServerField();
                Toast.makeText(context, MygramStrings.pick("已删除", "Deleted"), Toast.LENGTH_SHORT).show();
            }
        });
        builder.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
        builder.create().show();
    }

    private OutlineTextContainerView addOutline(String label) {
        Context context = getContext();
        OutlineTextContainerView outline = new OutlineTextContainerView(context);
        outline.setText(label);
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setBackground(null);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        field.setMaxLines(1);
        field.setSingleLine(true);
        field.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        int padding = AndroidUtilities.dp(16);
        field.setPadding(padding, padding, padding, padding);
        field.setOnFocusChangeListener((v, hasFocus) -> outline.animateSelection(hasFocus ? 1f : 0f));
        outline.attachEditText(field);
        outline.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        outlines.add(outline);
        fields.add(field);
        addView(outline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 9, 16, 0));
        return outline;
    }

    private EditTextBoldCursor addField(String label, String hint, int inputType, boolean password) {
        OutlineTextContainerView outline = addOutline(label);
        EditTextBoldCursor field = (EditTextBoldCursor) outline.getAttachedEditText();
        configureField(field, inputType, password);
        field.setHint(hint);
        return field;
    }

    private void configureField(EditTextBoldCursor field, int inputType, boolean password) {
        if (field == null) return;
        field.setInputType(inputType);
        if (password) {
            field.setTransformationMethod(PasswordTransformationMethod.getInstance());
        }
        field.setTypeface(Typeface.DEFAULT);
        field.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        field.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT && v == passwordField) {
                onNextPressed(null);
                return true;
            }
            return false;
        });
    }

    private void setRegisterMode(boolean register) {
        registerMode = register;
        titleView.setText(register ? MygramStrings.pick("注册 Mygram", "Sign up for Mygram") : MygramStrings.pick("登录 Mygram", "Sign in to Mygram"));
        identifierOutline.setVisibility(register ? GONE : VISIBLE);
        usernameOutline.setVisibility(register ? VISIBLE : GONE);
        emailOutline.setVisibility(register ? VISIBLE : GONE);
        phoneOutline.setVisibility(register ? VISIBLE : GONE);
        displayNameOutline.setVisibility(register ? VISIBLE : GONE);
        inviteOutline.setVisibility(register ? VISIBLE : GONE);
        toggleView.setText(register ? MygramStrings.pick("已有账号？返回登录", "Already have an account? Sign in") : MygramStrings.pick("没有账号？注册新账号", "No account? Sign up"));
        passwordField.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
    }

    @Override
    public void onNextPressed(String code) {
        if (busy) return;
        String server = getServerUrl();
        String password = getPassword();
        if (server.isEmpty()) {
            listener.onError(MygramStrings.pick("请先添加并选择自建服务器", "Add and select a self-hosted server first"));
            return;
        }
        if (registerMode) {
            String username = getUsername();
            if (username.length() < 3 || !username.matches("[A-Za-z0-9_]{3,32}")) {
                listener.onError(MygramStrings.pick("用户名需为 3–32 位字母、数字或下划线", "Username must be 3–32 letters, digits or underscores"));
                return;
            }
            String email = getEmail();
            if (!email.isEmpty() && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                listener.onError(MygramStrings.pick("请输入有效的邮箱地址，或留空", "Enter a valid email address or leave it blank"));
                return;
            }
            String phone = getPhone();
            if (!phone.isEmpty() && !isValidPhone(phone)) {
                listener.onError(MygramStrings.pick("请输入有效的手机号，或留空", "Enter a valid phone number or leave it blank"));
                return;
            }
        } else if (getLoginIdentifier().isEmpty()) {
            listener.onError(MygramStrings.pick("请输入用户名、邮箱或手机号", "Enter username, email or phone"));
            return;
        }
        if (password.length() < 6) {
            listener.onError(MygramStrings.pick("密码至少需要 6 位", "Password must be at least 6 characters"));
            return;
        }
        busy = true;
        listener.onSubmit(this);
    }

    public void setBusy(boolean value) {
        busy = value;
        for (EditText field : fields) {
            if (field == serverField) continue;
            field.setEnabled(!value);
        }
        serverField.setEnabled(!value);
        toggleView.setEnabled(!value);
        toggleView.setAlpha(value ? 0.5f : 1f);
    }

    @Override
    public void onCancelPressed() {
        setBusy(false);
    }

    @Override
    public void onShow() {
        refreshServerField();
        imageView.playAnimation();
    }

    @Override
    public String getHeaderName() {
        return "Mygram";
    }

    @Override
    public void updateColors() {
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        toggleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
        toggleView.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
        for (OutlineTextContainerView outline : outlines) outline.updateColors();
        for (EditTextBoldCursor field : fields) {
            field.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            field.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
            field.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
        }
    }

    public boolean isRegisterMode() { return registerMode; }
    public String getServerUrl() { return MygramServers.currentUrl(getContext()); }
    private boolean isValidPhone(String phone) {
        String digits = phone.replaceAll("[^0-9]", "");
        return digits.length() >= 5 && digits.length() <= 20 && phone.matches("[+＋0-9\\s\\-().]+");
    }
    public String getLoginIdentifier() { return identifierField.getText().toString().trim(); }
    public String getEmail() { return emailField.getText().toString().trim(); }
    public String getPhone() { return phoneField.getText().toString().trim(); }
    public String getUsername() { return usernameField.getText().toString().trim(); }
    public String getDisplayName() { return displayNameField.getText().toString().trim(); }
    public String getPassword() { return passwordField.getText().toString(); }
    public String getInviteCode() { return inviteField.getText().toString().trim(); }
}