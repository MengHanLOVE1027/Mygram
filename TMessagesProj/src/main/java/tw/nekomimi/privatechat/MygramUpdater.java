package tw.nekomimi.privatechat;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.method.LinkMovementMethod;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.MarkwonConfiguration;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.html.HtmlPlugin;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** GitHub Releases updater: checks MengHanLOVE1027/Mygram, downloads over system TLS, verifies SHA-256 and installs. */
public final class MygramUpdater {
    private static final String REPO = "MengHanLOVE1027/Mygram";
    private static final String RELEASES_API = "https://api.github.com/repos/" + REPO + "/releases?per_page=30";
    private static final String PREFS = "mygram_updater";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_LAST_SUCCESS = "last_success";
    private static final String KEY_LAST_NOTIFIED = "last_notified_version";
    private static final long CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final Pattern TASK_LIST = Pattern.compile("(?m)^(\\s*[-*+]\\s+)\\[([ xX])\\]\\s+");
    private static final Pattern SUMMARY_TAG = Pattern.compile("(?is)<summary>(.*?)</summary>");
    private static InstallPermissionWatcher sPermissionWatcher;
    private static volatile boolean sAutoChecking;

    private static final OkHttpClient GITHUB_HTTP = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build();

    private MygramUpdater() {}

    private static String pick(String zh, String en) {
        return MygramStrings.pick(zh, en);
    }

    private static final class UpdateInfo {
        boolean newer;
        long versionCode;
        String versionName = "";
        String changelog = "";
        boolean mandatory;
        long size;
        String sha256 = "";
        String url = "";
        String assetName = "";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static long currentVersionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
            return info.versionCode;
        } catch (Throwable t) {
            return BuildConfig.BUILD_VERSION * 10L;
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static long optLong(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? 0L : e.getAsLong();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static boolean optBoolean(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e != null && !e.isJsonNull() && e.getAsBoolean();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String optString(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? "" : e.getAsString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String versionLabel(String name) {
        String s = name == null ? "" : name.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("v") || s.startsWith("V")) return s;
        return "v" + s;
    }

    private static boolean isAllowedGitHubHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.US);
        return host.equals("github.com")
                || host.equals("api.github.com")
                || host.equals("githubusercontent.com")
                || host.endsWith(".githubusercontent.com");
    }

    private static void validateGitHubUrl(String url) throws IOException {
        try {
            URI uri = new URI(url);
            if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("https")) {
                throw new IOException("GitHub 地址必须使用 HTTPS");
            }
            if (uri.getUserInfo() != null) throw new IOException("GitHub 地址格式无效");
            int port = uri.getPort();
            if (port != -1 && port != 443) throw new IOException("GitHub 地址端口无效");
            if (!isAllowedGitHubHost(uri.getHost())) throw new IOException("更新地址不是 GitHub 官方域名");
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("GitHub 地址无效");
        }
    }

    /** Opens a GitHub URL, validating every redirect hop and refusing non-GitHub hosts. */
    private static Response openGitHubGet(String url) throws Exception {
        String current = url;
        for (int attempt = 0; attempt < 6; attempt++) {
            validateGitHubUrl(current);
            Request request = new Request.Builder()
                    .url(current)
                    .header("User-Agent", "Mygram-Updater/" + versionLabel(BuildConfig.BUILD_VERSION_STRING))
                    .header("Accept", "application/vnd.github+json, application/octet-stream")
                    .get()
                    .build();
            Response response = GITHUB_HTTP.newCall(request).execute();
            int code = response.code();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = response.header("Location");
                response.close();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("GitHub 重定向缺少地址");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return response;
        }
        throw new IOException("GitHub 重定向次数过多");
    }

