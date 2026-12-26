package tw.nekomimi.privatechat;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.QrShare.QrShareActivity;

import tw.nekomimi.nekogram.QrView;

/** Working personal QR sheet for self-hosted Mygram (the stock one depends on Telegram-only APIs). */
public final class MygramQrShare {
    private MygramQrShare() {}

    public static void open(ProfileActivity activity, Bundle args) {
        if (activity == null) return;
        final Activity context = activity.getParentActivity();
        if (context == null) return;
        if (!PrivateSession.isPrivateMode(context)) {
            activity.presentFragment(new QrShareActivity(args));
            return;
        }
        final int account = UserConfig.selectedAccount;
        final long selfId = UserConfig.getInstance(account).getClientUserId();
        long userId = args != null ? args.getLong("user_id") : 0;
        if (userId == 0) userId = selfId;
        TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
        if (user == null && userId == selfId) user = UserConfig.getInstance(account).getCurrentUser();
        String username = user != null ? UserObject.getPublicUsername(user) : null;
        String display = user != null ? UserObject.getUserName(user) : "";
        String base = PrivateSession.INSTANCE.baseUrl(context);
        if (base == null || base.isEmpty()) base = MygramServers.currentUrl(context);
        if (base == null) base = "";
        base = base.replaceAll("/+$", "");
        final String link = (username != null && !username.isEmpty()) ? base + "/u/" + username : base + "/u/id" + userId;

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, pad, pad, pad);

        QrView qr = new QrView(context);
        qr.setData(link);
        box.addView(qr, new LinearLayout.LayoutParams(AndroidUtilities.dp(230), AndroidUtilities.dp(230)));

        TextView name = new TextView(context);
        name.setText(display == null || display.isEmpty() ? (username == null ? "" : "@" + username) : display);
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, AndroidUtilities.dp(10), 0, 0);
        box.addView(name);

        if (username != null && !username.isEmpty()) {
            TextView handle = new TextView(context);
            handle.setText("@" + username);
            handle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            handle.setTextColor(Theme.getColor(Theme.key_dialogTextBlue2));
            handle.setGravity(Gravity.CENTER);
            box.addView(handle);
        }

        TextView url = new TextView(context);
        url.setText(link);
        url.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        url.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
        url.setGravity(Gravity.CENTER);
        url.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(10));
        box.addView(url);

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        TextView copy = actionButton(context, MygramStrings.pick("复制链接", "Copy link"));
        copy.setOnClickListener(v -> {
            AndroidUtilities.addToClipboard(link);
            Toast.makeText(context, MygramStrings.pick("已复制链接", "Link copied"), Toast.LENGTH_SHORT).show();
        });
        actions.addView(copy);
        TextView share = actionButton(context, MygramStrings.pick("分享", "Share"));
        share.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, link);
                context.startActivity(Intent.createChooser(i, MygramStrings.pick("分享个人二维码", "Share QR")));
            } catch (Throwable t) {
                AndroidUtilities.addToClipboard(link);
                Toast.makeText(context, MygramStrings.pick("已复制链接", "Link copied"), Toast.LENGTH_SHORT).show();
            }
        });
        actions.addView(share);
        box.addView(actions);

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(MygramStrings.pick("个人二维码", "Personal QR"));
        builder.setView(box);
        builder.setNegativeButton(MygramStrings.pick("关闭", "Close"), null);
        builder.create().show();
    }

    private static TextView actionButton(Context context, String label) {
        TextView view = new TextView(context);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(Theme.getColor(Theme.key_dialogTextBlue2));
        view.setGravity(Gravity.CENTER);
        int h = AndroidUtilities.dp(8), w = AndroidUtilities.dp(16);
        view.setPadding(w, h, w, h);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4), 0);
        view.setLayoutParams(lp);
        return view;
    }
}