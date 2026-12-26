package tw.nekomimi.privatechat;

import java.util.Locale;

/** Helper for the small set of custom Mygram strings that are not part of Nekogram's resources. */
public final class MygramStrings {

    private MygramStrings() {
    }

    public static boolean isChinese() {
        return "zh".equalsIgnoreCase(Locale.getDefault().getLanguage());
    }

    public static String pick(String zh, String en) {
        return isChinese() ? zh : en;
    }
}