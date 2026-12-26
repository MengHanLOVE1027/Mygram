package tw.nekomimi.privatechat

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Programmatic Nekogram / Telegram-dark styled UI helpers (no Telegram state dependencies). */
object PrivateUi {
    const val BG = 0xFF17212B.toInt()
    const val SURFACE = 0xFF232D3B.toInt()
    const val HEADER = 0xFF242F3D.toInt()
    const val ACCENT = 0xFF5288C1.toInt()
    const val ACCENT_DIM = 0xFF2B5278.toInt()
    const val TEXT = 0xFFF5F7FA.toInt()
    const val MUTED = 0xFF7F91A4.toInt()
    const val DANGER = 0xFFE25858.toInt()
    const val GREEN = 0xFF4CAF7A.toInt()
    const val GOLD = 0xFFD9A441.toInt()
    const val DIVIDER = 0xFF2A3746.toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusDp
            if (strokeColor != 0) setStroke(strokeDp.toInt().coerceAtLeast(1), strokeColor)
        }

    fun pill(context: Context, color: Int, radiusDp: Float = 12f): GradientDrawable =
        rounded(color, dp(context, radiusDp.toInt()).toFloat())

    fun applyWindow(activity: Activity) {
        val window = activity.window
        window.statusBarColor = HEADER
        window.navigationBarColor = BG
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = 0
        window.decorView.setBackgroundColor(BG)
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            val content = activity.findViewById<View>(android.R.id.content) ?: window.decorView
            content.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
        }
    }

    fun root(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(BG)
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    fun header(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        showBack: Boolean = true,
        actionText: String? = null,
        onBack: (() -> Unit)? = null,
        onAction: (() -> Unit)? = null
    ): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(HEADER)
            setPadding(dp(activity, 8), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            elevation = dp(activity, 4).toFloat()
        }
        if (showBack) {
            bar.addView(TextView(activity).apply {
                text = "‹"
                textSize = 34f
                setTextColor(TEXT)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42))
                setOnClickListener { onBack?.invoke() ?: activity.finish() }
            })
        }
        val titleBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(activity, 6), 0, dp(activity, 6), 0)
        }
        titleBox.addView(TextView(activity).apply {
            text = title
            textSize = 19f
            setTextColor(TEXT)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrEmpty()) {
            titleBox.addView(TextView(activity).apply {
                tag = "subtitle"
                text = subtitle
                textSize = 12f
                setTextColor(MUTED)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        bar.addView(titleBox)
        if (!actionText.isNullOrEmpty()) {
            bar.addView(TextView(activity).apply {
                text = actionText
                textSize = 15f
                setTextColor(ACCENT)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                setOnClickListener { onAction?.invoke() }
            })
        }
        return bar
    }

    fun editText(
        context: Context,
        hint: String,
        value: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        multiline: Boolean = false
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(value)
        setHintTextColor(MUTED)
        setTextColor(TEXT)
        textSize = 16f
        this.inputType = inputType or if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
        if (multiline) {
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        } else {
            maxLines = 1
        }
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        background = rounded(SURFACE, dp(context, 12).toFloat())
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(context, 16), dp(context, 6), dp(context, 16), dp(context, 6))
        }
    }

    fun button(context: Context, label: String, primary: Boolean = true, color: Int = ACCENT): TextView =
        TextView(context).apply {
            text = label
            textSize = 16f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(if (primary) Color.WHITE else TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(context, 16), dp(context, 13), dp(context, 16), dp(context, 13))
            background = rounded(if (primary) color else SURFACE, dp(context, 12).toFloat())
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(context, 16), dp(context, 6), dp(context, 16), dp(context, 6))
            }
            isClickable = true
        }

    fun smallButton(context: Context, label: String, color: Int = ACCENT_DIM): TextView =
        TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
            background = rounded(color, dp(context, 10).toFloat())
            isClickable = true
        }

    fun avatar(context: Context, title: String, sizeDp: Int = 50): TextView {
        val palette = intArrayOf(0xFF5288C1.toInt(), 0xFF7B6CD9.toInt(), 0xFF4CAF7A.toInt(), 0xFFD9822B.toInt(), 0xFFCA5677.toInt(), 0xFF3E9BB5.toInt())
        val color = palette[Math.floorMod(title.hashCode(), palette.size)]
        return TextView(context).apply {
            text = title.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }
            textSize = if (sizeDp >= 50) 20f else 16f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = rounded(color, dp(context, sizeDp).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        }
    }

    fun divider(context: Context): View = View(context).apply {
        setBackgroundColor(DIVIDER)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 1)).apply {
            setMargins(dp(context, 16), 0, 0, 0)
        }
    }

    fun space(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, heightDp))
    }

    fun toast(context: Context, message: String) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    fun formatTime(ms: Long): String {
        if (ms <= 0) return ""
        val now = System.currentTimeMillis()
        val sameDay = (now - ms) < 24 * 60 * 60 * 1000L && SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date(now)) ==
            SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date(ms))
        return if (sameDay) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
        else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    fun kindLabel(kind: String): String = when (kind) {
        "dm" -> MygramStrings.pick("私聊", "Direct messages")
        "group" -> MygramStrings.pick("群组", "Groups")
        "channel" -> MygramStrings.pick("频道", "Channels")
        else -> kind
    }

    fun kindIcon(kind: String): String = when (kind) {
        "dm" -> "👤"
        "group" -> "👥"
        "channel" -> "📢"
        else -> "💬"
    }

    fun showInputDialog(
        context: Context,
        title: String,
        hint: String,
        initial: String = "",
        multiline: Boolean = false,
        onOk: (String) -> Unit
    ) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        }
        val input = editText(context, hint, initial, multiline = multiline)
        box.addView(input)
        AlertDialog.Builder(context)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(MygramStrings.pick("取消", "Cancel"), null)
            .setPositiveButton(MygramStrings.pick("确定", "OK")) { _, _ -> onOk(input.text.toString()) }
            .show()
    }
}