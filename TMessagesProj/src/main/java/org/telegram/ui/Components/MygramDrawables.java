package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.util.TypedValue;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

/** Safe popup/dialog background loader: never crash if a density-specific PNG is unavailable. */
public final class MygramDrawables {
    private MygramDrawables() {}

    public static Drawable getPopupFixedAlert4(Context context) {
        return getPopupBackground(context, R.drawable.popup_fixed_alert4);
    }

    public static Drawable getPopupBackground(Context context, int resId) {
        Drawable d = tryLoad(context, resId);
        if (d != null) return d;
        d = tryLoad(context, R.drawable.popup_fixed_alert3);
        if (d != null) return d;
        d = tryLoad(context, R.drawable.popup_fixed_alert2);
        if (d != null) return d;
        d = tryLoad(context, R.drawable.popup_fixed_alert);
        if (d != null) return d;
        return fallback(context);
    }

    private static Drawable tryLoad(Context context, int resId) {
        if (context == null || resId == 0) return null;
        try {
            Drawable d = context.getResources().getDrawable(resId);
            if (d != null) return d.mutate();
        } catch (Throwable t) {
            FileLog.e("MygramDrawables failed res=" + resId + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return null;
    }

    private static Drawable fallback(Context context) {
        float density = context != null ? context.getResources().getDisplayMetrics().density : 1f;
        int pad = Math.max(1, (int) (8f * density + 0.5f));
        int radius = Math.max(1, (int) (12f * density + 0.5f));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(Color.WHITE);
        shape.setCornerRadius(radius);
        return new InsetDrawable(shape, pad, pad, pad, pad);
    }
}
