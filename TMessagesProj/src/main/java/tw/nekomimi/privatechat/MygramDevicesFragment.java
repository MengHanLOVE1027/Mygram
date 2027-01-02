package tw.nekomimi.privatechat;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateDevice;

/**
 * Lists the devices bound to this Mygram account and lets the user revoke any device except the
 * one currently in use. Each device has its own E2EE identity key; a revoked device is signed out
 * immediately and is excluded from future message envelopes.
 */
public class MygramDevicesFragment extends BaseFragment {
    private LinearLayout listContainer;
    private boolean busy;
    private String baseUrl;
    private String requestToken;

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
        actionBar.setTitle(pick("已登录设备", "Active devices"));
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

        TextView description = new TextView(context);
        description.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        description.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        description.setLineSpacing(AndroidUtilities.dp(3), 1f);
        description.setText(pick(
                "每个设备使用独立的密钥。移除后，该设备会立即退出登录，也无法再解密之后的新消息。\n当前正在使用的设备不能在这里移除。",
                "Each device has its own encryption key. Removing a device signs it out immediately and excludes it from future encrypted messages.\nThe device you are using now cannot be removed here."));
        box.addView(description, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 2, 4, 12));

        listContainer = new LinearLayout(context);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        box.addView(listContainer, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0));

        return root;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!busy && listContainer != null) {
            reload();
        }
    }

    private void showStatus(String message, boolean retryable) {
        if (listContainer == null) return;
        listContainer.removeAllViews();
        TextView status = new TextView(getParentActivity());
        status.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        status.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        status.setGravity(Gravity.CENTER);
        status.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(32), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        status.setText(message);
        listContainer.addView(status, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0));
        if (retryable) {
            TextView retry = new TextView(getParentActivity());
            retry.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            retry.setTypeface(Typeface.DEFAULT_BOLD);
            retry.setTextColor(Theme.getColor(Theme.key_featuredStickers_addButton));
            retry.setGravity(Gravity.CENTER);
            retry.setPadding(0, AndroidUtilities.dp(10), 0, AndroidUtilities.dp(10));
            retry.setText(pick("重试", "Retry"));
            retry.setOnClickListener(v -> {
                if (!busy) reload();
            });
            listContainer.addView(retry, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0));
        }
    }

    private void reload() {
        if (listContainer == null) return;
        final Context app = ApplicationLoader.applicationContext;
        final String base = app == null ? null : PrivateSession.INSTANCE.baseUrl(app);
        final String token = app == null ? null : PrivateSession.INSTANCE.token(app);
        if (TextUtils.isEmpty(base) || TextUtils.isEmpty(token)) {
            showStatus(pick("请先登录后管理设备", "Please sign in to manage devices"), false);
            return;
        }
        baseUrl = base;
        requestToken = token;
        busy = true;
        showStatus(pick("正在加载设备…", "Loading devices…"), false);

        Utilities.globalQueue.postRunnable(() -> {
            try {
                final List<PrivateDevice> devices = new PrivateApiClient(base, token).listDevices();
                AndroidUtilities.runOnUIThread(() -> {
                    if (listContainer == null) return;
                    busy = false;
                    renderDevices(devices == null ? new ArrayList<>() : devices);
                });
            } catch (Throwable e) {
                final String message = e.getMessage() == null ? "" : e.getMessage();
                AndroidUtilities.runOnUIThread(() -> {
                    if (listContainer == null) return;
                    busy = false;
                    showStatus(pick("加载失败", "Couldn't load devices") + (message.isEmpty() ? "" : "：" + message), true);
                });
            }
        });
    }

    private void renderDevices(List<PrivateDevice> devices) {
        if (listContainer == null) return;
        listContainer.removeAllViews();
        if (devices.isEmpty()) {
            showStatus(pick("没有已登录的设备", "No active devices"), true);
            return;
        }
        for (int i = 0; i < devices.size(); i++) {
            final PrivateDevice device = devices.get(i);
            if (device == null) continue;
            LinearLayout card = new LinearLayout(getParentActivity());
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));
            card.setBackground(roundedBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 14));

            LinearLayout titleRow = new LinearLayout(getParentActivity());
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView nameView = new TextView(getParentActivity());
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            String displayName = device.getName() == null ? "" : device.getName().trim();
            if (displayName.isEmpty()) displayName = pick("未命名设备", "Unnamed device");
            nameView.setText(displayName);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            titleRow.addView(nameView, nameLp);

            if (device.getCurrent()) {
                TextView badge = new TextView(getParentActivity());
                badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setTextColor(Color.WHITE);
                badge.setGravity(Gravity.CENTER);
                badge.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
                badge.setBackground(roundedBackground(Theme.getColor(Theme.key_featuredStickers_addButton), 10));
                badge.setText(pick("当前设备", "This device"));
                LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                badgeLp.setMargins(AndroidUtilities.dp(8), 0, 0, 0);
                titleRow.addView(badge, badgeLp);
            }
            card.addView(titleRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView meta = new TextView(getParentActivity());
            meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            meta.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            String platform = device.getPlatform() == null || device.getPlatform().trim().isEmpty()
                    ? pick("未知平台", "Unknown platform") : device.getPlatform().trim();
            String lastSeen = device.getLastSeenAt() > 0
                    ? DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault()).format(new Date(device.getLastSeenAt() * 1000L))
                    : pick("未知时间", "unknown");
            meta.setText(platform + " · " + pick("最后活跃：", "Last active: ") + lastSeen);
            card.addView(meta, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 5, 0, 0));

            String fingerprint = fingerprint(device.getPublicKey());
            if (!fingerprint.isEmpty()) {
                TextView fp = new TextView(getParentActivity());
                fp.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                fp.setTypeface(Typeface.MONOSPACE);
                fp.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                fp.setText(pick("密钥指纹：", "Key fingerprint: ") + fingerprint);
                card.addView(fp, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 4, 0, 0));
            }

            if (!device.getCurrent()) {
                TextView revoke = new TextView(getParentActivity());
                revoke.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                revoke.setTypeface(Typeface.DEFAULT_BOLD);
                revoke.setTextColor(Color.WHITE);
                revoke.setGravity(Gravity.CENTER);
                revoke.setPadding(0, AndroidUtilities.dp(10), 0, AndroidUtilities.dp(10));
                revoke.setBackground(roundedBackground(Theme.getColor(Theme.key_text_RedRegular), 10));
                revoke.setText(pick("移除这台设备", "Remove this device"));
                revoke.setOnClickListener(v -> confirmRevoke(device));
                card.addView(revoke, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 12, 0, 0));
            }

            listContainer.addView(card, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 10));
        }
    }

    private void confirmRevoke(final PrivateDevice device) {
        if (device == null || device.getCurrent() || busy) return;
        String displayName = device.getName() == null ? "" : device.getName().trim();
        if (displayName.isEmpty()) displayName = pick("未命名设备", "Unnamed device");
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(pick("移除设备", "Remove device"));
        builder.setMessage(pick(
                "确定移除“" + displayName + "”吗？该设备会立即退出登录，也无法再解密之后的新消息。",
                "Remove \"" + displayName + "\"? It will be signed out immediately and won't be able to decrypt new messages."));
        builder.setPositiveButton(pick("移除", "Remove"), (dialog, which) -> revoke(device));
        builder.setNegativeButton(pick("取消", "Cancel"), null);
        builder.show();
    }

    private void revoke(final PrivateDevice device) {
        if (busy || device == null || device.getCurrent()) return;
        final Context app = ApplicationLoader.applicationContext;
        final String base = baseUrl;
        final String token = requestToken;
        if (app == null || TextUtils.isEmpty(base) || TextUtils.isEmpty(token)) {
            Toast.makeText(app == null ? getParentActivity() : app, pick("请先登录后管理设备", "Please sign in to manage devices"), Toast.LENGTH_SHORT).show();
            return;
        }
        busy = true;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                new PrivateApiClient(base, token).revokeDevice(device.getDeviceId());
                AndroidUtilities.runOnUIThread(() -> {
                    if (listContainer == null) return;
                    busy = false;
                    Toast.makeText(app, pick("设备已移除", "Device removed"), Toast.LENGTH_SHORT).show();
                    reload();
                });
            } catch (Throwable e) {
                final String message = e.getMessage() == null ? "" : e.getMessage();
                AndroidUtilities.runOnUIThread(() -> {
                    if (listContainer == null) return;
                    busy = false;
                    Toast.makeText(app, pick("移除失败", "Couldn't remove device") + (message.isEmpty() ? "" : "：" + message), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private static String fingerprint(String publicKey) {
        if (publicKey == null || publicKey.isEmpty()) return "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(publicKey.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                if (i == 4) sb.append('-');
                sb.append(String.format(Locale.ROOT, "%02X", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }
}
