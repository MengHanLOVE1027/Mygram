package tw.nekomimi.privatechat;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarPopupWindow;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.EditTextBoldCursor;

import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateUser;

/** Standalone server list with edit/delete menus, immediate latency refresh and 5-second polling. */
public class MygramServersFragment extends BaseFragment {
    private static final int MENU_REFRESH = 1;
    private static final int MENU_ADD = 2;
    private static final long POLL_INTERVAL_MS = 5000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout container;
    private ScrollView scrollView;
    private ActionBarPopupWindow popupWindow;
    private boolean resumed;
    private boolean promptedCurrentFailure;
    private int probeGeneration;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!resumed || getParentActivity() == null) return;
            refreshAll(false);
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private static String pick(String zh, String en) {
        return MygramStrings.pick(zh, en);
    }

    private static LinearLayout.LayoutParams lp(int w, int h, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(w, h);
        params.setMargins(AndroidUtilities.dp(left), AndroidUtilities.dp(top), AndroidUtilities.dp(right), AndroidUtilities.dp(bottom));
        return params;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(pick("Mygram 服务器", "Mygram Servers"));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_REFRESH) {
                    refreshAll(true);
                } else if (id == MENU_ADD) {
                    showServerDialog(null);
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem refreshItem = menu.addItem(MENU_REFRESH, R.drawable.mygram_ic_refresh);
        refreshItem.setContentDescription(pick("刷新延迟", "Refresh latency"));
        ActionBarMenuItem addItem = menu.addItem(MENU_ADD, R.drawable.mygram_ic_add);
        addItem.setContentDescription(pick("添加服务器", "Add server"));

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = root;

        scrollView = new ScrollView(context);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(12);
        container.setPadding(pad, pad, pad, pad);
        scrollView.addView(container, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        rebuild();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        if (container != null) {
            rebuild();
            refreshAll(true);
        }
        handler.removeCallbacks(pollTask);
        handler.postDelayed(pollTask, POLL_INTERVAL_MS);
    }

    @Override
    public void onPause() {
        resumed = false;
        handler.removeCallbacks(pollTask);
        dismissPopup();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        resumed = false;
        handler.removeCallbacks(pollTask);
        dismissPopup();
        probeGeneration++;
        super.onFragmentDestroy();
    }

    private void rebuild() {
        if (container == null || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        container.removeAllViews();

        String currentUrl = MygramServers.currentUrl(ctx);
        PrivateUser self = PrivateSession.INSTANCE.user(ctx);
        boolean loggedIn = PrivateSession.INSTANCE.isLoggedIn(ctx);

        TextView currentHeader = new TextView(ctx);
        currentHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        currentHeader.setTypeface(Typeface.DEFAULT_BOLD);
        currentHeader.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        currentHeader.setText(pick("当前账号", "Current account"));
        container.addView(currentHeader, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 2, 4, 4));

        TextView account = new TextView(ctx);
        account.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        account.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        String accText;
        if (loggedIn && self != null) {
            String display = self.getDisplayName() == null ? "" : self.getDisplayName();
            String username = self.getUsername() == null ? "" : self.getUsername();
            accText = (display.isEmpty() ? username : display) + (username.isEmpty() ? "" : "  @" + username);
            accText += "\n" + currentUrl;
        } else {
            accText = pick("未登录", "Not logged in") + (currentUrl.isEmpty() ? "" : "\n" + currentUrl);
        }
        account.setText(accText);
        account.setLineSpacing(AndroidUtilities.dp(2), 1f);
        account.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12));
        account.setBackground(cardBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 12));
        container.addView(account, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 10));

        List<MygramServers.ServerEntry> servers = MygramServers.getAll(ctx);
        TextView listHeader = new TextView(ctx);
        listHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        listHeader.setTypeface(Typeface.DEFAULT_BOLD);
        listHeader.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        listHeader.setText(pick("服务器列表", "Servers"));
        container.addView(listHeader, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 4, 4, 4));

        if (servers.isEmpty()) {
            TextView empty = new TextView(ctx);
            empty.setText(pick("还没有添加服务器，点右上角“+”添加。", "No servers yet. Tap + in the top right to add one."));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(24));
            empty.setBackground(cardBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 12));
            container.addView(empty, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 8));
            return;
        }

        for (MygramServers.ServerEntry entry : servers) {
            final String url = entry.url;
            boolean isCurrent = url.equals(currentUrl);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10));
            row.setBackground(cardBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 12));

            LinearLayout left = new LinearLayout(ctx);
            left.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(ctx);
            name.setText(entry.name + (isCurrent ? "  ·  " + pick("当前", "Current") : ""));
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            left.addView(name);
            TextView urlView = new TextView(ctx);
            urlView.setText(url);
            urlView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            urlView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            left.addView(urlView);
            MygramServers.AccountInfo info = MygramServers.account(ctx, url);
            TextView acc = new TextView(ctx);
            if (info != null) {
                String t = (info.displayName == null || info.displayName.isEmpty() ? info.username : info.displayName);
                if (info.username != null && !info.username.isEmpty()) t += "  @" + info.username;
                acc.setText(pick("上次登录：", "Last account: ") + t);
            } else {
                acc.setText(pick("尚未在此服务器登录", "No account saved yet"));
            }
            acc.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            acc.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            left.addView(acc);
            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = new LinearLayout(ctx);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setGravity(Gravity.END);
            TextView latency = new TextView(ctx);
            latency.setTag("latency:" + url);
            latency.setText(pick("检测中…", "Checking…"));
            latency.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            latency.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            latency.setGravity(Gravity.END);
            right.addView(latency);
            TextView action = new TextView(ctx);
            action.setText(isCurrent ? pick("当前使用", "In use") : pick("切换 ›", "Switch ›"));
            action.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            action.setTypeface(Typeface.DEFAULT_BOLD);
            action.setTextColor(Theme.getColor(isCurrent ? Theme.key_windowBackgroundWhiteGrayText : Theme.key_windowBackgroundWhiteBlueText));
            action.setPadding(0, AndroidUtilities.dp(4), 0, 0);
            right.addView(action);
            row.addView(right, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, 4, 0));

            ImageButton more = new ImageButton(ctx);
            more.setImageResource(R.drawable.mygram_ic_more);
            more.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            more.setBackground(null);
            more.setScaleType(android.widget.ImageView.ScaleType.CENTER);
            more.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(10), AndroidUtilities.dp(10), AndroidUtilities.dp(10));
            more.setContentDescription(pick("服务器操作", "Server actions"));
            more.setOnClickListener(v -> showRowMenu(more, url));
            row.addView(more, new LinearLayout.LayoutParams(AndroidUtilities.dp(42), AndroidUtilities.dp(42)));

            row.setOnClickListener(v -> {
                if (isCurrent) {
                    Toast.makeText(ctx, pick("已经是当前服务器", "Already using this server"), Toast.LENGTH_SHORT).show();
                } else {
                    confirmSwitch(url);
                }
            });
            container.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 8));
        }
    }

    private GradientDrawable cardBackground(int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(AndroidUtilities.dp(radiusDp));
        bg.setColor(color);
        return bg;
    }

    private TextView findLatency(String url) {
        if (container == null) return null;
        View v = container.findViewWithTag("latency:" + url);
        return v instanceof TextView ? (TextView) v : null;
    }

    private void dismissPopup() {
        if (popupWindow != null) {
            try {
                popupWindow.dismiss();
            } catch (Throwable ignore) {}
            popupWindow = null;
        }
    }

    private void showRowMenu(View anchor, String url) {
        if (getParentActivity() == null) return;
        dismissPopup();
        ActionBarPopupWindow.ActionBarPopupWindowLayout popup = new ActionBarPopupWindow.ActionBarPopupWindowLayout(getParentActivity());
        ActionBarMenuItem.addItem(popup, R.drawable.mygram_ic_edit, pick("编辑", "Edit"), false, null)
                .setOnClickListener(v -> {
                    dismissPopup();
                    showServerDialog(url);
                });
        ActionBarMenuItem.addItem(popup, R.drawable.mygram_ic_delete, pick("删除", "Delete"), false, null)
                .setOnClickListener(v -> {
                    dismissPopup();
                    confirmDelete(url);
                });
        popup.setFitItems(true);
        popupWindow = AlertsCreator.createSimplePopup(this, popup, anchor, anchor.getWidth() / 2f, anchor.getHeight() / 2f);
    }

    private void showServerDialog(String oldUrl) {
        if (getParentActivity() == null) return;
        final Context ctx = getParentActivity();
        final boolean editing = oldUrl != null && !oldUrl.isEmpty();
        EditTextBoldCursor edit = new EditTextBoldCursor(ctx);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        edit.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        edit.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        edit.setHint("https://192.168.3.11:8080");
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        edit.setBackgroundDrawable(Theme.createEditTextDrawable(ctx, true));
        edit.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10));
        if (editing) {
            edit.setText(oldUrl);
            edit.setSelection(edit.getText().length());
        }
        LinearLayout box = new LinearLayout(ctx);
        box.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(8), AndroidUtilities.dp(22), 0);
        box.addView(edit, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx);
        builder.setTitle(editing ? pick("编辑服务器", "Edit server") : pick("添加服务器", "Add server"));
        builder.setView(box);
        builder.setPositiveButton(editing ? pick("保存", "Save") : pick("添加", "Add"), null);
        builder.setNegativeButton(pick("取消", "Cancel"), null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String raw = edit.getText() == null ? "" : edit.getText().toString();
            boolean ok = editing ? MygramServers.updateCustom(ctx, oldUrl, raw) : MygramServers.addCustom(ctx, raw);
            if (!ok) {
                Toast.makeText(ctx, pick("地址无效、是官方地址或已存在", "Invalid, official, or duplicate URL"), Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            rebuild();
            refreshAll(true);
        }));
        showDialog(dialog);
    }

    private void confirmDelete(String url) {
        if (getParentActivity() == null) return;
        final Context ctx = getParentActivity();
        if (url.equals(MygramServers.currentUrl(ctx))) {
            Toast.makeText(ctx, pick("当前服务器不能删除，请先切换到其他服务器", "Switch away before deleting the current server"), Toast.LENGTH_LONG).show();
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle(pick("删除服务器", "Delete server"));
        b.setMessage(pick("确定删除？\n" + url, "Delete?\n" + url));
        b.setPositiveButton(pick("删除", "Delete"), (d, w) -> {
            if (MygramServers.removeCustom(ctx, url)) {
                rebuild();
                refreshAll(true);
            }
        });
        b.setNegativeButton(pick("取消", "Cancel"), null);
        showDialog(b.create());
    }

    private void confirmSwitch(String url) {
        if (getParentActivity() == null) return;
        final Context ctx = getParentActivity();
        String current = MygramServers.currentUrl(ctx);
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle(pick("切换服务器", "Switch server"));
        b.setMessage(pick(
                "从 " + current + "\n切换到 " + url + "\n\n切换后当前登录状态会退出并回到登录页，本地聊天记录会重新同步。",
                "From " + current + "\nTo " + url + "\n\nYou will be logged out and returned to the login screen; local chats will resync."));
        b.setPositiveButton(pick("切换", "Switch"), (d, w) -> {
            if (MygramServers.select(ctx, url)) {
                PrivateSession.INSTANCE.clearAuth(ctx);
                try {
                    MessagesController.getInstance(UserConfig.selectedAccount).performLogout(2);
                } catch (Throwable t) {
                    Toast.makeText(ctx, pick("已切换，请重新打开应用并登录", "Switched. Reopen the app and log in."), Toast.LENGTH_LONG).show();
                }
            } else {
                Toast.makeText(ctx, pick("切换失败", "Switch failed"), Toast.LENGTH_SHORT).show();
            }
        });
        b.setNegativeButton(pick("取消", "Cancel"), null);
        showDialog(b.create());
    }

    private void refreshAll(boolean showChecking) {
        if (container == null || getParentActivity() == null) return;
        final Context ctx = getParentActivity();
        final List<MygramServers.ServerEntry> servers = MygramServers.getAll(ctx);
        final String current = MygramServers.currentUrl(ctx);
        final int generation = ++probeGeneration;
        if (showChecking) {
            for (MygramServers.ServerEntry entry : servers) {
                TextView tv = findLatency(entry.url);
                if (tv != null) {
                    tv.setText(pick("检测中…", "Checking…"));
                    tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                }
            }
        }
        for (MygramServers.ServerEntry entry : servers) {
            probeOne(ctx, entry.url, entry.url.equals(current), generation);
        }
    }

    private void probeOne(Context ctx, final String url, final boolean isCurrent, final int generation) {
        new Thread(() -> {
            int ms = -1;
            OkHttpClient probe = PrivateApiClient.sharedHttp().newBuilder()
                    .connectTimeout(1800, TimeUnit.MILLISECONDS)
                    .readTimeout(1800, TimeUnit.MILLISECONDS)
                    .callTimeout(1800, TimeUnit.MILLISECONDS)
                    .build();
            try {
                long start = SystemClock.elapsedRealtime();
                Request req = new Request.Builder().url(url + "/api/v1/health").build();
                try (Response resp = probe.newCall(req).execute()) {
                    if (resp.code() >= 200 && resp.code() < 500) {
                        ms = (int) (SystemClock.elapsedRealtime() - start);
                    }
                }
            } catch (Throwable ignored) {
                ms = -1;
            }
            final int latencyMs = ms;
            AndroidUtilities.runOnUIThread(() -> {
                if (generation != probeGeneration) return;
                TextView tv = findLatency(url);
                if (tv != null) {
                    if (latencyMs >= 0) {
                        tv.setText(latencyMs + " ms");
                        int colorKey = latencyMs < 300
                                ? Theme.key_windowBackgroundWhiteGreenText
                                : latencyMs <= 800
                                ? Theme.key_avatar_backgroundOrange
                                : Theme.key_text_RedRegular;
                        tv.setTextColor(Theme.getColor(colorKey));
                    } else {
                        tv.setText(pick("连接失败", "Unreachable"));
                        tv.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
                    }
                }
                if (isCurrent) {
                    if (latencyMs >= 0) {
                        promptedCurrentFailure = false;
                    } else if (!promptedCurrentFailure) {
                        promptedCurrentFailure = true;
                        promptRetryOrSwitch(url);
                    }
                }
            });
        }, "MygramLatency-" + Math.abs(url.hashCode())).start();
    }

    private void promptRetryOrSwitch(String url) {
        if (getParentActivity() == null || getParentActivity().isFinishing()) return;
        Context ctx = getParentActivity();
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle(pick("无法连接服务器", "Server unreachable"));
        b.setMessage(pick(
                "无法连接：\n" + url + "\n\n可以重试，或在列表中选择其他服务器切换。",
                "Cannot connect to:\n" + url + "\n\nRetry now, or pick another server from the list."));
        b.setPositiveButton(pick("重试", "Retry"), (d, w) -> refreshAll(true));
        b.setNegativeButton(pick("切换服务器", "Switch server"), (d, w) ->
                Toast.makeText(ctx, pick("点选列表中的其他服务器进行切换", "Tap another server in the list to switch"), Toast.LENGTH_LONG).show());
        showDialog(b.create());
    }
}