package com.play.tube.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.play.tube.R
import com.play.tube.ui.common.PremiumButton
import com.play.tube.ui.common.PremiumPrompt
import com.play.tube.ui.common.accentDeep
import com.play.tube.ui.common.dpi
import com.play.tube.ui.common.pressable
import com.play.tube.util.AppPrefs
import com.play.tube.util.Themes
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * "Where should downloads go?" – File manager (Download/PlayTube) or inside the app.
 * File manager needs "All files access" on Android 11+ and the storage permission on
 * older versions. Shown once after the intro's 3rd slide, once to existing users after
 * an update, and from Settings any time.
 */
class SaveLocationActivity : AppCompatActivity() {

    private class Card(
        val root: LinearLayout, val badge: FrameLayout, val badgeIcon: ImageView,
        val radio: FrameLayout, val check: ImageView
    )

    private var selected = AppPrefs.MODE_FILES
    private val cards = LinkedHashMap<String, Card>()
    private var askedAllFiles = false
    private var firstRun = false
    private var finishing = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var hero: HeroView
    private lateinit var note: TextView
    private lateinit var go: PremiumButton
    private var accent = 0
    private val animate get() = AppPrefs.animations

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) showDenied() else done()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        firstRun = intent.getBooleanExtra(EXTRA_FIRST_RUN, false)
        selected = AppPrefs.MODE_FILES
        accent = Themes.accentColor(this)
        val onSurface = Themes.onSurfaceColor(this)
        val muted = Themes.onSurfaceVariantColor(this)
        val screenBg = Themes.color(this, R.attr.screenBg)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(ColorUtils.blendARGB(screenBg, accent, 0.20f), screenBg, screenBg)
            )
        }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(8), dpi(22), dpi(16))
        }
        scroll.addView(col)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        hero = HeroView(this, accent)
        col.addView(hero, LinearLayout.LayoutParams(-1, dpi(210)))
        val title = TextView(this).apply {
            text = getString(R.string.save_loc_title)
            textSize = 28f; gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onSurface)
        }
        col.addView(title, LinearLayout.LayoutParams(-1, -2))
        val sub = TextView(this).apply {
            text = getString(R.string.save_loc_sub)
            textSize = 14.5f; gravity = Gravity.CENTER
            setTextColor(muted)
            setPadding(dpi(12), dpi(8), dpi(12), dpi(24))
        }
        col.addView(sub, LinearLayout.LayoutParams(-1, -2))

        fun option(mode: String, icon: Int, titleRes: Int, descRes: Int, tag: Boolean) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpi(16), dpi(16), dpi(16), dpi(16))
                isClickable = true; isFocusable = true
                elevation = dpi(2).toFloat()
                setOnClickListener { select(mode, true) }
                pressable(0.975f)
            }
            val badge = FrameLayout(this)
            val badgeIcon = ImageView(this).apply { setImageResource(icon) }
            badge.addView(badgeIcon, FrameLayout.LayoutParams(dpi(26), dpi(26), Gravity.CENTER))
            card.addView(badge, LinearLayout.LayoutParams(dpi(54), dpi(54)))

            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(TextView(this).apply {
                text = getString(titleRes); textSize = 17f
                typeface = Typeface.DEFAULT_BOLD; setTextColor(onSurface)
            })
            if (tag) head.addView(TextView(this).apply {
                text = getString(R.string.save_loc_recommended)
                textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(accent)
                setPadding(dpi(8), dpi(2), dpi(8), dpi(2))
                background = GradientDrawable().apply {
                    cornerRadius = dpi(10).toFloat()
                    setColor(ColorUtils.setAlphaComponent(accent, 36))
                }
            }, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dpi(8) })
            textCol.addView(head)
            textCol.addView(TextView(this).apply {
                this.text = getString(descRes); textSize = 13f
                setTextColor(muted); setLineSpacing(0f, 1.12f)
                setPadding(0, dpi(4), 0, 0)
            })
            card.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).also {
                it.marginStart = dpi(14); it.marginEnd = dpi(10)
            })

            val radio = FrameLayout(this)
            val check = ImageView(this).apply {
                setImageResource(R.drawable.ic_check); setColorFilter(Color.WHITE)
            }
            radio.addView(check, FrameLayout.LayoutParams(dpi(15), dpi(15), Gravity.CENTER))
            card.addView(radio, LinearLayout.LayoutParams(dpi(26), dpi(26)))

            cards[mode] = Card(card, badge, badgeIcon, radio, check)
            col.addView(card, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dpi(14) })
        }
        option(AppPrefs.MODE_FILES, R.drawable.ic_folder, R.string.save_loc_files, R.string.save_loc_files_desc, true)

        note = TextView(this).apply {
            textSize = 12.5f; setTextColor(muted)
            setLineSpacing(0f, 1.15f)
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = dpi(10)
            setPadding(dpi(14), dpi(12), dpi(14), dpi(12))
            background = GradientDrawable().apply {
                cornerRadius = dpi(16).toFloat()
                setColor(ColorUtils.setAlphaComponent(accent, 26))
            }
            ContextCompat.getDrawable(this@SaveLocationActivity, R.drawable.ic_check)?.mutate()?.let {
                it.setTint(accent); it.setBounds(0, 0, dpi(18), dpi(18))
                setCompoundDrawablesRelative(it, null, null, null)
            }
        }
        col.addView(note, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dpi(2) })

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(8), dpi(22), dpi(18))
        }
        go = PremiumButton(this).apply {
            text = getString(R.string.save_loc_continue)
            setOnClickListener { confirm() }
        }
        bottom.addView(go, LinearLayout.LayoutParams(-1, dpi(58)))
        val later = TextView(this).apply {
            text = getString(R.string.save_loc_later)
            textSize = 12.5f; gravity = Gravity.CENTER; setTextColor(muted)
            setPadding(0, dpi(12), 0, 0)
        }
        bottom.addView(later, LinearLayout.LayoutParams(-1, -2))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)

        select(selected, false)

        if (animate) {
            val stagger = listOf<View>(title, sub) + cards.values.map { it.root } + listOf(note, bottom)
            stagger.forEachIndexed { i, v ->
                v.alpha = 0f; v.translationY = dpi(26).toFloat()
                v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(260L + i * 85L).setDuration(520)
                    .setInterpolator(DecelerateInterpolator(2.2f)).start()
            }
        }
    }

    private fun noteText(): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> getString(R.string.save_loc_note_new)
        else -> getString(R.string.save_loc_note_old)
    }

    private fun select(mode: String, fromTap: Boolean) {
        selected = mode
        val fill = Themes.color(this, R.attr.elevatedBg)
        cards.forEach { (m, c) ->
            val on = m == mode
            c.root.background = GradientDrawable().apply {
                cornerRadius = dpi(22).toFloat()
                setColor(if (on) ColorUtils.blendARGB(fill, accent, 0.10f) else fill)
                setStroke(dpi(if (on) 2 else 1), if (on) accent else 0x2A808080)
            }
            c.badge.background = if (on) GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(accent, accentDeep(accent))
            ).apply { shape = GradientDrawable.OVAL }
            else GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(accent, 30))
            }
            c.badgeIcon.setColorFilter(if (on) Color.WHITE else accent)
            c.radio.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (on) setColor(accent) else { setColor(Color.TRANSPARENT); setStroke(dpi(2), 0x55808080) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                c.root.setOutlineSpotShadowColor(if (on) accent else Color.BLACK)
            }
            val s = if (on) 1.025f else 1f
            val z = dpi(if (on) 10 else 0).toFloat()
            if (animate && fromTap) {
                c.root.animate().scaleX(s).scaleY(s).translationZ(z).setDuration(260)
                    .setInterpolator(OvershootInterpolator(1.6f)).start()
                if (on) {
                    c.badge.scaleX = 0.7f; c.badge.scaleY = 0.7f
                    c.badge.animate().scaleX(1f).scaleY(1f).setDuration(420)
                        .setInterpolator(OvershootInterpolator(3.2f)).start()
                }
                c.check.animate().scaleX(if (on) 1f else 0f).scaleY(if (on) 1f else 0f).alpha(if (on) 1f else 0f)
                    .setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
            } else {
                c.root.scaleX = s; c.root.scaleY = s; c.root.translationZ = z
                c.check.scaleX = if (on) 1f else 0f; c.check.scaleY = c.check.scaleX
                c.check.alpha = if (on) 1f else 0f
            }
        }
        hero.setIcon(R.drawable.ic_folder, fromTap)
        val newText = noteText()
        if (!fromTap || !animate) note.text = newText
        else note.animate().alpha(0f).setDuration(110).withEndAction {
            note.text = newText
            note.animate().alpha(1f).setDuration(200).start()
        }.start()
    }

    private fun confirm() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) { done(); return }
            if (askedAllFiles) { showDenied(); return }
            PremiumPrompt.show(
                this, R.drawable.ic_folder,
                getString(R.string.save_loc_dlg_title), getString(R.string.save_loc_dlg_msg),
                getString(R.string.save_loc_dlg_open), {
                    askedAllFiles = true
                    val i = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    runCatching { startActivity(i) }.onFailure {
                        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                    }
                },
                getString(R.string.save_loc_dlg_later), { showDenied() }
            )
        } else if (!hasStorage()) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else done()
    }

    private fun showDenied() {
        PremiumPrompt.show(
            this, R.drawable.ic_lock_closed,
            getString(R.string.save_loc_denied_title), getString(R.string.save_loc_denied_msg),
            getString(R.string.save_loc_got_it), { done() }
        ).setOnCancelListener { done() }
    }

    private fun hasStorage() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        hero.resume()
        // Back from the "All files access" screen with the switch on: carry on.
        if (askedAllFiles && !finishing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        ) done()
    }

    override fun onPause() {
        hero.pause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun done() {
        if (finishing) return
        finishing = true
        AppPrefs.saveModeChosen = true
        go.text = getString(R.string.save_loc_all_set)
        if (animate) go.animate().scaleX(1.05f).scaleY(1.05f).setDuration(160).withEndAction {
            go.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }.start()
        handler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (firstRun) startActivity(Intent(this, MainActivity::class.java))
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }, if (animate) 480L else 0L)
    }

    /** Floating glossy badge with pulsing rings, soft glow and orbiting sparks. */
    private class HeroView(context: Context, private val accent: Int) : View(context) {
        private var icon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_folder)?.mutate()
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var glowShader: RadialGradient? = null
        private var badgeShader: LinearGradient? = null
        private val t0 = SystemClock.uptimeMillis()
        private var popStart = t0
        private var running = true
        private val live get() = AppPrefs.animations

        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

        fun setIcon(res: Int, pop: Boolean) {
            icon = ContextCompat.getDrawable(context, res)?.mutate()
            if (pop) popStart = SystemClock.uptimeMillis()
            invalidate()
        }
        fun pause() { running = false }
        fun resume() { running = true; invalidate() }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val base = min(w, h) / 2f
            glowShader = RadialGradient(
                w / 2f, h / 2f, base * 0.95f,
                intArrayOf(ColorUtils.setAlphaComponent(accent, 110), ColorUtils.setAlphaComponent(accent, 0)),
                null, Shader.TileMode.CLAMP
            )
            val half = base * 0.36f
            badgeShader = LinearGradient(
                -half, -half, half, half, accent, accentDeep(accent), Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val now = SystemClock.uptimeMillis()
            val time = if (live) (now - t0) / 1000f else 0f
            val cx = w / 2f; val cy = h / 2f
            val base = min(w, h) / 2f

            fill.shader = glowShader
            c.drawCircle(cx, cy, base * 0.95f, fill)
            fill.shader = null

            // Rings expanding outward.
            ring.strokeWidth = context.dpi(1).toFloat() * 1.5f
            for (i in 0 until 3) {
                val p = ((time * 0.38f + i / 3f) % 1f)
                ring.color = ColorUtils.setAlphaComponent(accent, ((1f - p) * 90).toInt())
                c.drawCircle(cx, cy, base * (0.42f + 0.58f * p), ring)
            }

            // Orbiting sparks.
            fill.color = Color.WHITE
            for (i in 0 until 4) {
                val a = time * 0.8f + i * (PI.toFloat() / 2f)
                val r = base * (0.74f + 0.04f * sin(time * 2f + i))
                fill.alpha = (150 + 90 * sin(time * 3f + i * 1.7f)).toInt().coerceIn(40, 255)
                c.drawCircle(cx + cos(a) * r, cy + sin(a) * r * 0.82f, context.dpi(if (i % 2 == 0) 3 else 2).toFloat(), fill)
            }
            fill.alpha = 255

            // The badge.
            val e = ((now - popStart) / 520f).coerceIn(0f, 1f)
            val k = e - 1f
            val scale = if (e >= 1f) 1f else (1f + 2.70158f * k * k * k + 1.70158f * k * k)
            val floatY = sin(time * 1.9f) * base * 0.045f
            val half = base * 0.36f
            val save = c.save()
            c.translate(cx, cy + floatY)
            c.rotate(sin(time * 1.2f) * 3.2f)
            c.scale(scale, scale)
            fill.setShadowLayer(context.dpi(18).toFloat(), 0f, context.dpi(8).toFloat(), ColorUtils.setAlphaComponent(accent, 150))
            fill.shader = badgeShader
            rect.set(-half, -half, half, half)
            c.drawRoundRect(rect, half * 0.62f, half * 0.62f, fill)
            fill.clearShadowLayer()
            fill.shader = null
            // Glassy highlight.
            fill.shader = LinearGradient(0f, -half, 0f, 0f, 0x55FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            rect.set(-half * 0.92f, -half * 0.96f, half * 0.92f, 0f)
            c.drawRoundRect(rect, half * 0.5f, half * 0.5f, fill)
            fill.shader = null
            icon?.let {
                val s = (half * 1.0f).toInt()
                it.setBounds(-s / 2, -s / 2, s / 2, s / 2)
                it.setTint(Color.WHITE)
                it.draw(c)
            }
            c.restoreToCount(save)

            if (live && running) postInvalidateOnAnimation()
        }
    }

    companion object {
        const val EXTRA_FIRST_RUN = "first_run"
        fun open(context: Context) {
            val i = Intent(context, SaveLocationActivity::class.java)
            if (context !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }
}