    private static String fetchGitHubText(String url, int maxChars) throws Exception {
        try (Response response = openGitHubGet(url)) {
            if (!response.isSuccessful()) {
                String msg = response.code() == 403 ? "GitHub API 请求受限（HTTP 403）" : "GitHub 返回 HTTP " + response.code();
                throw new IOException(msg);
            }
            if (response.body() == null) throw new IOException("GitHub 返回空响应");
            String text = response.body().string();
            if (text.length() > maxChars) throw new IOException("GitHub 响应过大");
            return text;
        }
    }

    private static JsonObject fetchUpdateMetadata(JsonObject release, JsonArray assets) {
        JsonObject metaAsset = null;
        for (JsonElement el : assets) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject asset = el.getAsJsonObject();
            if ("update.json".equalsIgnoreCase(optString(asset, "name"))) {
                metaAsset = asset;
                break;
            }
        }
        if (metaAsset == null) return null;
        String url = optString(metaAsset, "browser_download_url");
        if (url.isEmpty()) return null;
        try {
            String raw = fetchGitHubText(url, 512 * 1024);
            JsonElement parsed = JsonParser.parseString(raw);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Throwable t) {
            FileLog.d("MygramUpdater metadata fetch failed: " + t.getMessage());
            return null;
        }
    }

    private static JsonObject findAsset(JsonArray assets, String name) {
        if (name == null || name.isEmpty()) return null;
        for (JsonElement el : assets) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject asset = el.getAsJsonObject();
            if (name.equals(optString(asset, "name"))) return asset;
        }
        return null;
    }

    private static JsonObject selectApkAsset(JsonArray assets) {
        ArrayList<JsonObject> apks = new ArrayList<>();
        for (JsonElement el : assets) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject asset = el.getAsJsonObject();
            String name = optString(asset, "name").toLowerCase(Locale.US);
            if (name.endsWith(".apk")) apks.add(asset);
        }
        if (apks.isEmpty()) return null;
        String[] abis;
        try {
            abis = Build.SUPPORTED_ABIS;
        } catch (Throwable t) {
            abis = new String[]{"arm64-v8a"};
        }
        if (abis != null) {
            for (String abi : abis) {
                if (abi == null || abi.isEmpty()) continue;
                String needle = abi.toLowerCase(Locale.US);
                for (JsonObject asset : apks) {
                    if (optString(asset, "name").toLowerCase(Locale.US).contains(needle)) return asset;
                }
            }
        }
        for (JsonObject asset : apks) {
            if (optString(asset, "name").toLowerCase(Locale.US).contains("universal")) return asset;
        }
        return apks.get(0);
    }

    private static boolean isNewer(UpdateInfo info, long currentCode, String currentName) {
        if (info == null || info.url.isEmpty() || info.versionName.isEmpty()) return false;
        if (info.versionCode > 0) return info.versionCode > currentCode;
        return compareVersionLabels(info.versionName, currentName) > 0;
    }

    private static int compareCandidate(UpdateInfo a, UpdateInfo b) {
        if (a.versionCode > 0 && b.versionCode > 0) return Long.compare(a.versionCode, b.versionCode);
        return compareVersionLabels(a.versionName, b.versionName);
    }

    private static int compareVersionLabels(String a, String b) {
        int[] pa = parseVersionLabel(a);
        int[] pb = parseVersionLabel(b);
        for (int i = 0; i < 4; i++) {
            if (pa[i] != pb[i]) return Integer.compare(pa[i], pb[i]);
        }
        return 0;
    }

    /** Returns [baseMajor, baseMinor, basePatch, suffixRankAndSequencePacked] for v13.4.6-beta.10 tags. */
    private static int[] parseVersionLabel(String label) {
        int[] out = new int[]{0, 0, 0, 0};
        String s = label == null ? "" : label.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        if (s.isEmpty()) return out;
        String base = s;
        String suffix = "";
        int dash = s.indexOf('-');
        if (dash >= 0) {
            base = s.substring(0, dash);
            suffix = s.substring(dash + 1);
        }
        String[] parts = base.split("\\.");
        for (int i = 0; i < parts.length && i < 3; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (Throwable ignore) {}
        }
        int rank = 0;
        if (suffix.startsWith("beta")) rank = 1;
        else if (suffix.startsWith("release")) rank = 2;
        else if (!suffix.isEmpty()) rank = 1;
        int seq = 0;
        int dot = suffix.lastIndexOf('.');
        String seqText = dot >= 0 ? suffix.substring(dot + 1) : "";
        try {
            seq = Integer.parseInt(seqText);
        } catch (Throwable ignore) {}
        // Keep rank and sequence comparable; suffix sequence fits safely in 16 bits.
        out[3] = rank * 100000 + Math.max(0, seq);
        return out;
    }

    private static UpdateInfo parseRelease(JsonObject release) {
        try {
            if (optBoolean(release, "draft")) return null;
            String tag = optString(release, "tag_name");
            if (tag.isEmpty()) return null;
            JsonElement assetsEl = release.get("assets");
            if (assetsEl == null || !assetsEl.isJsonArray()) return null;
            JsonArray assets = assetsEl.getAsJsonArray();
            JsonObject meta = fetchUpdateMetadata(release, assets);

            UpdateInfo info = new UpdateInfo();
            info.versionName = versionLabel(tag);
            info.changelog = optString(release, "body");
            JsonObject apkAsset = null;
            if (meta != null) {
                info.versionCode = optLong(meta, "versionCode");
                String metaName = optString(meta, "versionName");
                if (!metaName.isEmpty()) info.versionName = versionLabel(metaName);
                String metaLog = optString(meta, "changelog");
                if (!metaLog.isEmpty()) info.changelog = metaLog;
                info.sha256 = optString(meta, "sha256");
                info.mandatory = optBoolean(meta, "mandatory");
                long metaSize = optLong(meta, "size");
                if (metaSize > 0) info.size = metaSize;
                String apkName = optString(meta, "apk");
                if (apkName.isEmpty()) apkName = optString(meta, "apkName");
                if (apkName.isEmpty()) apkName = optString(meta, "fileName");
                apkAsset = findAsset(assets, apkName);
            }
            if (apkAsset == null) apkAsset = selectApkAsset(assets);
            if (apkAsset == null) return null;
            info.assetName = optString(apkAsset, "name");
            info.url = optString(apkAsset, "browser_download_url");
            if (info.url.isEmpty()) info.url = optString(apkAsset, "url");
            long assetSize = optLong(apkAsset, "size");
            if (info.size <= 0 && assetSize > 0) info.size = assetSize;
            if (info.url.isEmpty() || info.assetName.isEmpty()) return null;
            validateGitHubUrl(info.url);
            if (info.versionName.isEmpty()) return null;
            return info;
        } catch (Throwable t) {
            FileLog.d("MygramUpdater parse release failed: " + t.getMessage());
            return null;
        }
    }

    private static UpdateInfo fetchUpdate(Context context) throws Exception {
        long currentCode = currentVersionCode(context);
        String currentName = BuildConfig.BUILD_VERSION_STRING;
        String raw = fetchGitHubText(RELEASES_API, 1024 * 1024);
        JsonElement parsed = JsonParser.parseString(raw);
        if (parsed == null || !parsed.isJsonArray()) {
            throw new IOException("GitHub Releases 返回格式异常");
        }
        JsonArray releases = parsed.getAsJsonArray();
        UpdateInfo best = new UpdateInfo();
        boolean found = false;
        for (JsonElement el : releases) {
            if (el == null || !el.isJsonObject()) continue;
            UpdateInfo candidate = parseRelease(el.getAsJsonObject());
            if (!isNewer(candidate, currentCode, currentName)) continue;
            if (!found || compareCandidate(candidate, best) > 0) {
                best = candidate;
                found = true;
            }
        }
        best.newer = found;
        return best;
    }

    /** Manual check from Settings. */
    public static void check(Activity activity, boolean manual) {
        check(activity, manual, null);
    }

    /**
     * Checks GitHub Releases for a newer version.
     *
     * @param onDone run on the UI thread when the check finishes, whether or not a newer version was found.
     */
    public static void check(Activity activity, boolean manual, Runnable onDone) {
        if (activity == null) {
            if (onDone != null) onDone.run();
            return;
        }
        new Thread(() -> {
            try {
                UpdateInfo info = fetchUpdate(activity);
                markCheckSucceeded(activity.getApplicationContext());
                activity.runOnUiThread(() -> {
                    if (isDead(activity)) return;
                    if (!info.newer || info.url.isEmpty()) {
                        if (manual) {
                            showMessage(activity, pick("已是最新版本", "Up to date"),
                                    pick("当前版本 " + versionLabel(BuildConfig.BUILD_VERSION_STRING) + " 已是最新。",
                                            "Current version " + versionLabel(BuildConfig.BUILD_VERSION_STRING) + " is up to date."));
                        }
                        return;
                    }
                    showUpdateDialog(activity, info);
                });
            } catch (Throwable t) {
                FileLog.e("MygramUpdater check failed: " + t);
                if (manual) {
                    activity.runOnUiThread(() -> {
                        if (!isDead(activity)) showMessage(activity, pick("检查更新失败", "Update check failed"),
                                pick("无法连接 GitHub Releases：", "Cannot reach GitHub Releases: ") + String.valueOf(t.getMessage()));
                    });
                }
            } finally {
                if (onDone != null) {
                    activity.runOnUiThread(onDone);
                }
            }
        }, "MygramUpdateCheck").start();
    }

    private static void markCheckSucceeded(Context context) {
        prefs(context.getApplicationContext()).edit().putLong(KEY_LAST_SUCCESS, System.currentTimeMillis()).apply();
    }

    /** Time of the last successful GitHub Releases check, or 0. */
    public static long lastCheckTime(Context context) {
        return prefs(context.getApplicationContext()).getLong(KEY_LAST_SUCCESS, 0L);
    }

    /** Formats the last successful check for the settings subtitles. */
    public static String formatLastCheck(Context context) {
        long date = lastCheckTime(context);
        long installedAt;
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            installedAt = pInfo.lastUpdateTime;
        } catch (Exception e) {
            installedAt = 0;
        }
        if (date <= installedAt) {
            return LocaleController.formatString(R.string.LastUpdateNever);
        }
        try {
            Calendar rightNow = Calendar.getInstance();
            int day = rightNow.get(Calendar.DAY_OF_YEAR);
            int year = rightNow.get(Calendar.YEAR);
            rightNow.setTimeInMillis(date);
            int dateDay = rightNow.get(Calendar.DAY_OF_YEAR);
            int dateYear = rightNow.get(Calendar.YEAR);
            if (dateDay == day && year == dateYear) {
                if (Math.abs(System.currentTimeMillis() - date) < 60000L) {
                    return LocaleController.formatString(R.string.LastUpdateRecently);
                }
                return LocaleController.formatString(R.string.LastUpdateFormatted, LocaleController.formatString(R.string.TodayAtFormatted,
                        LocaleController.getInstance().getFormatterDay().format(new Date(date))));
            } else if (dateDay + 1 == day && year == dateYear) {
                return LocaleController.formatString(R.string.LastUpdateFormatted, LocaleController.formatString(R.string.YesterdayAtFormatted,
                        LocaleController.getInstance().getFormatterDay().format(new Date(date))));
            } else if (Math.abs(System.currentTimeMillis() - date) < 31536000000L) {
                String format = LocaleController.formatString(R.string.formatDateAtTime,
                        LocaleController.getInstance().getFormatterDayMonth().format(new Date(date)),
                        LocaleController.getInstance().getFormatterDay().format(new Date(date)));
                return LocaleController.formatString(R.string.LastUpdateDateFormatted, format);
            } else {
                String format = LocaleController.formatString(R.string.formatDateAtTime,
                        LocaleController.getInstance().getFormatterYear().format(new Date(date)),
                        LocaleController.getInstance().getFormatterDay().format(new Date(date)));
                return LocaleController.formatString(R.string.LastUpdateDateFormatted, format);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return "LOC_ERR";
    }

    /** Startup check from the main UI: throttled, and auto-prompts at most once per installed version. */
    public static void autoCheck(Activity activity) {
        if (activity == null || isDead(activity)) return;
        final Context app = activity.getApplicationContext();
        if (!PrivateSession.INSTANCE.isLoggedIn(app)) return;
        SharedPreferences sp = prefs(app);
        long now = System.currentTimeMillis();
        if (now - sp.getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return;
        if (sAutoChecking) return;
        sAutoChecking = true;
        sp.edit().putLong(KEY_LAST_CHECK, now).apply();
        new Thread(() -> {
            try {
                UpdateInfo info = fetchUpdate(app);
                markCheckSucceeded(app);
                if (!info.newer || info.url.isEmpty()) {
                    sAutoChecking = false;
                    return;
                }
                String key = info.versionName + "|" + info.versionCode;
                if (key.equals(sp.getString(KEY_LAST_NOTIFIED, ""))) {
                    sAutoChecking = false;
                    return;
                }
                activity.runOnUiThread(() -> {
                    sAutoChecking = false;
                    if (isDead(activity)) return;
                    SharedPreferences currentPrefs = prefs(app);
                    if (key.equals(currentPrefs.getString(KEY_LAST_NOTIFIED, ""))) return;
                    currentPrefs.edit().putString(KEY_LAST_NOTIFIED, key).apply();
                    showUpdateDialog(activity, info);
                });
            } catch (Throwable t) {
                sAutoChecking = false;
                FileLog.d("MygramUpdater autoCheck: " + t.getMessage());
            }
        }, "MygramUpdateAuto").start();
    }

    private static void showMessage(Activity activity, String title, String message) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setPositiveButton(pick("知道了", "OK"), null);
        AlertDialog dialog = builder.create();
        dialog.show();
    }

    private static void showUpdateDialog(Activity activity, UpdateInfo info) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(pick("发现新版本 " + versionLabel(info.versionName), "New version " + versionLabel(info.versionName)));
        StringBuilder meta = new StringBuilder();
        if (info.size > 0) {
            meta.append(pick("安装包大小：", "Package size: ")).append(formatBytes(info.size));
        }
        if (info.versionCode > 0) {
            if (meta.length() > 0) meta.append("\n");
            meta.append(pick("版本号：", "Build: ")).append(info.versionCode);
        }
        String log = info.changelog == null ? "" : info.changelog.trim();
        String notes = log.isEmpty() ? pick("包含稳定性改进与问题修复。", "Includes stability improvements and bug fixes.") : log;
        if (info.mandatory) {
            notes = "**" + pick("此版本为强制更新，建议立即安装。", "This is a mandatory update; installing now is recommended.") + "**\n\n" + notes;
        }
        notes = normalizeReleaseMarkdown(notes);

        int horizontal = AndroidUtilities.dp(22);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(horizontal, AndroidUtilities.dp(6), horizontal, AndroidUtilities.dp(4));
        if (meta.length() > 0) {
            TextView metaView = new TextView(activity);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            metaView.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            metaView.setLineSpacing(AndroidUtilities.dp(2), 1f);
            metaView.setText(meta);
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaLp.bottomMargin = AndroidUtilities.dp(10);
            content.addView(metaView, metaLp);
        }

        int textColor = Theme.getColor(Theme.key_dialogTextBlack);
        int linkColor = Theme.getColor(Theme.key_dialogTextLink);
        TextView notesView = new TextView(activity);
        notesView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        notesView.setTextColor(textColor);
        notesView.setLinkTextColor(linkColor);
        notesView.setLineSpacing(AndroidUtilities.dp(2), 1f);
        notesView.setMovementMethod(LinkMovementMethod.getInstance());
        notesView.setHighlightColor(Color.TRANSPARENT);
        buildReleaseMarkdown(activity, textColor, linkColor).setMarkdown(notesView, notes);
        content.addView(notesView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        builder.setView(content);
        builder.setPositiveButton(pick("立即更新", "Update now"), (dialog, which) -> startDownloadAndInstall(activity, info));
        if (!info.mandatory) {
            builder.setNegativeButton(pick("稍后", "Later"), null);
        }
        AlertDialog dialog = builder.create();
        dialog.setCancelable(!info.mandatory);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
    }

    private static Markwon buildReleaseMarkdown(Activity activity, int textColor, int linkColor) {
        final int codeBackground = Theme.getColor(Theme.key_dialogBackgroundGray);
        final int blockQuoteColor = Theme.getColor(Theme.key_divider);
        return Markwon.builder(activity)
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(TablePlugin.create(activity))
                .usePlugin(HtmlPlugin.create())
                .usePlugin(new AbstractMarkwonPlugin() {
                    @Override
                    public void configureTheme(MarkwonTheme.Builder builder) {
                        builder.linkColor(linkColor)
                                .codeTextColor(textColor)
                                .codeBlockTextColor(textColor)
                                .codeBackgroundColor(codeBackground)
                                .codeBlockBackgroundColor(codeBackground)
                                .blockQuoteColor(blockQuoteColor);
                    }

                    @Override
                    public void configureConfiguration(MarkwonConfiguration.Builder builder) {
                        builder.linkResolver((view, link) -> {
                            if (view == null || link == null) return;
                            try {
                                Uri uri = Uri.parse(link);
                                String scheme = uri.getScheme();
                                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                                    Browser.openUrl(view.getContext(), link);
                                }
                            } catch (Throwable t) {
                                FileLog.e("MygramUpdater open link: " + t);
                            }
                        });
                    }
                })
                .build();
    }

    /** Normalises the Markdown features used by GitHub release notes before rendering. */
    private static String normalizeReleaseMarkdown(String markdown) {
        String text = markdown.replace("\r\n", "\n").replace('\r', '\n');
        // Markwon's HTML plugin keeps the tags of unsupported elements such as <details>.
        text = text.replaceAll("(?m)^[ \\t]*</?details(?:\\s[^>]*)?>[ \\t]*$", "");
        StringBuffer out = new StringBuffer();
        Matcher summaries = SUMMARY_TAG.matcher(text);
        while (summaries.find()) {
            summaries.appendReplacement(out, Matcher.quoteReplacement("**" + summaries.group(1).trim() + "**"));
        }
        summaries.appendTail(out);
        text = out.toString();
        // GitHub task lists: render checkboxes instead of showing a literal "[x]".
        out = new StringBuffer();
        Matcher tasks = TASK_LIST.matcher(text);
        while (tasks.find()) {
            String mark = tasks.group(2).equalsIgnoreCase("x") ? "☑ " : "☐ ";
            tasks.appendReplacement(out, Matcher.quoteReplacement(tasks.group(1) + mark));
        }
        tasks.appendTail(out);
        // GitHub auto-links the "Full Changelog" URL; CommonMark needs angle brackets.
        return out.toString().replaceAll("(?m)^(\\*\\*Full Changelog\\*\\*:\\s*)(https?://\\S+)\\s*$", "$1<$2>");
    }

    private static File updateApkFile(Activity activity, UpdateInfo info) {
        String name;
        if (info.versionCode > 0) {
            name = "Mygram-" + info.versionCode + ".apk";
        } else {
            name = "Mygram-" + info.versionName.replaceAll("[^A-Za-z0-9._-]", "_") + ".apk";
        }
        return new File(new File(activity.getFilesDir(), "updates"), name);
    }

    private static void startDownloadAndInstall(Activity activity, UpdateInfo info) {
        File updatesDir = new File(activity.getFilesDir(), "updates");
        final File apk = updateApkFile(activity, info);
        if (isCachedApkValid(apk, info.sha256)) {
            installApk(activity, apk);
            return;
        }
        final boolean[] cancelled = new boolean[]{false};
        AlertDialog.Builder pb = new AlertDialog.Builder(activity);
        pb.setTitle(pick("正在从 GitHub 下载更新", "Downloading update from GitHub"));
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, AndroidUtilities.dp(10), pad, AndroidUtilities.dp(16));
        TextView status = new TextView(activity);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setText(pick("正在连接 GitHub…", "Connecting to GitHub…"));
        box.addView(status, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = AndroidUtilities.dp(14);
        box.addView(bar, barLp);
        pb.setView(box);
        pb.setNegativeButton(pick("取消", "Cancel"), (d, w) -> cancelled[0] = true);
        AlertDialog dialog = pb.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        new Thread(() -> {
            File tmp = null;
            try {
                File dir = new File(activity.getFilesDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建更新目录");
                tmp = new File(dir, apk.getName() + ".tmp");
                if (tmp.exists()) tmp.delete();

                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long total;
                try (Response response = openGitHubGet(info.url)) {
                    if (!response.isSuccessful()) throw new IOException("下载失败 HTTP " + response.code());
                    if (response.body() == null) throw new IOException("下载响应为空");
                    total = response.body().contentLength();
                    byte[] buffer = new byte[128 * 1024];
                    long done = 0;
                    int lastPct = -1;
                    long lastUi = 0;
                    try (InputStream in = response.body().byteStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            if (cancelled[0]) throw new IOException("已取消下载");
                            out.write(buffer, 0, n);
                            digest.update(buffer, 0, n);
                            done += n;
                            int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
                            long now = System.currentTimeMillis();
                            if (pct != lastPct || now - lastUi > 250) {
                                lastPct = pct;
                                lastUi = now;
                                final long doneF = done;
                                final long totalF = total;
                                final int pctF = pct;
                                activity.runOnUiThread(() -> {
                                    if (isDead(activity) || !dialog.isShowing()) return;
                                    if (totalF > 0) {
                                        bar.setProgress(Math.max(0, Math.min(100, pctF)));
                                        status.setText(pick("正在使用 GitHub 下载 " + formatBytes(doneF) + " / " + formatBytes(totalF),
                                                "Downloading from GitHub " + formatBytes(doneF) + " / " + formatBytes(totalF)));
                                    } else {
                                        status.setText(pick("正在使用 GitHub 下载 " + formatBytes(doneF),
                                                "Downloading from GitHub " + formatBytes(doneF)));
                                    }
                                });
                            }
                        }
                    }
                }
                String sha = hex(digest.digest());
                if (info.sha256 != null && !info.sha256.isEmpty() && !sha.equalsIgnoreCase(info.sha256)) {
                    throw new IOException("SHA-256 校验失败，安装包可能已损坏");
                }
                if (apk.exists()) apk.delete();
                if (!tmp.renameTo(apk)) throw new IOException("保存安装包失败");
                tmp = null;
                final File finalApk = apk;
                activity.runOnUiThread(() -> {
                    dismissQuietly(dialog);
                    if (isDead(activity)) return;
                    installApk(activity, finalApk);
                });
            } catch (Throwable t) {
                if (tmp != null && tmp.exists()) tmp.delete();
                final boolean wasCancelled = cancelled[0];
                FileLog.e("MygramUpdater download failed: " + t);
                activity.runOnUiThread(() -> {
                    dismissQuietly(dialog);
                    if (isDead(activity)) return;
                    if (wasCancelled) {
                        // Cancelled by user; no follow-up needed.
                    } else {
                        showMessage(activity, pick("下载更新失败", "Download failed"), String.valueOf(t.getMessage()));
                    }
                });
            }
        }, "MygramUpdateDownload").start();
    }

    private static boolean isCachedApkValid(File apk, String expectedSha) {
        if (apk == null || !apk.isFile() || apk.length() == 0L) return false;
        if (expectedSha == null || expectedSha.isEmpty()) return true;
        try (InputStream in = new FileInputStream(apk)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[128 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
            return hex(digest.digest()).equalsIgnoreCase(expectedSha);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void installApk(Activity activity, File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            promptInstallPermission(activity, apk);
            return;
        }
        cancelPermissionWatcher();
        try {
            Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable t) {
            FileLog.e("MygramUpdater install failed: " + t);
            showMessage(activity, pick("安装失败", "Install failed"), String.valueOf(t.getMessage()));
        }
    }

    private static void promptInstallPermission(Activity activity, File apk) {
        final boolean[] openingSettings = new boolean[]{false};
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(pick("需要允许安装未知应用", "Allow unknown app installs"));
        builder.setMessage(pick("请在系统设置中允许 Mygram 安装应用，授权后返回会自动继续安装。",
                "Allow Mygram to install apps in system settings; installation will continue automatically when you return."));
        builder.setPositiveButton(pick("去设置", "Open settings"), (d, w) -> {
            try {
                openingSettings[0] = true;
                watchInstallPermission(activity, apk);
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
            } catch (Throwable t) {
                openingSettings[0] = false;
                cancelPermissionWatcher();
                Toast.makeText(activity, String.valueOf(t.getMessage()), Toast.LENGTH_LONG).show();
            }
        });
        builder.setNegativeButton(pick("取消", "Cancel"), null);
        AlertDialog dialog = builder.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
    }

    private static void watchInstallPermission(Activity activity, File apk) {
        cancelPermissionWatcher();
        InstallPermissionWatcher watcher = new InstallPermissionWatcher(activity, apk);
        sPermissionWatcher = watcher;
        watcher.register();
    }

    private static void cancelPermissionWatcher() {
        InstallPermissionWatcher watcher = sPermissionWatcher;
        sPermissionWatcher = null;
        if (watcher != null) watcher.unregister();
    }

    private static final class InstallPermissionWatcher implements Application.ActivityLifecycleCallbacks {
        private final Activity target;
        private final File apk;
        private final Application app;
        private boolean registered;

        InstallPermissionWatcher(Activity target, File apk) {
            this.target = target;
            this.apk = apk;
            this.app = target.getApplication();
        }

        void register() {
            if (registered) return;
            app.registerActivityLifecycleCallbacks(this);
            registered = true;
        }

        void unregister() {
            if (!registered) return;
            registered = false;
            try {
                app.unregisterActivityLifecycleCallbacks(this);
            } catch (Throwable ignore) {}
            if (sPermissionWatcher == this) sPermissionWatcher = null;
        }

        @Override
        public void onActivityResumed(Activity activity) {
            if (activity != target) return;
            unregister();
            if (isDead(target)) return;
            boolean allowed = Build.VERSION.SDK_INT < 26 || target.getPackageManager().canRequestPackageInstalls();
            Handler main = new Handler(Looper.getMainLooper());
            if (!allowed) {
                main.postDelayed(() -> {
                    if (!isDead(target)) promptInstallPermission(target, apk);
                }, 150);
                return;
            }
            main.postDelayed(() -> {
                if (isDead(target)) return;
                Toast.makeText(target, pick("已允许安装，正在打开安装程序", "Permission granted, opening installer"), Toast.LENGTH_SHORT).show();
                installApk(target, apk);
            }, 200);
        }

        @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
        @Override
        public void onActivityDestroyed(Activity activity) {
            if (activity == target) unregister();
        }
    }

    private static void dismissQuietly(AlertDialog dialog) {
        try {
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
        } catch (Throwable ignore) {}
    }

    private static boolean isDead(Activity activity) {
        if (activity == null || activity.isFinishing()) return true;
        if (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return true;
        return false;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }
}
