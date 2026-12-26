package tw.nekomimi.privatechat;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import tw.nekomimi.privatechat.net.PrivateUser;

/** Server chooser with latency probing, saved account info and retry/switch prompts. */
public final class MygramServersUi {
    private MygramServersUi() {}

    private interface OnRetry {
        void run();
    }

    public static void show(Activity activity) {
        if (activity == null) return;
        final Context ctx = activity;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(MygramStrings.pick("Mygram 服务器", "Mygram Servers"));
        final LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(4);
        container.setPadding(pad, pad, pad, pad);
        OnRetry retry = new OnRetry() {
            @Override
            public void run() {
                rebuild(activity, container);
            }
        };
        rebuild(activity, container);
        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(container);
        builder.setView(scroll);
        builder.setNeutralButton(MygramStrings.pick("添加服务器", "Add server"), (dialog, which) -> showAddDialog(activity));
        builder.setNegativeButton(MygramStrings.pick("关闭", "Close"), null);
        AlertDialog dlg = builder.create();
        dlg.show();
        // Kick off latency checks once the dialog is on screen.
        checkAll(activity, container, false);
    }

    private static LinearLayout.LayoutParams lp(int w, int h, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(w, h);
        params.setMargins(AndroidUtilities.dp(left), AndroidUtilities.dp(top), AndroidUtilities.dp(right), AndroidUtilities.dp(bottom));
        return params;
    }

    private static void rebuild(Activity activity, LinearLayout container) {
        Context ctx = activity;
        container.removeAllViews();

        String currentUrl = MygramServers.currentUrl(ctx);
        PrivateUser self = PrivateSession.INSTANCE.user(ctx);
        boolean loggedIn = PrivateSession.INSTANCE.isLoggedIn(ctx);

        TextView currentHeader = new TextView(ctx);
        currentHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        currentHeader.setTypeface(Typeface.DEFAULT_BOLD);
        currentHeader.setTextColor(Theme.getColor(Theme.key_dialogTextBlue));
        currentHeader.setText(MygramStrings.pick("当前账号", "Current account"));
        container.addView(currentHeader, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 6, 8, 2));

