package tw.nekomimi.privatechat;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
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
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.CountrySelectActivity;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Locale;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateApiException;
import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * Phone editor with the built-in country/calling-code picker on the left and the national number
 * on the right. The stored value is always the full international number without formatting.
 */
public class MygramPhoneEditFragment extends BaseFragment {
    private TextView codeView;
    private TextView countryView;
    private EditTextBoldCursor numberField;
    private TextView saveButton;
    private TextView errorView;
    private ArrayList<CountrySelectActivity.Country> countries;
    private CountrySelectActivity.Country country;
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
        actionBar.setTitle(pick("修改手机号", "Change phone number"));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        loadCountries();
        String existing = readStoredPhone();
        country = resolveInitialCountry(existing);
        String national = nationalPart(existing);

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
        title.setText(pick("选择地区并填写手机号", "Choose a region and enter your number"));
        box.addView(title, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 2, 4, 6));

        TextView description = new TextView(context);
        description.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        description.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        description.setLineSpacing(AndroidUtilities.dp(3), 1f);
        description.setText(pick(
                "左侧选择国家或地区代码，右侧填写手机号码，无需再输入国际区号。\n手机号可用于登录；清空号码后将不能再用手机号登录。",
                "Pick the country or region code on the left, then enter your number on the right without the international prefix.\nYour phone can be used to sign in; clearing it removes that sign-in option."));
        box.addView(description, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 0, 4, 14));

        TextView sectionLabel = new TextView(context);
        sectionLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sectionLabel.setTypeface(Typeface.DEFAULT_BOLD);
        sectionLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        sectionLabel.setText(pick("手机号码", "Phone number"));
        box.addView(sectionLabel, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 0, 4, 5));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundedBackground(Theme.getColor(Theme.key_windowBackgroundWhite), 12));
        row.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(8), AndroidUtilities.dp(14), AndroidUtilities.dp(8));
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

        LinearLayout codeBox = new LinearLayout(context);
        codeBox.setOrientation(LinearLayout.VERTICAL);
        codeBox.setGravity(Gravity.CENTER_VERTICAL);
        codeBox.setClickable(true);
        codeBox.setFocusable(true);
        codeBox.setPadding(0, AndroidUtilities.dp(3), AndroidUtilities.dp(6), AndroidUtilities.dp(3));
        codeBox.setOnClickListener(v -> openCountryPicker());

        codeView = new TextView(context);
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        codeView.setTypeface(Typeface.DEFAULT_BOLD);
        codeView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
        codeBox.addView(codeView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        countryView = new TextView(context);
        countryView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
        countryView.setSingleLine(true);
        countryView.setEllipsize(TextUtils.TruncateAt.END);
        countryView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        codeBox.addView(countryView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(codeBox, new LinearLayout.LayoutParams(AndroidUtilities.dp(108), ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(AndroidUtilities.dp(1), AndroidUtilities.dp(34));
        dividerParams.setMargins(AndroidUtilities.dp(10), 0, AndroidUtilities.dp(12), 0);
        row.addView(divider, dividerParams);

        numberField = new EditTextBoldCursor(context);
        numberField.setHint(pick("手机号码", "Phone number"));
        numberField.setText(national);
        numberField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        numberField.setSingleLine(true);
        numberField.setInputType(InputType.TYPE_CLASS_PHONE);
        numberField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        numberField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        numberField.setBackground(null);
        numberField.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8));
        numberField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        numberField.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        numberField.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated));
        numberField.setCursorSize(AndroidUtilities.dp(20));
        numberField.setCursorWidth(1.5f);
        numberField.setTypeface(Typeface.DEFAULT);
        numberField.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                savePhone();
                return true;
            }
            return false;
        });
        row.addView(numberField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        box.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 8));
        updateCountryUi();

        errorView = new TextView(context);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setVisibility(View.GONE);
        errorView.setPadding(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4), AndroidUtilities.dp(10));
        box.addView(errorView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        saveButton = new TextView(context);
        saveButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        saveButton.setTypeface(Typeface.DEFAULT_BOLD);
        saveButton.setTextColor(Color.WHITE);
        saveButton.setGravity(Gravity.CENTER);
        saveButton.setClickable(true);
        saveButton.setFocusable(true);
        saveButton.setBackground(roundedBackground(Theme.getColor(Theme.key_featuredStickers_addButton), 12));
        saveButton.setText(pick("保存", "Save"));
        saveButton.setOnClickListener(v -> savePhone());
        box.addView(saveButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48), 0, 4, 0, 0));

        return root;
    }

    private void loadCountries() {
        if (countries != null) return;
        countries = new ArrayList<>();
        try {
            InputStream stream = ApplicationLoader.applicationContext.getResources().getAssets().open("countries.txt");
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] args = line.split(";");
                if (args.length < 3 || args[0].isEmpty() || args[2].isEmpty()) continue;
                CountrySelectActivity.Country c = new CountrySelectActivity.Country();
                c.code = args[0];
                c.shortname = args[1];
                c.name = args[2];
                c.defaultName = args[2];
                if ("FT".equals(c.shortname)) continue;
                countries.add(c);
            }
            reader.close();
            stream.close();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private String readStoredPhone() {
        try {
            Context app = ApplicationLoader.applicationContext;
            PrivateUser u = app == null ? null : PrivateSession.INSTANCE.user(app);
            if (u != null && u.getPhone() != null) return u.getPhone();
            TLRPC.User cur = getUserConfig().getCurrentUser();
            if (cur != null && cur.phone != null) return cur.phone;
        } catch (Throwable ignore) {
        }
        return "";
    }

    private CountrySelectActivity.Country preferredCountry() {
        if (countries == null || countries.isEmpty()) return null;
        String[] wanted = {Locale.getDefault().getCountry(), "CN", "US"};
        for (String iso : wanted) {
            if (iso == null || iso.isEmpty()) continue;
            for (CountrySelectActivity.Country c : countries) {
                if (iso.equalsIgnoreCase(c.shortname)) return c;
            }
        }
        return countries.get(0);
    }

    private CountrySelectActivity.Country resolveInitialCountry(String storedPhone) {
        String digits = storedPhone == null ? "" : storedPhone.replaceAll("[^0-9]", "");
        CountrySelectActivity.Country best = null;
        String preferredIso = Locale.getDefault().getCountry();
        if (!digits.isEmpty() && countries != null) {
            for (CountrySelectActivity.Country c : countries) {
                if (c.code == null || c.code.isEmpty() || !digits.startsWith(c.code)) continue;
                if (best == null || c.code.length() > best.code.length()
                        || (c.code.length() == best.code.length() && preferredIso != null
                        && preferredIso.equalsIgnoreCase(c.shortname) && !preferredIso.equalsIgnoreCase(best.shortname))) {
                    best = c;
                }
            }
        }
        return best != null ? best : preferredCountry();
    }

    private String nationalPart(String storedPhone) {
        String digits = storedPhone == null ? "" : storedPhone.replaceAll("[^0-9]", "");
        if (country != null && country.code != null && !country.code.isEmpty() && digits.startsWith(country.code)) {
            return digits.substring(country.code.length());
        }
        return digits;
    }

    private void updateCountryUi() {
        if (codeView == null || countryView == null) return;
        if (country == null) {
            codeView.setText(pick("+ 地区", "+ Region"));
            countryView.setText(pick("点击选择", "Tap to choose"));
        } else {
            codeView.setText("+" + country.code + "  ▾");
            countryView.setText(country.name == null ? country.shortname : country.name);
        }
    }

    private void openCountryPicker() {
        CountrySelectActivity picker = new CountrySelectActivity(true);
        picker.setCountrySelectActivityDelegate(new CountrySelectActivity.CountrySelectActivityDelegate() {
            @Override
            public void didSelectCountry(CountrySelectActivity.Country selected) {
                if (selected == null) return;
                country = selected;
                updateCountryUi();
                if (numberField != null) {
                    numberField.requestFocus();
                    numberField.setSelection(numberField.length());
                }
            }
        });
        presentFragment(picker);
    }

    private void showError(String message) {
        if (errorView == null) return;
        errorView.setText(message);
        errorView.setVisibility(View.VISIBLE);
    }

    private void setBusy(boolean value) {
        busy = value;
        if (saveButton != null) {
            saveButton.setEnabled(!value);
            saveButton.setAlpha(value ? 0.6f : 1f);
            saveButton.setText(value ? pick("正在保存…", "Saving…") : pick("保存", "Save"));
        }
        if (numberField != null) numberField.setEnabled(!value);
    }

    private void savePhone() {
        if (busy) return;
        if (errorView != null) errorView.setVisibility(View.GONE);
        if (country == null || country.code == null || country.code.isEmpty()) {
            showError(pick("请先选择国家或地区代码", "Choose a country or region code first"));
            return;
        }
        String national = numberField == null ? "" : numberField.getText().toString().replaceAll("[^0-9]", "");
        if (national.isEmpty()) {
            if (readStoredPhone().replaceAll("[^0-9]", "").isEmpty()) {
                showError(pick("请输入手机号码", "Enter your phone number"));
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
            builder.setTitle(pick("清空手机号？", "Clear phone number?"));
            builder.setMessage(pick("清空后，手机号将不能再用于登录。", "After clearing it, your phone number can no longer be used to sign in."));
            builder.setPositiveButton(pick("清空", "Clear"), (dialog, which) -> updatePhone(""));
            builder.setNegativeButton(MygramStrings.pick("取消", "Cancel"), null);
            showDialog(builder.create());
            return;
        }
        String full = country.code + national;
        if (full.length() < 5 || full.length() > 20) {
            showError(pick("请输入有效的手机号码", "Enter a valid phone number"));
            return;
        }
        updatePhone(full);
    }

    private void updatePhone(String fullPhone) {
        final Context app = ApplicationLoader.applicationContext;
        if (app == null) {
            showError(pick("保存失败，请稍后重试", "Couldn't save. Please try again"));
            return;
        }
        final String base = PrivateSession.INSTANCE.baseUrl(app);
        final String requestToken = PrivateSession.INSTANCE.token(app);
        if (base == null || base.isEmpty() || requestToken == null || requestToken.isEmpty()) {
            showError(pick("请先登录后再修改手机号", "Please sign in before changing your phone number"));
            return;
        }
        final int account = currentAccount;
        setBusy(true);
        Utilities.globalQueue.postRunnable(() -> {
            try {
                PrivateApiClient client = new PrivateApiClient(base, requestToken);
                PrivateUser updated = client.updatePhone(fullPhone);
                if (!base.equals(PrivateSession.INSTANCE.baseUrl(app))
                        || !requestToken.equals(PrivateSession.INSTANCE.token(app))) {
                    AndroidUtilities.runOnUIThread(() -> setBusy(false));
                    return;
                }
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (getParentActivity() == null) return;
                    MygramRequestRouter.applySelfUser(account, updated);
                    Toast.makeText(getParentActivity(), pick("已保存", "Saved"), Toast.LENGTH_SHORT).show();
                    finishFragment();
                });
            } catch (Throwable t) {
                if (t instanceof PrivateApiException && ((PrivateApiException) t).getStatus() == 401) {
                    MygramRequestRouter.expireSessionIfTokenMatches(account, requestToken);
                }
                final String message = friendlyError(t);
                AndroidUtilities.runOnUIThread(() -> {
                    setBusy(false);
                    if (getParentActivity() != null) showError(message);
                });
            }
        });
    }

    private static String friendlyError(Throwable t) {
        String raw = t == null ? null : t.getMessage();
        String lower = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (lower.contains("phone already registered") || lower.contains("already registered")) {
            return pick("该手机号已被其他账号使用", "This phone number is already used by another account");
        }
        if (lower.contains("invalid phone number")) {
            return pick("请输入有效的手机号码", "Enter a valid phone number");
        }
        if (t instanceof PrivateApiException) {
            PrivateApiException exception = (PrivateApiException) t;
            if (exception.getStatus() == 401) return pick("登录已失效，请重新登录", "Your session has expired. Please sign in again");
            if (exception.getStatus() == 429) return pick("操作过于频繁，请稍后再试", "Too many attempts. Please try again later");
            if (exception.getStatus() >= 500) return pick("服务器暂时不可用，请稍后再试", "The server is temporarily unavailable. Please try again later");
        }
        if (raw == null || raw.trim().isEmpty()) {
            return pick("保存失败，请稍后重试", "Couldn't save. Please try again");
        }
        return raw;
    }
}
