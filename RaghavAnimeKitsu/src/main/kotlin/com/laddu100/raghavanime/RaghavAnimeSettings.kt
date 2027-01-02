package com.laddu100.raghavanime

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import com.lagradost.api.Log
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.settings.Globals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

object RaghavAnimeSettings {

    private const val APP_TITLE = "RaghavAnime Kitsu"
    private const val REPO_TAG = "RAGHAV REPO · RAGHAVANIME KITSU"

    private const val BG = 0xFF070709.toInt()
    private const val SURFACE = 0xFF1A1A1E.toInt()
    private const val SURFACE_2 = 0xFF2A2A2E.toInt()
    private const val BORDER = 0x1AFFFFFF.toInt()
    private const val BORDER_HI = 0x2EFFFFFF.toInt()
    private const val TEXT = 0xFFFFFFFF.toInt()
    private const val SUBTEXT = 0xFF98989F.toInt()
    private const val ACCENT = 0xFF0A84FF.toInt()
    private const val ACCENT_HI = 0xFF409CFF.toInt()
    private const val ACCENT_DEEP = 0xFF0060DF.toInt()
    private const val GREEN = 0xFF34C759.toInt()

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    private fun shape(
        color: Int, radiusDp: Int, ctx: Context,
        strokeDp: Int = 0, strokeColor: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(ctx, strokeDp), strokeColor)
    }

    private fun isTv(ctx: Context): Boolean = try {
        Globals.isLayout(Globals.TV or Globals.EMULATOR)
    } catch (e: Throwable) {
        Log.d("RaghavAnimeSettings", "layout check failed: ${e.javaClass.simpleName}")
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun makeFocusableOnTv(view: View, tv: Boolean) {
        if (!tv) return
        view.isFocusable = true
        view.isFocusableInTouchMode = true
    }

    private fun focusBackground(normal: Drawable, focused: Drawable): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }

    private fun rowFocusBackground(ctx: Context, radiusDp: Int): StateListDrawable =
        focusBackground(
            shape(SURFACE, radiusDp, ctx, 1, BORDER),
            shape(SURFACE_2, radiusDp, ctx, 2, ACCENT_HI)
        )

    private fun darkButtonFocusBackground(ctx: Context, radiusDp: Int): StateListDrawable =
        focusBackground(
            shape(SURFACE_2, radiusDp, ctx, 1, BORDER_HI),
            shape(0xFF3A3A40.toInt(), radiusDp, ctx, 2, ACCENT_HI)
        )

    private fun accentGradient(
        ctx: Context, radiusDp: Int, colors: IntArray, strokeColor: Int
    ): GradientDrawable = GradientDrawable().apply {
        orientation = GradientDrawable.Orientation.LEFT_RIGHT
        this.colors = colors
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeColor != 0) setStroke(dp(ctx, 2), strokeColor)
    }

    private fun accentButtonFocusBackground(ctx: Context, radiusDp: Int): StateListDrawable =
        focusBackground(
            accentGradient(ctx, radiusDp, intArrayOf(ACCENT_HI, ACCENT_DEEP), 0),
            accentGradient(
                ctx, radiusDp,
                intArrayOf(0xFF66B0FF.toInt(), 0xFF1E82FF.toInt()), Color.WHITE
            )
        )

    private fun lightButtonFocusBackground(ctx: Context, radiusDp: Int): StateListDrawable {
        fun gradient(strokeColor: Int): GradientDrawable = GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.LEFT_RIGHT
            colors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFD9D9DE.toInt())
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(ctx, 2), strokeColor)
        }
        return focusBackground(gradient(0), gradient(ACCENT_HI))
    }

    private fun cellFocusBackground(ctx: Context): StateListDrawable =
        focusBackground(
            shape(Color.TRANSPARENT, 10, ctx),
            shape(0x330A84FF.toInt(), 10, ctx, 2, ACCENT_HI)
        )

    private fun fieldFocusBackground(ctx: Context, focused: Boolean): GradientDrawable =
        if (focused) shape(SURFACE_2, 16, ctx, 2, ACCENT_HI)
        else shape(SURFACE, 16, ctx, 1, BORDER)

    private fun showKeyboard(field: EditText) {
        field.requestFocus()
        field.post {
            val imm = field.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
            imm?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun findFirstFocusable(view: View): View? {
        if (view.visibility != View.VISIBLE || !view.isEnabled) return null
        if (view.isFocusable) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstFocusable(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun TvScrollView(ctx: Context): ScrollView = ScrollView(ctx).apply {
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        isFocusableInTouchMode = false
        setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                val focused = findFocus()
                if (focused == null || focused == this) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (canScrollVertically(-1)) {
                                smoothScrollBy(0, -height / 2)
                                true
                            } else false
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (canScrollVertically(1)) {
                                smoothScrollBy(0, height / 2)
                                true
                            } else false
                        }
                        else -> false
                    }
                } else false
            } else false
        }
        setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val target = findFirstFocusable(this)
                target?.post { target.requestFocus() }
            }
        }
    }

    private fun View.clickOnCenterKey(tv: Boolean) {
        if (!tv) return
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            ) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (isEnabled) {
                            animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                        }
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                        if (isEnabled) performClick()
                        true
                    }
                    else -> true
                }
            } else false
        }
    }

    private fun View.keepFocusInView() {
        setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) requestRectangleOnScreen(android.graphics.Rect(0, 0, width, height))
        }
    }

    private fun AlertDialog.applyTvFocus(tv: Boolean, focusNegative: Boolean) {
        if (!tv) return
        val buttons: List<Button?> = listOf(
            getButton(DialogInterface.BUTTON_POSITIVE),
            getButton(DialogInterface.BUTTON_NEGATIVE),
            getButton(DialogInterface.BUTTON_NEUTRAL)
        )
        buttons.filterNotNull().forEach { button ->
            makeFocusableOnTv(button, true)
            val normalColor = button.currentTextColor
            button.setOnFocusChangeListener { view, hasFocus ->
                (view as TextView).setTextColor(if (hasFocus) ACCENT_HI else normalColor)
                view.animate().scaleX(if (hasFocus) 1.06f else 1f)
                    .scaleY(if (hasFocus) 1.06f else 1f).setDuration(120).start()
            }
        }
        val preferred = getButton(
            if (focusNegative) DialogInterface.BUTTON_NEGATIVE
            else DialogInterface.BUTTON_POSITIVE
        )
        val fallback = getButton(
            if (focusNegative) DialogInterface.BUTTON_POSITIVE
            else DialogInterface.BUTTON_NEGATIVE
        )
        (preferred ?: fallback)?.let { button ->
            button.post { button.requestFocus() }
        }
    }

    private fun themedSwitch(ctx: Context): SwitchCompat = SwitchCompat(ctx).apply {
        trackTintList = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(GREEN, 0xFF3A3A3C.toInt())
        )
        thumbTintList = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFD1D1D6.toInt())
        )
    }

    private fun stagger(v: View, i: Int, base: Long = 60L) {
        v.alpha = 0f
        v.translationY = 30f
        v.animate().alpha(1f).translationY(0f)
            .setStartDelay(base * i).setDuration(400)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun slideIn(v: View, i: Int, base: Long = 90L) {
        v.animate().alpha(1f).translationX(0f)
            .setStartDelay(base + 80L * i).setDuration(430)
            .setInterpolator(OvershootInterpolator(0.9f)).start()
    }

    class LogoMark(context: Context) : View(context) {
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - width * 0.05f
            ring.color = 0x59FFFFFF.toInt()
            ring.strokeWidth = r * 0.15f
            canvas.drawCircle(cx, cy, r, ring)
            fill.shader = LinearGradient(
                cx - r, cy - r, cx + r, cy + r,
                ACCENT_HI, ACCENT_DEEP, Shader.TileMode.CLAMP
            )
            val s = r * 0.6f
            val tri = Path()
            tri.moveTo(cx - s * 0.55f, cy - s)
            tri.lineTo(cx - s * 0.55f, cy + s)
            tri.lineTo(cx + s * 0.85f, cy)
            tri.close()
            canvas.drawPath(tri, fill)
        }
    }

    private fun statusPill(ctx: Context, label: String, withDot: Boolean): LinearLayout {
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 20, ctx, 1, BORDER_HI)
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(ctx, 8) }
        }
        if (withDot) {
            pill.addView(View(ctx).apply { background = shape(GREEN, 4, ctx) },
                LinearLayout.LayoutParams(dp(ctx, 7), dp(ctx, 7)).apply {
                    rightMargin = dp(ctx, 7)
                })
        }
        pill.addView(TextView(ctx).apply {
            text = label; setTextColor(TEXT); textSize = 9.5f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.14f
        })
        return pill
    }

    private fun sectionHeader(ctx: Context, title: String): LinearLayout {
        val h = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        h.addView(View(ctx).apply { background = shape(0x66FFFFFF.toInt(), 2, ctx) },
            LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 3)).apply {
                rightMargin = dp(ctx, 10)
            })
        h.addView(TextView(ctx).apply {
            text = title; setTextColor(SUBTEXT); textSize = 11f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.18f
        })
        h.addView(View(ctx).apply { background = shape(BORDER, 1, ctx) },
            LinearLayout.LayoutParams(0, dp(ctx, 1), 1f).apply { leftMargin = dp(ctx, 12) })
        return h
    }

    private fun homeRow(
        ctx: Context,
        title: String,
        sub: String,
        onClick: () -> Unit
    ): LinearLayout {
        val tv = isTv(ctx)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (tv) rowFocusBackground(ctx, 18)
            else shape(SURFACE, 18, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 18), dp(ctx, 16), dp(ctx, 18))
            isClickable = true
            makeFocusableOnTv(this, tv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 12) }
        }

        val bar = View(ctx).apply {
            background = shape(ACCENT, 2, ctx)
            scaleY = 0.55f
        }
        row.addView(bar, LinearLayout.LayoutParams(dp(ctx, 4), dp(ctx, 42)).apply {
            rightMargin = dp(ctx, 15)
        })

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = title
            setTextColor(TEXT); textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.02f
        })
        col.addView(TextView(ctx).apply {
            text = sub
            setTextColor(SUBTEXT); textSize = 11.5f
            setPadding(0, dp(ctx, 4), dp(ctx, 8), 0)
        })
        row.addView(col)

        val chev = FrameLayout(ctx).apply {
            background = shape(SURFACE_2, 17, ctx, 1, BORDER_HI)
        }
        chev.addView(TextView(ctx).apply {
            text = "›"; setTextColor(0xFFD1D1D6.toInt()); textSize = 20f
            setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(dp(ctx, 34), dp(ctx, 34)))
        row.addView(chev)

        row.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    v.animate().scaleX(0.985f).scaleY(0.985f).setDuration(110)
                        .setInterpolator(DecelerateInterpolator()).start()
                    bar.animate().scaleY(1f).setDuration(190)
                        .setInterpolator(OvershootInterpolator()).start()
                    chev.animate().translationX(dp(ctx, 3).toFloat()).setDuration(140).start()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                    bar.animate().scaleY(0.55f).setDuration(230)
                        .setInterpolator(DecelerateInterpolator()).start()
                    chev.animate().translationX(0f).setDuration(200).start()
                    if (e.action == MotionEvent.ACTION_UP) v.performClick()
                    true
                }
                else -> false
            }
        }
        row.setOnClickListener { onClick() }
        row.clickOnCenterKey(tv)
        row.keepFocusInView()
        return row
    }

    private fun labelBlock(ctx: Context, title: String, subtitle: String?): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 6))
            addView(TextView(ctx).apply {
                text = title; setTextColor(TEXT); textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.06f
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(ctx).apply {
                    text = subtitle; setTextColor(SUBTEXT); textSize = 11f
                    setPadding(0, dp(ctx, 3), 0, 0)
                })
            }
        }

    private fun toggleRow(
        ctx: Context,
        label: String,
        desc: String?,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): Pair<LinearLayout, SwitchCompat> {
        val tv = isTv(ctx)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (tv) rowFocusBackground(ctx, 16)
            else shape(SURFACE, 16, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 15), dp(ctx, 16), dp(ctx, 15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8) }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = label; setTextColor(TEXT); textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        if (!desc.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = desc; setTextColor(SUBTEXT); textSize = 11f
                setPadding(0, dp(ctx, 3), 0, 0)
            })
        }
        row.addView(col)
        val sw = themedSwitch(ctx)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> onChange(v) }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        if (tv) {
            makeFocusableOnTv(row, true)
            sw.isFocusable = false
            sw.isFocusableInTouchMode = false
            sw.isClickable = false
            row.clickOnCenterKey(true)
            row.keepFocusInView()
        }
        return row to sw
    }

    private fun subWindow(
        ctx: Context,
        title: String,
        onDismiss: (() -> Unit)? = null,
        initialFocus: (() -> View?)? = null,
        body: (LinearLayout) -> Unit
    ) {
        val tv = isTv(ctx)
        val dlg = Dialog(ctx).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(BG, 0, ctx)
            setPadding(dp(ctx, 20), dp(ctx, 40), dp(ctx, 20), dp(ctx, 20))
        }
        val header = TextView(ctx).apply {
            text = title; setTextColor(TEXT); textSize = 26f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.08f
        }
        root.addView(header)
        val sub = TextView(ctx).apply {
            text = REPO_TAG
            setTextColor(SUBTEXT); textSize = 10f
            letterSpacing = 0.22f
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 20))
        }
        root.addView(sub)

        val scroll = if (tv) TvScrollView(ctx) else ScrollView(ctx)
        val bodyRoot = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(bodyRoot)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        body(bodyRoot)

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG)
            background = if (tv) {
                focusBackground(
                    shape(TEXT, 14, ctx),
                    shape(0xFFE8E8ED.toInt(), 14, ctx, 2, ACCENT_HI)
                )
            } else {
                shape(TEXT, 14, ctx)
            }
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            makeFocusableOnTv(this, tv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 16) }
            setOnClickListener { dlg.dismiss() }
            clickOnCenterKey(tv)
            keepFocusInView()
        }
        root.addView(close)

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))
        if (tv) {
            dlg.setOnShowListener {
                val target = initialFocus?.invoke()?.takeIf { it.isFocusable }
                    ?: findFirstFocusable(bodyRoot)
                    ?: close
                target.post { if (!target.requestFocus()) close.requestFocus() }
            }
        } else {
            dlg.setOnShowListener {
                listOf(header, sub, close).forEachIndexed { i, v -> stagger(v, i, 40L) }
                for (i in 0 until bodyRoot.childCount) {
                    stagger(bodyRoot.getChildAt(i), i + 1, 45L)
                }
            }
        }
        if (onDismiss != null) dlg.setOnDismissListener { onDismiss() }
        dlg.show()
    }

    fun show(context: Context) {

        var ctx = context
        var p = context
        while (p is android.content.ContextWrapper) {
            if (p is android.app.Activity) { ctx = p; break }
            p = p.baseContext
        }
        val tv = isTv(ctx)

        val dlg = Dialog(ctx).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(BG, 0, ctx)
            setPadding(dp(ctx, 22), dp(ctx, 36), dp(ctx, 22), dp(ctx, 22))
        }

        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.TL_BR
                colors = intArrayOf(0xFF26262B.toInt(), 0xFF141418.toInt())
                cornerRadius = dp(ctx, 26).toFloat()
                setStroke(dp(ctx, 1), 0x33FFFFFF.toInt())
            }
            setPadding(dp(ctx, 20), dp(ctx, 22), dp(ctx, 20), dp(ctx, 18))
        }
        val heroTop = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroTop.addView(LogoMark(ctx), LinearLayout.LayoutParams(
            dp(ctx, 50), dp(ctx, 50)
        ).apply { rightMargin = dp(ctx, 16) })
        val heroCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        heroCol.addView(TextView(ctx).apply {
            text = APP_TITLE; setTextColor(TEXT); textSize = 25f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.01f
        })
        heroCol.addView(TextView(ctx).apply {
            text = "RAGHAV REPOSITORY"; setTextColor(SUBTEXT); textSize = 9.5f
            letterSpacing = 0.24f; setPadding(0, dp(ctx, 5), 0, 0)
        })
        heroTop.addView(heroCol, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        hero.addView(heroTop)

        val pills = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(ctx, 16), 0, 0)
        }
        pills.addView(statusPill(ctx, RaghavPerf.profile().name.replace('_', ' '), withDot = true))
        pills.addView(statusPill(ctx, "CONCURRENCY ${RaghavPerf.sourceConcurrency()}", withDot = false))
        hero.addView(pills)
        root.addView(hero)

        val section = sectionHeader(ctx, "OPTIONS")
        root.addView(section, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(ctx, 22); bottomMargin = dp(ctx, 6) })

        val featuresRow = homeRow(ctx, "Features", "Watch time and recommendations") { openFeatures(ctx) }
        root.addView(featuresRow)

        val postersRow = homeRow(ctx, "Posters", "Custom poster template and labels") { openPosters(ctx) }
        root.addView(postersRow)

        val perfRow = homeRow(ctx, "Performance", "Source loading concurrency") { openPerformance(ctx) }
        root.addView(perfRow)

        root.addView(View(ctx), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG)
            background = if (tv) {
                lightButtonFocusBackground(ctx, 14)
            } else {
                GradientDrawable().apply {
                    orientation = GradientDrawable.Orientation.LEFT_RIGHT
                    colors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFD9D9DE.toInt())
                    cornerRadius = dp(ctx, 14).toFloat()
                }
            }
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            makeFocusableOnTv(this, tv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 24) }
            setOnClickListener { dlg.dismiss() }
            clickOnCenterKey(tv)
            keepFocusInView()
        }
        root.addView(close)

        if (!tv) {
            hero.alpha = 0f; hero.translationY = 28f
            hero.scaleX = 0.94f; hero.scaleY = 0.94f
            section.alpha = 0f; section.translationX = 70f
            featuresRow.alpha = 0f; featuresRow.translationX = 70f
            postersRow.alpha = 0f; postersRow.translationX = 70f
            perfRow.alpha = 0f; perfRow.translationX = 70f
            close.alpha = 0f
        }

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))

        if (tv) {
            dlg.setOnShowListener {
                featuresRow.post { if (!featuresRow.requestFocus()) close.requestFocus() }
            }
        } else {
            dlg.setOnShowListener {
                hero.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(460).setInterpolator(DecelerateInterpolator()).start()
                slideIn(section, 0)
                slideIn(featuresRow, 1)
                slideIn(postersRow, 2)
                slideIn(perfRow, 3)
                close.animate().alpha(1f).setStartDelay(320).setDuration(350)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
        }
        dlg.show()
    }

    private fun saveAndRestartButton(ctx: Context, onSave: () -> Unit): Button =
        Button(ctx).apply {
            val tv = isTv(ctx)
            text = "SAVE & RESTART"; textSize = 15f
            setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.03f
            stateListAnimator = null
            isAllCaps = false
            background = if (tv) accentButtonFocusBackground(ctx, 16)
            else GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(ACCENT_HI, ACCENT_DEEP)
                cornerRadius = dp(ctx, 16).toFloat()
            }
            makeFocusableOnTv(this, tv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 12) }
            setPadding(0, dp(ctx, 15), 0, dp(ctx, 15))
            setOnClickListener { onSave() }
            clickOnCenterKey(tv)
            keepFocusInView()
        }

    private fun confirmRestart(ctx: Context, message: String) {
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Restart Required")
            .setMessage(message)
            .setPositiveButton("Restart") { _, _ -> restartApp(ctx) }
            .setNegativeButton("Later") { _, _ ->
                try {
                    MainActivity.reloadHomeEvent.invoke(true)
                } catch (e: Throwable) {
                    Log.d("RaghavAnimeSettings", "home reload failed: ${e.javaClass.simpleName}")
                }
            }
            .create()
        dialog.show()
        dialog.applyTvFocus(isTv(ctx), focusNegative = true)
    }

    private fun restartApp(ctx: Context) {
        try {
            val context = ctx.applicationContext
            val pm = context.packageManager
            val intent = pm.getLaunchIntentForPackage(context.packageName)
            val componentName = intent?.component
            if (componentName != null) {
                val restartIntent = Intent.makeRestartActivityTask(componentName)
                context.startActivity(restartIntent)
                Runtime.getRuntime().exit(0)
            }
        } catch (e: Throwable) {
            Log.d("RaghavAnimeSettings", "restart failed: ${e.javaClass.simpleName}")
        }
    }

    private fun openFeatures(ctx: Context) {
        val tv = isTv(ctx)
        subWindow(ctx, "FEATURES") { body ->
            body.addView(labelBlock(ctx, "Homepage recommendations",
                "Recommended anime built from your watch history"))

            val (recRow, _) = toggleRow(
                ctx, "Anime Recommendations",
                "Recommended anime on the homepage from your watch history",
                RaghavAnimeFeatures.isEnabled("recommendations")
            ) { checked ->
                RaghavAnimeFeatures.setEnabled("recommendations", checked)
                if (!checked) {
                    Toast.makeText(ctx, "Recommendations turned off", Toast.LENGTH_SHORT).show()
                }
            }
            body.addView(recRow)

            body.addView(actionRow(ctx, "Reset watch history",
                "Deletes all watch time data and recommendations", "RESET") {
                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("Reset Watch History")
                    .setMessage("This deletes all watch time data and resets recommendations. Continue?")
                    .setPositiveButton("Reset") { _, _ ->
                        RaghavAnimeFeatures.resetWatchHistory()
                        Toast.makeText(ctx, "Watch history reset", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .create()
                dialog.show()
                dialog.applyTvFocus(tv, focusNegative = true)
            })

            body.addView(saveAndRestartButton(ctx) {
                confirmRestart(ctx, "Features saved. Restart CloudStream now to apply them?")
            })
        }
    }

    private fun openPosters(ctx: Context) {
        val tv = isTv(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        subWindow(ctx, "POSTERS", onDismiss = { scope.cancel() }) { body ->
            body.addView(labelBlock(ctx, "Custom posters",
                "Poster template and title labels"))

            val templateField = EditText(ctx).apply {
                hint = "https://…/{imdb_id}.jpg"
                setText(CustomPosters.template)
                textSize = 13.5f
                setTextColor(TEXT)
                setHintTextColor(SUBTEXT)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                background = null
                setSingleLine(true)
                setPadding(dp(ctx, 2), dp(ctx, 10), dp(ctx, 2), dp(ctx, 10))
            }
            val fieldCard = LinearLayout(ctx).apply {
                background = shape(SURFACE, 16, ctx, 1, BORDER)
                setPadding(dp(ctx, 14), dp(ctx, 4), dp(ctx, 14), dp(ctx, 4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8) }
            }
            fieldCard.addView(templateField, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            if (tv) {
                fun paintFieldFocus() {
                    val focused = fieldCard.isFocused || templateField.isFocused
                    fieldCard.background = fieldFocusBackground(ctx, focused)
                }
                makeFocusableOnTv(fieldCard, true)
                fieldCard.setOnClickListener { showKeyboard(templateField) }
                fieldCard.setOnFocusChangeListener { _, _ -> paintFieldFocus() }
                templateField.setOnFocusChangeListener { _, _ -> paintFieldFocus() }
                templateField.setOnClickListener { showKeyboard(templateField) }
                val centerAndBack: (View, Int, KeyEvent) -> Boolean = { _, keyCode, event ->
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (event.action == KeyEvent.ACTION_UP) showKeyboard(templateField)
                            true
                        }
                        KeyEvent.KEYCODE_BACK -> {
                            if (event.action == KeyEvent.ACTION_UP) {
                                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
                                    as? InputMethodManager
                                imm?.hideSoftInputFromWindow(
                                    templateField.windowToken, 0
                                )
                            }
                            true
                        }
                        else -> false
                    }
                }
                fieldCard.isFocusableInTouchMode = false
                fieldCard.setOnKeyListener(centerAndBack)
                templateField.setOnKeyListener(centerAndBack)
            }

            class Sample(
                val label: String, val anilistId: Int, val imdbId: String,
                val tmdbId: Int, val isMovie: Boolean, val poster: String
            )
            val samples = listOf(
                Sample("One Piece", 21, "tt0388629", 37854, false,
                    "https://s4.anilist.co/file/anilistcdn/media/anime/cover/large/bx21-ELSYx3yMPcKM.jpg"),
                Sample("Your Name", 21519, "tt5311514", 372058, true,
                    "https://s4.anilist.co/file/anilistcdn/media/anime/cover/large/bx21519-SUo3ZQuCbYhJ.png"),
            )

            val images = samples.map {
                ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(SURFACE_2, 12, ctx, 1, BORDER)
                    clipToOutline = true
                }
            }
            val names = samples.map { s ->
                TextView(ctx).apply {
                    text = s.label; setTextColor(TEXT); textSize = 13f
                    setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
                }
            }
            val notes = samples.map {
                TextView(ctx).apply {
                    setTextColor(SUBTEXT); textSize = 10.5f; gravity = Gravity.CENTER
                }
            }
            val previewRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = samples.size.toFloat()
            }
            samples.forEachIndexed { i, _ ->
                previewRow.addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(ctx, 6), 0, dp(ctx, 6), 0)
                    addView(images[i], LinearLayout.LayoutParams(dp(ctx, 110), dp(ctx, 165)))
                    addView(names[i], LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(ctx, 7) })
                    addView(notes[i], LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(ctx, 2) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }

            var generation = 0
            fun reloadPreview() {
                val gen = ++generation
                val tpl = if (CustomPosters.enabled) templateField.text.toString().trim()
                    .replace("%7B", "{", ignoreCase = true)
                    .replace("%7D", "}", ignoreCase = true)
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") } else null
                samples.forEachIndexed { i, s ->
                    names[i].visibility = if (CustomPosters.hideLabels) View.GONE else View.VISIBLE
                    images[i].setImageDrawable(null)
                    notes[i].text = "Loading"
                    scope.launch {
                        val url = tpl?.let { t ->
                            t.replace("{imdb_id}", s.imdbId)
                                .replace("{tmdb_id}", s.tmdbId.toString())
                                .replace("{anilist_id}", s.anilistId.toString())
                                .replace("{type}", if (s.isMovie) "movie" else "series")
                        } ?: s.poster
                        val bmp = withContext(Dispatchers.IO) { downloadPoster(url) }
                        if (gen != generation) return@launch
                        if (bmp != null) {
                            images[i].setImageBitmap(bmp)
                            notes[i].text = if (tpl != null) "Custom poster" else "Default poster"
                        } else {
                            notes[i].text = if (tpl != null) "Custom poster failed to load" else "Could not load poster"
                        }
                    }
                }
            }

            val chips = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8) }
            }
            CustomPosters.presets.forEach { (label, url) ->
                chips.addView(TextView(ctx).apply {
                    text = label; textSize = 12.5f; setTextColor(ACCENT_HI)
                    setTypeface(typeface, Typeface.BOLD)
                    background = if (tv) {
                        focusBackground(
                            shape(SURFACE_2, 16, ctx, 1, BORDER_HI),
                            shape(0xFF3A3A40.toInt(), 16, ctx, 2, ACCENT_HI)
                        )
                    } else {
                        shape(SURFACE_2, 16, ctx, 1, BORDER_HI)
                    }
                    setPadding(dp(ctx, 14), dp(ctx, 7), dp(ctx, 14), dp(ctx, 7))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(ctx, 8) }
                    isClickable = true; isFocusable = true
                    makeFocusableOnTv(this, tv)
                    if (tv) {
                        setOnFocusChangeListener { view, hasFocus ->
                            (view as TextView).setTextColor(if (hasFocus) TEXT else ACCENT_HI)
                        }
                    }
                    setOnClickListener {
                        templateField.setText(url)
                        reloadPreview()
                    }
                    clickOnCenterKey(tv)
                    keepFocusInView()
                })
            }

            if (tv) {
                templateField.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                templateField.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                        reloadPreview()
                        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
                            as? InputMethodManager
                        imm?.hideSoftInputFromWindow(templateField.windowToken, 0)
                        true
                    } else false
                }
            }

            val (posterRow, _) = toggleRow(
                ctx, "Custom Poster",
                "Use your own poster template",
                CustomPosters.enabled
            ) { checked ->
                CustomPosters.enabled = checked
                val v = if (checked) View.VISIBLE else View.GONE
                fieldCard.visibility = v
                chips.visibility = v
                reloadPreview()
            }
            body.addView(posterRow)

            val fieldVisible = if (CustomPosters.enabled) View.VISIBLE else View.GONE
            fieldCard.visibility = fieldVisible
            chips.visibility = fieldVisible
            body.addView(fieldCard)
            body.addView(chips)

            val (hideRow, _) = toggleRow(
                ctx, "Hide Labels",
                "No titles under the posters",
                CustomPosters.hideLabels
            ) { checked ->
                CustomPosters.hideLabels = checked
                reloadPreview()
            }
            body.addView(hideRow)

            body.addView(labelBlock(ctx, "Preview", null))
            body.addView(previewRow)
            reloadPreview()

            body.addView(saveAndRestartButton(ctx) {
                CustomPosters.template = templateField.text.toString()
                confirmRestart(ctx, "Posters saved. Restart CloudStream now to apply them?")
            })
        }
    }

    private fun downloadPoster(url: String): Bitmap? = try {
        app.baseClient.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) {
                Log.d("RaghavAnimeSettings", "poster download failed: ${r.code}")
                null
            } else {
                r.body?.byteStream()?.let { BitmapFactory.decodeStream(it) }
            }
        }
    } catch (e: Exception) {
        Log.d("RaghavAnimeSettings", "poster download error: ${e.javaClass.simpleName}")
        null
    }

    private fun openPerformance(ctx: Context) {
        subWindow(ctx, "PERFORMANCE") { body ->
            body.addView(labelBlock(ctx, "Source concurrency",
                "How many sources fetch links at the same time"))

            var value = RaghavPerf.sourceConcurrency()

            val stepRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = shape(SURFACE, 14, ctx, 1, BORDER)
                setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8); topMargin = dp(ctx, 4) }
            }
            val stepCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            stepCol.addView(TextView(ctx).apply {
                text = "Parallel sources"; setTextColor(TEXT); textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            })
            stepCol.addView(TextView(ctx).apply {
                text = "Higher is faster but heavy on weak devices"
                setTextColor(SUBTEXT); textSize = 11f
                setPadding(0, dp(ctx, 3), 0, 0)
            })
            stepRow.addView(stepCol)

            val valueText = TextView(ctx).apply {
                text = value.toString()
                setTextColor(ACCENT_HI); textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(ctx, 30)
            }

            fun stepButton(label: String, onClick: () -> Unit): Button =
                Button(ctx).apply {
                    val tv = isTv(ctx)
                    text = label; textSize = 15f
                    setTextColor(TEXT)
                    background = if (tv) darkButtonFocusBackground(ctx, 16)
                    else shape(SURFACE_2, 16, ctx, 1, BORDER_HI)
                    isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
                    minHeight = 0; minWidth = 0
                    makeFocusableOnTv(this, tv)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { leftMargin = dp(ctx, 8) }
                    setOnClickListener { onClick() }
                    clickOnCenterKey(tv)
                    keepFocusInView()
                }

            stepRow.addView(stepButton("-") {
                if (value > 6) {
                    value--
                    valueText.text = value.toString()
                }
            })
            stepRow.addView(valueText)
            stepRow.addView(stepButton("+") {
                if (value < 40) {
                    value++
                    valueText.text = value.toString()
                }
            })
            body.addView(stepRow)

            body.addView(actionRow(ctx, "Device default",
                "Follow the profile picked from the hardware again", "DEFAULT") {
                RaghavPerf.setUserConcurrency(0)
                value = RaghavPerf.sourceConcurrency()
                valueText.text = value.toString()
                Toast.makeText(ctx, "Back to the device default", Toast.LENGTH_SHORT).show()
            })

            body.addView(saveAndRestartButton(ctx) {
                RaghavPerf.setUserConcurrency(value)
                confirmRestart(ctx, "Performance saved. Restart CloudStream now to apply them?")
            })
        }
    }

    private fun actionRow(
        ctx: Context, label: String, desc: String?,
        btnText: String, onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 14, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8); topMargin = dp(ctx, 4) }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = label; setTextColor(TEXT); textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        if (!desc.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = desc; setTextColor(SUBTEXT); textSize = 11f
                setPadding(0, dp(ctx, 3), 0, 0)
            })
        }
        row.addView(col)
        row.addView(Button(ctx).apply {
            val tv = isTv(ctx)
            text = btnText; textSize = 12f
            setTextColor(ACCENT_HI)
            background = if (tv) darkButtonFocusBackground(ctx, 16)
            else shape(SURFACE_2, 16, ctx, 1, BORDER_HI)
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
            minHeight = 0; minWidth = 0
            makeFocusableOnTv(this, tv)
            setOnClickListener { onClick() }
            clickOnCenterKey(tv)
            keepFocusInView()
        })
        return row
    }
}