        TextView account = new TextView(ctx);
        account.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        account.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        String accText;
        if (loggedIn && self != null) {
            String display = self.getDisplayName() == null ? "" : self.getDisplayName();
            String username = self.getUsername() == null ? "" : self.getUsername();
            accText = (display.isEmpty() ? username : display) + (username.isEmpty() ? "" : "  @" + username);
            accText += "\n" + currentUrl;
        } else {
            accText = MygramStrings.pick("未登录", "Not logged in") + (currentUrl.isEmpty() ? "" : "\n" + currentUrl);
        }
        account.setText(accText);
        account.setLineSpacing(AndroidUtilities.dp(2), 1f);
        container.addView(account, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, 8, 8));

        List<MygramServers.ServerEntry> servers = MygramServers.getAll(ctx);
        TextView listHeader = new TextView(ctx);
        listHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        listHeader.setTypeface(Typeface.DEFAULT_BOLD);
        listHeader.setTextColor(Theme.getColor(Theme.key_dialogTextBlue));
        listHeader.setText(MygramStrings.pick("服务器列表（长按可删除）", "Servers (long press to delete)"));
        container.addView(listHeader, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 8, 8, 4));

        if (servers.isEmpty()) {
            TextView empty = new TextView(ctx);
            empty.setText(MygramStrings.pick("还没有添加服务器，点左下角“添加服务器”。", "No servers yet. Tap “Add server”."));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            empty.setTextColor(Theme.getColor(Theme.key_dialogTextGray));
            container.addView(empty, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, 8, 8));
            return;
        }

        for (MygramServers.ServerEntry entry : servers) {
            final String url = entry.url;
            boolean isCurrent = url.equals(currentUrl);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(9), AndroidUtilities.dp(10), AndroidUtilities.dp(9));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(10));
            bg.setColor(Theme.getColor(isCurrent ? Theme.key_dialogButton : Theme.key_dialogBackgroundGray));
            bg.setAlpha(isCurrent ? 36 : 160);
            row.setBackground(bg);

            LinearLayout left = new LinearLayout(ctx);
            left.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(ctx);
            name.setText(entry.name + (isCurrent ? "  ·  " + MygramStrings.pick("当前", "Current") : ""));
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            left.addView(name);
            TextView urlView = new TextView(ctx);
            urlView.setText(url);
            urlView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            urlView.setTextColor(Theme.getColor(Theme.key_dialogTextGray));
            left.addView(urlView);
            MygramServers.AccountInfo info = MygramServers.account(ctx, url);
            TextView acc = new TextView(ctx);
            if (info != null) {
                String t = (info.displayName == null || info.displayName.isEmpty() ? info.username : info.displayName);
                if (info.username != null && !info.username.isEmpty()) t += "  @" + info.username;
                acc.setText(MygramStrings.pick("上次登录：", "Last account: ") + t);
            } else {
                acc.setText(MygramStrings.pick("尚未在此服务器登录", "No account saved yet"));
            }
            acc.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            acc.setTextColor(Theme.getColor(Theme.key_dialogTextGray));
            left.addView(acc);
            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = new LinearLayout(ctx);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setGravity(Gravity.END);
            TextView latency = new TextView(ctx);
            latency.setTag("latency:" + url);
            latency.setText(MygramStrings.pick("检测中…", "Checking…"));
            latency.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            latency.setTextColor(Theme.getColor(Theme.key_dialogTextGray));
            latency.setGravity(Gravity.END);
            right.addView(latency);
            TextView action = new TextView(ctx);
            action.setText(isCurrent ? MygramStrings.pick("当前使用", "In use") : MygramStrings.pick("切换 ›", "Switch ›"));
            action.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            action.setTypeface(Typeface.DEFAULT_BOLD);
            action.setTextColor(Theme.getColor(isCurrent ? Theme.key_dialogTextGray : Theme.key_dialogTextBlue));
            action.setPadding(0, AndroidUtilities.dp(4), 0, 0);
            right.addView(action);
            row.addView(right, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, 0, 0));

            row.setOnClickListener(v -> {
                if (isCurrent) {
                    Toast.makeText(ctx, MygramStrings.pick("已经是当前服务器", "Already using this server"), Toast.LENGTH_SHORT).show();
                } else {
                    confirmSwitch(activity, url);
                }
            });
            row.setOnLongClickListener(v -> {
                if (isCurrent) {
                    Toast.makeText(ctx, MygramStrings.pick("当前服务器不能删除，请先切换到其他服务器", "Switch away before deleting the current server"), Toast.LENGTH_LONG).show();
                } else {
                    confirmDelete(activity, url, container);
                }
                return true;
            });
            container.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 6));
        }
    }

    private static TextView findLatency(LinearLayout container, String url) {
        View v = container.findViewWithTag("latency:" + url);
        return v instanceof TextView ? (TextView) v : null;
    }

    private static void checkAll(Activity activity, LinearLayout container, boolean onlyFailedHint) {
        List<MygramServers.ServerEntry> servers = MygramServers.getAll(activity);
        String current = MygramServers.currentUrl(activity);
        final boolean[] currentFailed = new boolean[]{false};
        for (MygramServers.ServerEntry entry : servers) {
            final String url = entry.url;
            checkOne(activity, container, url, entry.url.equals(current), currentFailed);
        }
    }

    private static void checkOne(Activity activity, LinearLayout container, String url, boolean isCurrent, boolean[] currentFailed) {
        TextView latency = findLatency(container, url);
        if (latency != null) {
            latency.setText(MygramStrings.pick("检测中…", "Checking…"));
            latency.setTextColor(Theme.getColor(Theme.key_dialogTextGray));
        }
        new Thread(() -> {
            int ms = -1;
            int lastCode = 0;
            okhttp3.OkHttpClient probe = tw.nekomimi.privatechat.net.PrivateApiClient.sharedHttp().newBuilder()
                    .connectTimeout(1800, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(1800, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .callTimeout(1800, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build();
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    long start = SystemClock.elapsedRealtime();
                    okhttp3.Request req = new okhttp3.Request.Builder().url(url + "/api/v1/health").build();
                    try (okhttp3.Response resp = probe.newCall(req).execute()) {
                        lastCode = resp.code();
                    }
                    if (lastCode >= 200 && lastCode < 500) {
                        ms = (int) (SystemClock.elapsedRealtime() - start);
                        break;
                    }
                } catch (Throwable ignored) {
                    lastCode = 0;
                }
                try { Thread.sleep(350); } catch (InterruptedException ignored) {}
            }
            final int latencyMs = ms;
            AndroidUtilities.runOnUIThread(() -> {
                TextView tv = findLatency(container, url);
                if (tv != null) {
                    if (latencyMs >= 0) {
                        tv.setText(latencyMs + " ms");
                        tv.setTextColor(Theme.getColor(latencyMs < 300 ? Theme.key_dialogTextBlue : Theme.key_dialogTextGray));
                    } else {
                        tv.setText(MygramStrings.pick("连接失败 · 已试3次", "Unreachable · 3 tries"));
                        tv.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
                    }
                }
                if (isCurrent && latencyMs < 0 && !currentFailed[0]) {
                    currentFailed[0] = true;
                    promptRetryOrSwitch(activity, container, url);
                }
            });
        }, "MygramLatency-" + Math.abs(url.hashCode())).start();
    }

    private static void promptRetryOrSwitch(Activity activity, LinearLayout container, String url) {
        if (activity.isFinishing()) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(MygramStrings.pick("无法连接服务器", "Server unreachable"));
        b.setMessage(MygramStrings.pick(
                "已自动重试 3 次仍无法连接：\n" + url + "\n\n可以再次重试，或在列表中选择其他服务器切换。",
                "Automatic retry failed 3 times for:\n" + url + "\n\nRetry now, or pick another server from the list."));
        b.setPositiveButton(MygramStrings.pick("重试", "Retry"), (d, w) -> {
            container.post(() -> checkAll(activity, container, false));
        });
        b.setNegativeButton(MygramStrings.pick("切换服务器", "Switch server"), (d, w) -> {
            Toast.makeText(activity, MygramStrings.pick("点选列表中的其他服务器进行切换", "Tap another server in the list to switch"), Toast.LENGTH_LONG).show();
        });
        b.show();
    }

    private static void confirmSwitch(Activity activity, String url) {
        String current = MygramServers.currentUrl(activity);
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(MygramStrings.pick("切换服务器", "Switch server"));
        b.setMessage(MygramStrings.pick(
                "从 " + current + "\n切换到 " + url + "\n\n切换后当前登录状态会退出并回到登录页，本地聊天记录会重新同步。",
                "From " + current + "\nTo " + url + "\n\nYou will be logged out and returned to the login screen; local chats will resync."));
        b.setPositiveButton(MygramStrings.pick("切换", "Switch"), (d, w) -> {
            if (MygramServers.select(activity, url)) {
                PrivateSession.INSTANCE.clearAuth(activity);
                try {
                    MessagesController.getInstance(UserConfig.selectedAccount).performLogout(2);
                } catch (Throwable t) {
                    Toast.makeText(activity, MygramStrings.pick("已切换，请重新打开应用并登录", "Switched. Reopen the app and log in."), Toast.LENGTH_LONG).show();
                }
            } else {
                Toast.makeText(activity, MygramStrings.pick("切换失败", "Switch failed"), Toast.LENGTH_SHORT).show();
            }
        });
        b.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
        b.show();
    }

    private static void confirmDelete(Activity activity, String url, LinearLayout container) {
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(MygramStrings.pick("删除服务器", "Delete server"));
        b.setMessage(MygramStrings.pick("确定删除？\n" + url, "Delete?\n" + url));
        b.setPositiveButton(MygramStrings.pick("删除", "Delete"), (d, w) -> {
            if (MygramServers.removeCustom(activity, url)) {
                rebuild(activity, container);
                checkAll(activity, container, false);
            }
        });
        b.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
        b.show();
    }

    private static void showAddDialog(Activity activity) {
        EditTextBoldCursor edit = new EditTextBoldCursor(activity);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        edit.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        edit.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        edit.setHint("https://192.168.3.11:8080");
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        edit.setBackgroundDrawable(Theme.createEditTextDrawable(activity, true));
        edit.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10));
        LinearLayout box = new LinearLayout(activity);
        box.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(8), AndroidUtilities.dp(22), 0);
        box.addView(edit, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(MygramStrings.pick("添加服务器", "Add server"));
        b.setView(box);
        b.setPositiveButton(MygramStrings.pick("添加", "Add"), (d, w) -> {
            String raw = edit.getText() == null ? "" : edit.getText().toString();
            if (MygramServers.addCustom(activity, raw)) {
                Toast.makeText(activity, MygramStrings.pick("已添加，重新打开列表查看", "Added. Reopen the list to check it."), Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(activity, MygramStrings.pick("地址无效或已存在", "Invalid or duplicate URL"), Toast.LENGTH_SHORT).show();
            }
        });
        b.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
        b.show();
    }
}