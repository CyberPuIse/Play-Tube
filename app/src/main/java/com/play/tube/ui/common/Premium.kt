package com.play.tube.ui.common

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import com.play.tube.R
import com.play.tube.util.AppPrefs
import com.play.tube.util.Themes

internal fun Context.dpi(v: Int): Int = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
).toInt()

internal fun accentDeep(accent: Int): Int = ColorUtils.blendARGB(accent, Color.BLACK, 0.28f)

/** Soft press-in / spring-back on touch. Does not consume the touch. */
internal fun View.pressable(depth: Float = 0.96f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                v.animate().scaleX(depth).scaleY(depth).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(OvershootInterpolator(2.6f)).start()
        }
        false
    }
}

/** Accent gradient pill with a slow light sweep across it. */
class PremiumButton(context: Context) : AppCompatTextView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private var t = -1f
    private var anim: ValueAnimator? = null

    init {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 16.5f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        letterSpacing = 0.02f
        isClickable = true
        isFocusable = true
        val accent = Themes.accentColor(context)
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accent, accentDeep(accent))
        ).apply { cornerRadius = context.dpi(30).toFloat() }
        elevation = context.dpi(6).toFloat()
        pressable()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!AppPrefs.animations) return
        anim = ValueAnimator.ofFloat(0f, 2.2f).apply {
            duration = 3200
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { t = (it.animatedValue as Float).let { v -> if (v > 1f) -1f else v }; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (t in 0f..1f) {
            val w = width.toFloat()
            val h = height.toFloat()
            clip.reset()
            clip.addRoundRect(0f, 0f, w, h, h / 2f, h / 2f, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(clip)
            val x = -w * 0.45f + t * w * 1.6f
            paint.shader = LinearGradient(
                x, 0f, x + w * 0.45f, h * 0.5f,
                intArrayOf(0x00FFFFFF, 0x40FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, paint)
            canvas.restoreToCount(save)
        }
        super.onDraw(canvas)
    }
}

/** Premium prompt dialog (separate from the builder-style PremiumDialog): glowing icon badge, spring entrance, pill buttons. */
object PremiumPrompt {

    class Option(val icon: Int, val title: String, val sub: String? = null)

    fun show(
        context: Context,
        icon: Int,
        title: String,
        message: String,
        primary: String,
        onPrimary: (() -> Unit)? = null,
        secondary: String? = null,
        onSecondary: (() -> Unit)? = null
    ): Dialog {
        lateinit var dialog: Dialog
        dialog = build(context, icon, title, message) { body ->
            val btn = PremiumButton(context).apply { text = primary }
            btn.setOnClickListener { dialog.dismiss(); onPrimary?.invoke() }
            body.addView(btn, LinearLayout.LayoutParams(-1, context.dpi(52)).also {
                it.topMargin = context.dpi(22)
            })
            if (secondary != null) {
                val s = TextView(context).apply {
                    text = secondary
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(Themes.onSurfaceVariantColor(context))
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, context.dpi(14), 0, context.dpi(4))
                    isClickable = true
                    setOnClickListener { dialog.dismiss(); onSecondary?.invoke() }
                    pressable(0.94f)
                }
                body.addView(s, LinearLayout.LayoutParams(-1, -2))
            }
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    fun choices(
        context: Context,
        icon: Int,
        title: String,
        options: List<Option>,
        cancelText: String,
        onPick: (Int) -> Unit
    ): Dialog {
        lateinit var dialog: Dialog
        val accent = Themes.accentColor(context)
        dialog = build(context, icon, title, null) { body ->
            options.forEachIndexed { i, o ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.dpi(14), context.dpi(14), context.dpi(14), context.dpi(14))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dpi(18).toFloat()
                        setColor(ColorUtils.setAlphaComponent(accent, 22))
                    }
                    isClickable = true
                    pressable(0.97f)
                    setOnClickListener { dialog.dismiss(); onPick(i) }
                }
                val badge = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ColorUtils.setAlphaComponent(accent, 40))
                    }
                }
                badge.addView(ImageView(context).apply {
                    setImageResource(o.icon); setColorFilter(accent)
                }, FrameLayout.LayoutParams(context.dpi(22), context.dpi(22), Gravity.CENTER))
                row.addView(badge, LinearLayout.LayoutParams(context.dpi(44), context.dpi(44)))
                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply {
                    text = o.title; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Themes.onSurfaceColor(context))
                })
                if (o.sub != null) col.addView(TextView(context).apply {
                    text = o.sub; textSize = 12.5f
                    setTextColor(Themes.onSurfaceVariantColor(context))
                })
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = context.dpi(14) })
                body.addView(row, LinearLayout.LayoutParams(-1, -2).also {
                    it.topMargin = context.dpi(if (i == 0) 20 else 10)
                })
            }
            body.addView(TextView(context).apply {
                text = cancelText; textSize = 15f; gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Themes.onSurfaceVariantColor(context))
                setPadding(0, context.dpi(16), 0, context.dpi(4))
                isClickable = true
                setOnClickListener { dialog.dismiss() }
                pressable(0.94f)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    private fun build(
        context: Context,
        icon: Int,
        title: String,
        message: String?,
        fill: (LinearLayout) -> Unit
    ): Dialog {
        val accent = Themes.accentColor(context)
        val animate = AppPrefs.animations
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.66f)
        }

        val wrap = FrameLayout(context).apply {
            setPadding(context.dpi(22), context.dpi(24), context.dpi(22), context.dpi(24))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dpi(24), context.dpi(34), context.dpi(24), context.dpi(22))
            background = GradientDrawable().apply {
                cornerRadius = context.dpi(30).toFloat()
                setColor(Themes.elevatedColor(context))
                setStroke(context.dpi(1), ColorUtils.setAlphaComponent(accent, 70))
            }
            elevation = context.dpi(16).toFloat()
        }
        wrap.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // Glowing badge.
        val badgeBox = FrameLayout(context)
        val glow = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(accent, 70))
            }
        }
        badgeBox.addView(glow, FrameLayout.LayoutParams(context.dpi(76), context.dpi(76), Gravity.CENTER))
        val badge = FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(accent, accentDeep(accent))
            ).apply { shape = GradientDrawable.OVAL }
            elevation = context.dpi(6).toFloat()
        }
        badge.addView(ImageView(context).apply {
            setImageResource(icon); setColorFilter(Color.WHITE)
        }, FrameLayout.LayoutParams(context.dpi(30), context.dpi(30), Gravity.CENTER))
        badgeBox.addView(badge, FrameLayout.LayoutParams(context.dpi(76), context.dpi(76), Gravity.CENTER))
        card.addView(badgeBox, LinearLayout.LayoutParams(context.dpi(110), context.dpi(100)))

        val titleView = TextView(context).apply {
            text = title; textSize = 21f; gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Themes.onSurfaceColor(context))
            setPadding(0, context.dpi(10), 0, 0)
        }
        card.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        var msgView: TextView? = null
        if (message != null) {
            msgView = TextView(context).apply {
                text = message; textSize = 14.5f; gravity = Gravity.CENTER
                setLineSpacing(0f, 1.18f)
                setTextColor(Themes.onSurfaceVariantColor(context))
                setPadding(context.dpi(4), context.dpi(10), context.dpi(4), 0)
            }
            card.addView(msgView, LinearLayout.LayoutParams(-1, -2))
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fill(body)
        card.addView(body, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(wrap)

        if (animate) {
            card.alpha = 0f; card.scaleX = 0.86f; card.scaleY = 0.86f; card.translationY = context.dpi(28).toFloat()
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(360)
                .setInterpolator(OvershootInterpolator(1.1f)).start()
            badge.scaleX = 0f; badge.scaleY = 0f
            badge.animate().scaleX(1f).scaleY(1f).setStartDelay(150).setDuration(520)
                .setInterpolator(OvershootInterpolator(3f)).start()
            listOfNotNull<View>(titleView, msgView, body).forEachIndexed { i, v ->
                v.alpha = 0f; v.translationY = context.dpi(12).toFloat()
                v.animate().alpha(1f).translationY(0f).setStartDelay(210L + i * 70L).setDuration(320)
                    .setInterpolator(DecelerateInterpolator(2f)).start()
            }
            val pulse = ObjectAnimator.ofPropertyValuesHolder(
                glow,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.45f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.45f),
                android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, 0.9f, 0f)
            ).apply {
                duration = 1700
                repeatCount = ValueAnimator.INFINITE
                interpolator = DecelerateInterpolator()
                startDelay = 500
                start()
            }
            dialog.setOnDismissListener { pulse.cancel() }
        } else glow.visibility = View.GONE
        return dialog
    }
}
