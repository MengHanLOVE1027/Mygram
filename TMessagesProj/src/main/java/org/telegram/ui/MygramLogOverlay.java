package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.OverScroller;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Mygram debug helper: a small, draggable, non-focusable overlay that mirrors FileLog entries
 * in real time while the app process is alive. Logs are kept in memory without a size cap and
 * are released when the overlay is closed or cleared.
 */
public final class MygramLogOverlay {

    private static final int PRELOAD_BYTES = 512 * 1024;

    private static MygramLogOverlay instance;
    private static boolean pendingEnable;
    private static boolean hasSavedPosition;
    private static int savedX;
    private static int savedY;

    private final Context context;
    private final WindowManager windowManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final Object flushLock = new Object();
    private final ArrayList<LogEntry> entries = new ArrayList<>();

    private View rootView;
    private LogListView logListView;
    private TextView pauseButton;
    private WindowManager.LayoutParams params;
    private boolean paused;
    private boolean autoScroll = true;
    private boolean destroyed;
    private boolean flushScheduled;

    private final Runnable flushRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (flushLock) {
                flushScheduled = false;
            }
            if (!paused) {
                flushToUi();
            }
        }
    };

    private final FileLog.LiveLogListener logListener = new FileLog.LiveLogListener() {
        @Override
        public void onLiveLog(String line) {
            appendLine(line, true);
        }
    };

    private static final class LogEntry {
        final String text;
        final char level;

        LogEntry(String text, char level) {
            this.text = text;
            this.level = level;
        }
    }

    private MygramLogOverlay(Context context) {
        this.context = context.getApplicationContext();
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
        buildViews();
    }

    public static boolean isShowing() {
        return instance != null && instance.rootView != null;
    }

    public static boolean canDrawOverlays(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context);
    }

    /** Called when the debug settings row is tapped. */
    public static void onSettingsClick(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        MygramLogOverlay current = instance;
        if (current != null && current.rootView != null) {
            current.hideInternal();
            Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsStopped), Toast.LENGTH_SHORT).show();
            return;
        }
        if (!canDrawOverlays(activity)) {
            pendingEnable = true;
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
                Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsPermission), Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                pendingEnable = false;
                Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsFailed), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (showInternal(activity)) {
            Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsStarted), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsFailed), Toast.LENGTH_SHORT).show();
        }
    }

    /** Called from ProfileActivity.onResume after returning from the overlay permission screen. */
    public static void onSettingsResume(Activity activity) {
        if (!pendingEnable) {
            return;
        }
        if (activity == null || activity.isFinishing()) {
            return;
        }
        pendingEnable = false;
        if (canDrawOverlays(activity) && showInternal(activity)) {
            Toast.makeText(activity.getApplicationContext(), LocaleController.getString(R.string.MygramLiveLogsStarted), Toast.LENGTH_SHORT).show();
        }
    }

    private static boolean showInternal(Context context) {
        if (instance != null && instance.rootView != null) {
            return true;
        }
        try {
            MygramLogOverlay overlay = new MygramLogOverlay(context);
            if (!overlay.showOverlay()) {
                return false;
            }
            instance = overlay;
            return true;
        } catch (Throwable t) {
            try {
                FileLog.e(t);
            } catch (Throwable ignore) {
            }
            return false;
        }
    }

    private void buildViews() {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xF21B2026);
        background.setCornerRadius(dp(14));
        background.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        root.setBackground(background);
        root.setElevation(dp(8));
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        rootView = root;

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(10), 0, dp(2), 0);

        TextView grip = new TextView(context);
        grip.setText("⋮⋮");
        grip.setTextColor(0xFF8D9AA8);
        grip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        grip.setIncludeFontPadding(false);
        grip.setPadding(0, 0, dp(5), dp(1));
        header.addView(grip, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(context);
        title.setText(LocaleController.getString(R.string.MygramLiveLogsTitle));
        title.setTextColor(0xFFEAF1F7);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(0, 0, dp(4), 0);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        pauseButton = makeButton(LocaleController.getString(R.string.MygramLiveLogsPause), 0xFF9CC3FF, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                paused = !paused;
                pauseButton.setText(LocaleController.getString(paused ? R.string.MygramLiveLogsResume : R.string.MygramLiveLogsPause));
                if (!paused) {
                    autoScroll = true;
                    flushToUi();
                }
            }
        });
        header.addView(pauseButton, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));

        header.addView(makeButton(LocaleController.getString(R.string.MygramLiveLogsCopy), 0xFF9CC3FF, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyEntries();
            }
        }), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));

        header.addView(makeButton(LocaleController.getString(R.string.MygramLiveLogsClear), 0xFFFFCC80, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                synchronized (lock) {
                    entries.clear();
                }
                autoScroll = true;
                if (logListView != null) {
                    logListView.resetForClear();
                }
                flushToUi();
            }
        }), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));

        header.addView(makeButton(LocaleController.getString(R.string.MygramLiveLogsClose), 0xFFFF8A80, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideInternal();
            }
        }), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));

        header.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private int startX;
            private int startY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = params != null ? params.x : 0;
                        startY = params != null ? params.y : 0;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (Math.abs(dx) > dp(2) || Math.abs(dy) > dp(2)) {
                            moved = true;
                        }
                        moveWindowTo(startX + Math.round(dx), startY + Math.round(dy));
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (moved && params != null) {
                            savedX = params.x;
                            savedY = params.y;
                            hasSavedPosition = true;
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        root.addView(header, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38)));

        View divider = new View(context);
        divider.setBackgroundColor(0x26FFFFFF);
        root.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        logListView = new LogListView(context);
        root.addView(logListView, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private TextView makeButton(String text, int color, View.OnClickListener listener) {
        TextView button = new TextView(context);
        button.setText(text);
        button.setTextColor(color);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setClickable(true);
        button.setFocusable(true);
        button.setPadding(dp(7), 0, dp(7), 0);
        button.setOnClickListener(listener);
        return button;
    }

    private DisplayMetrics getDisplayMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            Display display = windowManager.getDefaultDisplay();
            display.getMetrics(dm);
        } catch (Throwable ignore) {
            dm = null;
        }
        if (dm == null || dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm = context.getResources().getDisplayMetrics();
        }
        return dm;
    }

    private boolean showOverlay() {
        if (windowManager == null || !canDrawOverlays(context)) {
            return false;
        }
        DisplayMetrics dm = getDisplayMetrics();
        int panelWidth = Math.min(dm.widthPixels - dp(16), dp(360));
        int panelHeight = Math.min(dp(270), (int) (dm.heightPixels * 0.40f));
        panelHeight = Math.max(dp(140), Math.min(panelHeight, dm.heightPixels - dp(16)));
        if (panelWidth <= 0 || panelHeight <= 0) {
            return false;
        }

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        params = new WindowManager.LayoutParams(
                panelWidth,
                panelHeight,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        if (hasSavedPosition) {
            params.x = Math.max(0, Math.min(savedX, Math.max(0, dm.widthPixels - panelWidth)));
            params.y = Math.max(0, Math.min(savedY, Math.max(0, dm.heightPixels - panelHeight)));
        } else {
            params.x = dp(8);
            params.y = Math.min(dp(96), Math.max(0, dm.heightPixels - panelHeight - dp(8)));
        }

        preloadRecentLogs();
        windowManager.addView(rootView, params);
        FileLog.setLiveLogListener(logListener);
        flushToUi();
        return true;
    }

    private void moveWindowTo(int x, int y) {
        if (windowManager == null || rootView == null || params == null) {
            return;
        }
        DisplayMetrics dm = getDisplayMetrics();
        int maxX = Math.max(0, dm.widthPixels - params.width);
        int maxY = Math.max(0, dm.heightPixels - params.height);
        int clampedX = Math.max(0, Math.min(x, maxX));
        int clampedY = Math.max(0, Math.min(y, maxY));
        if (params.x == clampedX && params.y == clampedY) {
            return;
        }
        params.x = clampedX;
        params.y = clampedY;
        try {
            windowManager.updateViewLayout(rootView, params);
        } catch (Throwable ignore) {
        }
    }

    private void hideInternal() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        FileLog.setLiveLogListener(null);
        handler.removeCallbacks(flushRunnable);
        if (windowManager != null && rootView != null) {
            try {
                windowManager.removeView(rootView);
            } catch (Throwable ignore) {
            }
        }
        synchronized (lock) {
            entries.clear();
        }
        rootView = null;
        logListView = null;
        pauseButton = null;
        if (instance == this) {
            instance = null;
        }
    }

    private void preloadRecentLogs() {
        File file = FileLog.getCurrentLogFile();
        if (file == null || !file.exists()) {
            return;
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long length = raf.length();
            long start = Math.max(0, length - PRELOAD_BYTES);
            raf.seek(start);
            int count = (int) (length - start);
            byte[] buffer = new byte[count];
            int read = 0;
            while (read < count) {
                int n = raf.read(buffer, read, count - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            String text = new String(buffer, 0, read, StandardCharsets.UTF_8);
            String[] rawLines = text.split("\n");
            int first = (start > 0 && rawLines.length > 1) ? 1 : 0;
            for (int i = first; i < rawLines.length; i++) {
                String line = rawLines[i];
                if (line == null) {
                    continue;
                }
                line = line.replace("\r", "");
                if (line.length() == 0) {
                    continue;
                }
                addLineInternal(formatTailLine(line), false);
            }
        } catch (Throwable ignore) {
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static String formatTailLine(String raw) {
        // FileLog uses dd_MM_yyyy_HH_mm_ss.SSS; show only HH:mm:ss.SSS in the compact overlay.
        if (raw.length() > 23 && raw.charAt(2) == '_' && raw.charAt(5) == '_' && raw.charAt(10) == '_') {
            String rest = raw.substring(11);
            if (rest.length() > 12 && rest.charAt(2) == '_' && rest.charAt(5) == '_') {
                return rest.substring(0, 2) + ":" + rest.substring(3, 5) + ":" + rest.substring(6);
            }
        }
        return raw;
    }

    private void appendLine(String line, boolean live) {
        if (destroyed || line == null || line.length() == 0) {
            return;
        }
        boolean added = false;
        int start = 0;
        int len = line.length();
        while (start <= len) {
            int nl = line.indexOf('\n', start);
            String part = nl < 0 ? line.substring(start) : line.substring(start, nl);
            if (part.endsWith("\r")) {
                part = part.substring(0, part.length() - 1);
            }
            if (part.length() > 0) {
                addLineInternal(part, true);
                added = true;
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        if (added && live) {
            scheduleFlush();
        }
    }

    private void addLineInternal(String line, boolean unusedLive) {
        synchronized (lock) {
            entries.add(new LogEntry(line, detectLevel(line)));
        }
    }

    private static char detectLevel(String line) {
        if (line.contains(" FATAL/") || line.contains(" E/")) {
            return 'E';
        }
        if (line.contains(" W/")) {
            return 'W';
        }
        return 'D';
    }

    private void scheduleFlush() {
        if (destroyed || paused || rootView == null) {
            return;
        }
        synchronized (flushLock) {
            if (flushScheduled) {
                return;
            }
            flushScheduled = true;
        }
        // Real-time: no debounce delay, coalesce only with the next main-loop message.
        handler.post(flushRunnable);
    }

    private void flushToUi() {
        if (destroyed || rootView == null || logListView == null) {
            return;
        }
        try {
            logListView.onEntriesChanged();
        } catch (Throwable t) {
            try {
                FileLog.e("MygramLogOverlay flush failed: " + t);
            } catch (Throwable ignore) {
            }
            try {
                logListView.invalidate();
            } catch (Throwable ignore) {
            }
        }
    }

    private void copyEntries() {
        String text;
        int count;
        synchronized (lock) {
            count = entries.size();
            if (count == 0) {
                text = "";
            } else {
                StringBuilder builder = new StringBuilder();
                for (int i = 0; i < entries.size(); i++) {
                    builder.append(entries.get(i).text).append('\n');
                }
                text = builder.toString();
            }
        }
        if (count == 0) {
            Toast.makeText(context, LocaleController.getString(R.string.MygramLiveLogsEmpty), Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Mygram logs", text));
            }
            Toast.makeText(context, LocaleController.getString(R.string.MygramLiveLogsCopied) + " · " + count, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignore) {
        }
    }

    private final class LogListView extends View {
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final OverScroller scroller;
        private final int lineHeight;
        private final int padLeft;
        private final int padRight;
        private final int padTop;
        private final int padBottom;
        private final int minFlingVelocity;
        private final int maxFlingVelocity;
        private final String emptyText;
        private int[] rowEnds = new int[256];
        private int measuredCount;
        private int scrollY;
        private VelocityTracker velocityTracker;
        private int lastTouchY;
        private int activePointerId = -1;

        LogListView(Context context) {
            super(context);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            setFocusable(false);
            setVerticalScrollBarEnabled(false);
            textPaint.setTypeface(Typeface.MONOSPACE);
            textPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, context.getResources().getDisplayMetrics()));
            Paint.FontMetricsInt fm = textPaint.getFontMetricsInt();
            lineHeight = (fm.descent - fm.ascent) + Math.max(1, Math.round(textPaint.getTextSize() * 0.10f));
            padLeft = dp(10);
            padRight = dp(10);
            padTop = dp(8);
            padBottom = dp(10);
            scroller = new OverScroller(context);
            ViewConfiguration vc = ViewConfiguration.get(context);
            minFlingVelocity = vc.getScaledMinimumFlingVelocity();
            maxFlingVelocity = vc.getScaledMaximumFlingVelocity();
            emptyText = LocaleController.getString(R.string.MygramLiveLogsEmpty);
        }

        private void ensureCapacity(int needed) {
            if (needed <= rowEnds.length) {
                return;
            }
            int newCap = Math.max(needed, rowEnds.length * 2);
            int[] next = new int[newCap];
            System.arraycopy(rowEnds, 0, next, 0, rowEnds.length);
            rowEnds = next;
        }

        private LogEntry entryAt(int index) {
            synchronized (lock) {
                if (index < 0 || index >= entries.size()) {
                    return null;
                }
                return entries.get(index);
            }
        }

        private int countRows(String text, float availableWidth) {
            int len = text.length();
            if (len == 0) {
                return 1;
            }
            int rows = 0;
            int pos = 0;
            while (pos < len) {
                int n = textPaint.breakText(text, pos, len, true, availableWidth, null);
                if (n <= 0) {
                    n = 1;
                }
                pos += n;
                rows++;
            }
            return Math.max(1, rows);
        }

        private void measurePending() {
            int width = getWidth();
            if (width <= 0) {
                return;
            }
            float availableWidth = Math.max(1f, width - padLeft - padRight);
            int count;
            synchronized (lock) {
                count = entries.size();
            }
            if (measuredCount > count) {
                measuredCount = 0;
            }
            if (measuredCount >= count) {
                return;
            }
            for (int i = measuredCount; i < count; i++) {
                LogEntry entry = entryAt(i);
                if (entry == null) {
                    break;
                }
                int rows = countRows(entry.text, availableWidth);
                ensureCapacity(i + 1);
                int previous = i == 0 ? 0 : rowEnds[i - 1];
                rowEnds[i] = previous + rows;
                measuredCount = i + 1;
            }
        }

        private int totalRows() {
            return measuredCount > 0 ? rowEnds[measuredCount - 1] : 0;
        }

        private int maxScrollY() {
            int viewport = Math.max(0, getHeight() - padTop - padBottom);
            long content = (long) totalRows() * lineHeight;
            long max = content - viewport;
            if (max <= 0) {
                return 0;
            }
            return (int) Math.min(Integer.MAX_VALUE, max);
        }

        void onEntriesChanged() {
            if (getWidth() <= 0) {
                invalidate();
                return;
            }
            measurePending();
            if (autoScroll) {
                scrollY = maxScrollY();
            } else {
                int max = maxScrollY();
                if (scrollY > max) {
                    scrollY = max;
                }
            }
            invalidate();
        }

        void resetForClear() {
            scroller.forceFinished(true);
            measuredCount = 0;
            scrollY = 0;
            autoScroll = true;
            invalidate();
        }

        private void scrollToInternal(int y) {
            int max = maxScrollY();
            int clamped = Math.max(0, Math.min(y, max));
            if (clamped != scrollY) {
                scrollY = clamped;
                invalidate();
            }
            autoScroll = scrollY >= max - lineHeight;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w != oldw) {
                measuredCount = 0;
            }
            measurePending();
            if (autoScroll) {
                scrollY = maxScrollY();
            } else {
                scrollY = Math.min(scrollY, maxScrollY());
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int width = getWidth();
            int height = getHeight();
            int count = measuredCount;
            if (count <= 0) {
                textPaint.setColor(0xFF8D9AA8);
                Paint.FontMetricsInt fm = textPaint.getFontMetricsInt();
                canvas.drawText(emptyText, padLeft, padTop - fm.ascent, textPaint);
                return;
            }
            int total = totalRows();
            int max = maxScrollY();
            if (scrollY > max) {
                scrollY = max;
            }
            int viewport = Math.max(1, height - padTop - padBottom);
            int firstRow = Math.max(0, scrollY / lineHeight);
            int lastRow = Math.min(total - 1, (scrollY + viewport - 1) / lineHeight);
            if (firstRow > lastRow) {
                return;
            }
            float availableWidth = Math.max(1f, width - padLeft - padRight);

            int lo = 0;
            int hi = measuredCount - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (rowEnds[mid] > firstRow) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            int entryIndex = lo;
            int entryStartRow = entryIndex == 0 ? 0 : rowEnds[entryIndex - 1];
            Paint.FontMetricsInt fm = textPaint.getFontMetricsInt();

            for (int row = firstRow; row <= lastRow; row++) {
                while (entryIndex < measuredCount && row >= rowEnds[entryIndex]) {
                    entryIndex++;
                    entryStartRow = entryIndex == 0 ? 0 : rowEnds[entryIndex - 1];
                }
                if (entryIndex >= measuredCount) {
                    break;
                }
                LogEntry entry = entryAt(entryIndex);
                if (entry == null) {
                    continue;
                }
                int rowInEntry = row - entryStartRow;
                int len = entry.text.length();
                int start = 0;
                for (int r = 0; r < rowInEntry && start < len; r++) {
                    int n = textPaint.breakText(entry.text, start, len, true, availableWidth, null);
                    if (n <= 0) {
                        n = 1;
                    }
                    start += n;
                }
                if (start >= len) {
                    continue;
                }
                int chunk = textPaint.breakText(entry.text, start, len, true, availableWidth, null);
                if (chunk <= 0) {
                    chunk = 1;
                }
                if (entry.level == 'E') {
                    textPaint.setColor(0xFFFF8A80);
                } else if (entry.level == 'W') {
                    textPaint.setColor(0xFFFFCC80);
                } else {
                    textPaint.setColor(0xFFD5DEE8);
                }
                float baseline = padTop + row * lineHeight - scrollY - fm.ascent;
                canvas.drawText(entry.text, start, Math.min(len, start + chunk), padLeft, baseline, textPaint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    scroller.forceFinished(true);
                    activePointerId = event.getPointerId(0);
                    lastTouchY = (int) event.getY();
                    if (velocityTracker == null) {
                        velocityTracker = VelocityTracker.obtain();
                    } else {
                        velocityTracker.clear();
                    }
                    velocityTracker.addMovement(event);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int pointerIndex = event.findPointerIndex(activePointerId);
                    if (pointerIndex >= 0) {
                        int y = (int) event.getY(pointerIndex);
                        int dy = lastTouchY - y;
                        lastTouchY = y;
                        if (dy != 0) {
                            scrollToInternal(scrollY + dy);
                        }
                    }
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(event);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(event);
                        velocityTracker.computeCurrentVelocity(1000, maxFlingVelocity);
                        float vy = activePointerId >= 0 ? velocityTracker.getYVelocity(activePointerId) : 0f;
                        if (Math.abs(vy) > minFlingVelocity) {
                            scroller.fling(0, scrollY, 0, -(int) vy, 0, 0, 0, maxScrollY());
                            postInvalidateOnAnimation();
                        }
                    }
                    activePointerId = -1;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    activePointerId = -1;
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override
        public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                scrollToInternal(scroller.getCurrY());
                postInvalidateOnAnimation();
            }
        }
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}
