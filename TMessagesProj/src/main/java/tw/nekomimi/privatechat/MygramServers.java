package tw.nekomimi.privatechat;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/** User-managed self-hosted servers. Mygram only connects to servers added by the user. */
public final class MygramServers {
    private static final String PREFS = "mygram_servers";
    private static final String KEY_CUSTOM = "custom_servers";
    private static final String KEY_CURRENT = "current_server";

    private MygramServers() {}

    public static final class ServerEntry {
        public final String name;
        public final String url;

        ServerEntry(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    public static final class AccountInfo {
        public String displayName;
        public String username;
        public long userId;
        public long savedAt;
    }

    private static android.content.SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void saveAccount(Context context, String url, long userId, String displayName, String username) {
        if (context == null || userId <= 0) return;
        String normalized = normalize(url);
        if (normalized == null) return;
        AccountInfo info = new AccountInfo();
        info.displayName = displayName == null ? "" : displayName;
        info.username = username == null ? "" : username;
        info.userId = userId;
        info.savedAt = System.currentTimeMillis();
        prefs(context).edit().putString("acc:" + normalized, new Gson().toJson(info)).apply();
    }

    public static AccountInfo account(Context context, String url) {
        String normalized = normalize(url);
        if (normalized == null) return null;
        String raw = prefs(context).getString("acc:" + normalized, null);
        if (raw == null) return null;
        try {
            return new Gson().fromJson(raw, AccountInfo.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static List<ServerEntry> getAll(Context context) {
        List<ServerEntry> result = new ArrayList<>();
        for (String url : customUrls(context)) {
            if (url == null || url.isEmpty()) continue;
            boolean duplicate = false;
            for (ServerEntry e : result) {
                if (e.url.equals(url)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) result.add(new ServerEntry(displayName(url), url));
        }
        return result;
    }

    /** Returns the selected custom server, or the first custom server, or empty when none exists. */
    public static String currentUrl(Context context) {
        List<ServerEntry> all = getAll(context);
        if (all.isEmpty()) return "";
        String rawCurrent = prefs(context).getString(KEY_CURRENT, null);
        String current = normalize(rawCurrent);
        if (current != null && !current.equals(rawCurrent)) {
            prefs(context).edit().putString(KEY_CURRENT, current).apply();
        }
        if (current != null) {
            for (ServerEntry e : all) {
                if (e.url.equals(current)) return current;
            }
        }
        return all.get(0).url;
    }

    public static boolean select(Context context, String url) {
        String normalized = normalize(url);
        if (normalized == null) return false;
        boolean exists = false;
        for (ServerEntry e : getAll(context)) {
            if (e.url.equals(normalized)) {
                exists = true;
                break;
            }
        }
        if (!exists) return false;
        prefs(context).edit().putString(KEY_CURRENT, normalized).apply();
        PrivateSession.INSTANCE.saveBaseUrl(context, normalized);
        return true;
    }

    /** Adds a self-hosted server. Invalid, duplicate, and official Telegram URLs are rejected. */
    public static boolean addCustom(Context context, String rawUrl) {
        String url = normalize(rawUrl);
        if (url == null || isTelegramOfficial(url)) return false;
        List<String> urls = customUrls(context);
        for (String existing : urls) {
            if (existing.equals(url)) return false;
        }
        urls.add(url);
        saveCustom(context, urls);
        return true;
    }

    /** Edits an existing self-hosted server address, keeping selection, session URL and saved account info. */
    public static boolean updateCustom(Context context, String rawOldUrl, String rawNewUrl) {
        String oldUrl = normalize(rawOldUrl);
        String newUrl = normalize(rawNewUrl);
        if (oldUrl == null || newUrl == null || isTelegramOfficial(newUrl)) return false;
        List<String> urls = customUrls(context);
        int index = urls.indexOf(oldUrl);
        if (index < 0) return false;
        if (oldUrl.equals(newUrl)) return true;
        if (urls.contains(newUrl)) return false;
        urls.set(index, newUrl);
        saveCustom(context, urls);

        SharedPreferences sp = prefs(context);
        SharedPreferences.Editor editor = sp.edit();
        String current = normalize(sp.getString(KEY_CURRENT, null));
        if (oldUrl.equals(current)) {
            editor.putString(KEY_CURRENT, newUrl);
        }
        String accountRaw = sp.getString("acc:" + oldUrl, null);
        boolean hasAccount = accountRaw != null;
        if (hasAccount) {
            editor.remove("acc:" + oldUrl);
            editor.putString("acc:" + newUrl, accountRaw);
        }
        editor.apply();

        String sessionUrl = normalize(PrivateSession.INSTANCE.baseUrl(context));
        if (oldUrl.equals(current) || oldUrl.equals(sessionUrl)) {
            PrivateSession.INSTANCE.saveBaseUrl(context, newUrl);
            if (current == null || !oldUrl.equals(current)) {
                prefs(context).edit().putString(KEY_CURRENT, newUrl).apply();
            }
        }
        return true;
    }

    public static boolean removeCustom(Context context, String rawUrl) {
        String url = normalize(rawUrl);
        if (url == null) return false;
        List<String> urls = customUrls(context);
        if (!urls.remove(url)) return false;
        saveCustom(context, urls);
        String current = prefs(context).getString(KEY_CURRENT, null);
        if (url.equals(current)) {
            String fallback = urls.isEmpty() ? "" : urls.get(0);
            prefs(context).edit().putString(KEY_CURRENT, fallback).apply();
        }
        return true;
    }

    /** Rejects Telegram's official domains; only self-hosted server URLs are supported. */
    public static boolean isTelegramOfficial(String url) {
        if (url == null) return false;
        try {
            Uri uri = Uri.parse(normalize(url));
            String host = uri.getHost();
            if (host == null) return false;
            host = host.toLowerCase();
            return host.equals("telegram.org") || host.endsWith(".telegram.org")
                    || host.equals("t.me") || host.endsWith(".t.me");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String normalize(String raw) {
        if (raw == null) return null;
        String url = raw.trim();
        if (url.isEmpty()) return null;
        // Mygram backend enforces HTTPS/WSS with a pinned self-signed CA.
        if (url.regionMatches(true, 0, "http://", 0, 7)) {
            url = "https://" + url.substring(7);
        } else if (!url.regionMatches(true, 0, "https://", 0, 8)) {
            url = "https://" + url;
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https")) return null;
            if (uri.getHost() == null || uri.getHost().trim().isEmpty()) return null;
        } catch (Throwable e) {
            return null;
        }
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    private static String displayName(String url) {
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host != null && port > 0 && port != 80 && port != 443) return host + ":" + port;
            if (host != null) return host;
        } catch (Throwable ignored) {}
        return url;
    }

    private static List<String> customUrls(Context context) {
        Type type = new TypeToken<List<String>>() {}.getType();
        String raw = prefs(context).getString(KEY_CUSTOM, null);
        List<String> result = null;
        if (raw != null) {
            try {
                result = new Gson().fromJson(raw, type);
            } catch (Throwable ignored) {}
        }
        if (result == null) result = new ArrayList<>();
        List<String> migrated = new ArrayList<>();
        boolean changed = false;
        for (String url : result) {
            String normalized = normalize(url);
            if (normalized == null || migrated.contains(normalized)) {
                changed = true;
                continue;
            }
            if (!normalized.equals(url)) changed = true;
            migrated.add(normalized);
        }
        if (changed) saveCustom(context, migrated);
        return migrated;
    }

    private static void saveCustom(Context context, List<String> urls) {
        prefs(context).edit().putString(KEY_CUSTOM, new Gson().toJson(urls)).apply();
    }
}