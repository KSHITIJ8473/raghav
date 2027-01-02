package com.justplay

import android.animation.ObjectAnimator
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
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
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.settings.Globals

object JustPlaySettings {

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
    private const val ACCENT_SOFT = 0x590A84FF.toInt()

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
        Log.d("JustPlaySettings", "layout check failed: ${e.javaClass.simpleName}")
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

    private fun bounceBackOn(ctx: Context, row: LinearLayout, sw: SwitchCompat) {
        sw.isChecked = true
        ObjectAnimator.ofFloat(row, View.TRANSLATION_X, 0f, -16f, 13f, -8f, 4f, 0f).apply {
            duration = 460
            interpolator = DecelerateInterpolator()
            start()
        }
        row.animate().scaleX(1.02f).scaleY(1.02f).setDuration(120).withEndAction {
            row.animate().scaleX(1f).scaleY(1f).setDuration(210).start()
        }.start()
        Toast.makeText(
            ctx,
            "Both can't be turned off, one source mode has to stay active.",
            Toast.LENGTH_LONG
        ).show()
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
            text = "RAGHAV REPO · JUSTPLAY"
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
                    Log.d("JustPlaySettings", "home reload failed: ${e.javaClass.simpleName}")
                }
            }
            .create()
        dialog.show()
        dialog.applyTvFocus(isTv(ctx), focusNegative = true)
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
            text = "JustPlay"; setTextColor(TEXT); textSize = 27f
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
        val dlOn = JustPlay.downloadOnlyEnabled()
        val streamOn = JustPlay.streamOnlyEnabled()
        val modeText = when {
            dlOn && streamOn -> "ALL LINKS"
            dlOn -> "DOWNLOAD MODE"
            else -> "STREAM MODE"
        }
        pills.addView(statusPill(ctx, modeText, withDot = true))
        pills.addView(statusPill(
            ctx,
            "${JustPlay.sites.count { JustPlay.siteEnabled(it.id) }}/${JustPlay.sites.size} SITES ON",
            withDot = false
        ))
        hero.addView(pills)
        root.addView(hero)

        val section = sectionHeader(ctx, "OPTIONS")
        root.addView(section, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(ctx, 22); bottomMargin = dp(ctx, 6) })

        val sitesRow = homeRow(ctx, "Sites", "Customize sources") { openSites(ctx) }
        root.addView(sitesRow)

        val manageRow = homeRow(ctx, "Manage Sources", "Link modes") { openManageSources(ctx) }
        root.addView(manageRow)

        val perfRow = homeRow(ctx, "Performance", "Loading concurrency") { openPerformance(ctx) }
        root.addView(perfRow)

        val liveRow = homeRow(ctx, "Live Sports", "Live matches on the home page") { openLiveSports(ctx) }
        root.addView(liveRow)

        val homepageRow = homeRow(ctx, "Homepage", "Show, hide and order rows") { openHomepage(ctx) }
        root.addView(homepageRow)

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
            sitesRow.alpha = 0f; sitesRow.translationX = 70f
            manageRow.alpha = 0f; manageRow.translationX = 70f
            perfRow.alpha = 0f; perfRow.translationX = 70f
            liveRow.alpha = 0f; liveRow.translationX = 70f
            homepageRow.alpha = 0f; homepageRow.translationX = 70f
            close.alpha = 0f
        }

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))

        if (tv) {
            dlg.setOnShowListener {
                sitesRow.post { if (!sitesRow.requestFocus()) close.requestFocus() }
            }
        } else {
            dlg.setOnShowListener {
                hero.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(460).setInterpolator(DecelerateInterpolator()).start()
                slideIn(section, 0)
                slideIn(sitesRow, 1)
                slideIn(manageRow, 2)
                slideIn(perfRow, 3)
                slideIn(liveRow, 4)
                slideIn(homepageRow, 5)
                close.animate().alpha(1f).setStartDelay(320).setDuration(350)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
        }
        dlg.show()
    }

    private fun openSites(ctx: Context) {
        subWindow(ctx, "SITES") { body ->
            body.addView(labelBlock(ctx, "Source sites",
                "Toggle the sites JustPlay pulls links from"))

            var autoNewSites = JustPlay.autoEnableNewSites()
            val (autoRow, _) = toggleRow(
                ctx, "Automatically enable new sites",
                "New sites added in updates start enabled when this is on",
                autoNewSites
            ) { autoNewSites = it }
            body.addView(autoRow)

            val switches = HashMap<String, SwitchCompat>()
            JustPlay.sites.forEach { site ->
                val (row, sw) = toggleRow(ctx, site.label, site.sub,
                    JustPlay.siteEnabled(site.id)) { }
                switches[site.id] = sw
                body.addView(row)
            }

            body.addView(actionRow(ctx, "Enable all",
                "Turn every site back on", "ENABLE ALL") {
                switches.values.forEach { it.isChecked = true }
                Toast.makeText(ctx, "All sources enabled", Toast.LENGTH_SHORT).show()
            })

            body.addView(saveAndRestartButton(ctx) {
                try {
                    CloudStreamApp.setKey("JUSTPLAY_AUTO_NEW_SITES", autoNewSites)
                } catch (e: Exception) {
                    Log.d("JustPlaySettings", "auto new sites save failed: ${e.javaClass.simpleName}")
                }
                JustPlay.sites.forEach { site ->
                    try {
                        CloudStreamApp.setKey(
                            "JUSTPLAY_SITE_${site.id}",
                            switches[site.id]?.isChecked ?: true
                        )
                    } catch (e: Exception) {
                        Log.d("JustPlaySettings", "site save failed ${site.id}: ${e.javaClass.simpleName}")
                    }
                }
                confirmRestart(ctx, "Sources saved. Restart CloudStream now to apply them?")
            })

            body.addView(TextView(ctx).apply {
                text = "Changes apply after the app restarts"
                textSize = 11f; setTextColor(SUBTEXT); gravity = Gravity.CENTER
                setPadding(0, dp(ctx, 10), 0, 0)
            })
        }
    }

    private fun openManageSources(ctx: Context) {
        subWindow(ctx, "MANAGE SOURCES") { body ->
            body.addView(labelBlock(ctx, "Link modes", null))

            var dlSwitch: SwitchCompat? = null
            var streamSwitch: SwitchCompat? = null
            var downloadRow: LinearLayout? = null
            var streamRow: LinearLayout? = null
            var guard = false

            fun dlChanged(checked: Boolean) {
                if (guard) return

                if (!checked && streamSwitch?.isChecked != true) {
                    val row = downloadRow ?: return
                    val sw = dlSwitch ?: return
                    guard = true
                    bounceBackOn(ctx, row, sw)
                    guard = false
                }
            }

            fun streamChanged(checked: Boolean) {
                if (guard) return
                if (!checked && dlSwitch?.isChecked != true) {
                    val row = streamRow ?: return
                    val sw = streamSwitch ?: return
                    guard = true
                    bounceBackOn(ctx, row, sw)
                    guard = false
                }
            }

            val (rowDl, swDl) = toggleRow(
                ctx, "Download Only Sources", null,
                JustPlay.downloadOnlyEnabled(), ::dlChanged
            )
            dlSwitch = swDl
            downloadRow = rowDl
            body.addView(rowDl)

            val (rowSt, swSt) = toggleRow(
                ctx, "Stream Only Sources", null,
                JustPlay.streamOnlyEnabled(), ::streamChanged
            )
            streamSwitch = swSt
            streamRow = rowSt
            body.addView(rowSt)

            val noteRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            noteRow.addView(TextView(ctx).apply {
                text = "!"
                setTextColor(TEXT)
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                background = shape(ACCENT, 9, ctx)
            }, LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)).apply {
                rightMargin = dp(ctx, 8)
            })
            noteRow.addView(TextView(ctx).apply {
                text = "Note - many stream only sources also support downloading, turn both on if required"
                setTextColor(SUBTEXT)
                textSize = 11f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(noteRow)

            val dlRef = dlSwitch
            val streamRef = streamSwitch
            body.addView(saveAndRestartButton(ctx) {
                JustPlay.setDownloadOnly(dlRef?.isChecked == true)
                JustPlay.setStreamOnly(streamRef?.isChecked == true)
                confirmRestart(ctx, "Link modes saved. Restart CloudStream now to apply them?")
            })
        }
    }

    private fun openPerformance(ctx: Context) {
        subWindow(ctx, "PERFORMANCE") { body ->
            body.addView(labelBlock(ctx, "Scraping concurrency",
                "How many sites fetch links at the same time"))

            var value = JustPlay.siteConcurrency()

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
                text = "Parallel sites"; setTextColor(TEXT); textSize = 14f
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

            body.addView(Button(ctx).apply {
                val tv = isTv(ctx)
                text = "SAVE"; textSize = 15f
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
                setOnClickListener {
                    JustPlay.setConcurrency(value)
                    Toast.makeText(ctx, "Concurrency saved", Toast.LENGTH_SHORT).show()
                }
                clickOnCenterKey(tv)
                keepFocusInView()
            })

            body.addView(TextView(ctx).apply {
                text = "Applies the next time links are loaded, no restart needed"
                textSize = 11f; setTextColor(SUBTEXT); gravity = Gravity.CENTER
                setPadding(0, dp(ctx, 10), 0, 0)
            })
        }
    }

    private fun openLiveSports(ctx: Context) {
        val tv = isTv(ctx)
        subWindow(ctx, "LIVE SPORTS") { body ->
            body.addView(labelBlock(ctx, "Live sports",
                "Live matches on the JustPlay home page"))

            var enabled = JustPlay.liveSportsEnabled()
            var onTop = JustPlay.liveSportsOnTop()

            val (toggle, _) = toggleRow(
                ctx, "Enable Live Sports",
                null,
                enabled
            ) { enabled = it }
            body.addView(toggle)

            body.addView(labelBlock(ctx, "Row position",
                "Where the live rows sit relative to the TMDB rows"))

            val bottomChip = TextView(ctx)
            val topChip = TextView(ctx)

            fun renderChips() {
                listOf(false to bottomChip, true to topChip).forEach { (isTop, chip) ->
                    val active = isTop == onTop
                    val focused = tv && chip.isFocused
                    chip.text = if (isTop) "DISPLAY AT TOP" else "DISPLAY AT BOTTOM"
                    chip.gravity = Gravity.CENTER
                    chip.textSize = 11f
                    chip.letterSpacing = 0.12f
                    chip.setTypeface(chip.typeface, Typeface.BOLD)
                    chip.setTextColor(
                        when {
                            active -> Color.WHITE
                            focused -> TEXT
                            else -> SUBTEXT
                        }
                    )
                    chip.background = when {
                        active && focused -> shape(0x990A84FF.toInt(), 12, ctx, 2, Color.WHITE)
                        active -> shape(ACCENT_SOFT, 12, ctx, 1, ACCENT_HI)
                        focused -> shape(0xFF3A3A40.toInt(), 12, ctx, 2, ACCENT_HI)
                        else -> shape(SURFACE_2, 12, ctx, 1, BORDER)
                    }
                    chip.setPadding(dp(ctx, 10), dp(ctx, 13), dp(ctx, 10), dp(ctx, 13))
                }
            }

            bottomChip.setOnClickListener {
                onTop = false; renderChips()
                bottomChip.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            topChip.setOnClickListener {
                onTop = true; renderChips()
                topChip.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            if (tv) {
                listOf(bottomChip, topChip).forEach { chip ->
                    makeFocusableOnTv(chip, true)
                    chip.setOnFocusChangeListener { _, _ -> renderChips() }
                    chip.clickOnCenterKey(true)
                    chip.keepFocusInView()
                }
            }
            renderChips()

            val chipWrap = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8) }
            }
            chipWrap.addView(bottomChip, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ))
            chipWrap.addView(topChip, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(ctx, 8) })
            body.addView(chipWrap)

            body.addView(saveAndRestartButton(ctx) {
                JustPlay.setLiveSports(enabled)
                JustPlay.setLiveSportsTop(onTop)
                confirmRestart(ctx, "Live sports saved. Restart CloudStream now to apply them?")
            })
        }
    }

    private fun openHomepage(ctx: Context) {
        val tv = isTv(ctx)
        var firstCardTarget: View? = null
        subWindow(ctx, "HOMEPAGE", initialFocus = { firstCardTarget }) { body ->
            body.addView(labelBlock(ctx, "Home page rows",
                "Turn rows on or off and move them up and down, live sports keeps its own section"))

            val known = JustPlay.homeRows.map { it.id }
            var order = JustPlay.homeRowOrder().filter { it in known }.toMutableList()
            order.addAll(known.filter { it !in order })
            val hidden = JustPlay.hiddenHomeRows().toMutableSet()

            val summary = TextView(ctx).apply {
                setTextColor(SUBTEXT); textSize = 11f
                setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 10))
            }
            body.addView(summary)

            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            body.addView(list)

            fun refreshSummary() {
                summary.text = "${order.size - hidden.size} of ${order.size} rows shown"
            }

            fun rebuild(focusId: String? = null, preferredStep: Int = 0) {
                list.removeAllViews()
                firstCardTarget = null
                order.forEachIndexed { index, id ->
                    val row = JustPlay.homeRows.first { it.id == id }
                    val card = homepageRowCard(
                        ctx, row, index, order.size, id !in hidden,
                        onMove = { step ->
                            val target = index + step
                            if (target in order.indices) {
                                order[index] = order[target].also { order[target] = order[index] }
                                rebuild(id, step)
                            }
                        },
                        onToggle = { on ->
                            if (on) hidden.remove(id) else hidden.add(id)
                            refreshSummary()
                        }
                    )
                    list.addView(card.root)
                    if (index == 0) firstCardTarget = card.toggle
                    if (id == focusId) {
                        if (tv) {
                            val focus = when {
                                preferredStep < 0 && card.up.isFocusable -> card.up
                                preferredStep > 0 && card.down.isFocusable -> card.down
                                card.up.isFocusable -> card.up
                                card.down.isFocusable -> card.down
                                else -> card.toggle
                            }
                            focus.post { focus.requestFocus() }
                        } else {
                            card.root.isFocusable = true
                            card.root.requestFocus()
                        }
                    }
                }
                refreshSummary()
            }
            rebuild()

            body.addView(actionRow(ctx, "Reset rows",
                "Default order with every row back on", "RESET") {
                order = known.toMutableList()
                hidden.clear()
                rebuild()
            })

            body.addView(saveAndRestartButton(ctx) {
                JustPlay.setHomeRows(order, hidden)
                confirmRestart(ctx, "Homepage saved. Restart CloudStream now to apply it?")
            })

            body.addView(TextView(ctx).apply {
                text = "Changes apply after the app restarts"
                textSize = 11f; setTextColor(SUBTEXT); gravity = Gravity.CENTER
                setPadding(0, dp(ctx, 10), 0, 0)
            })
        }
    }

    private class HomepageCard(
        val root: LinearLayout,
        val up: TextView,
        val down: TextView,
        val toggle: View
    )

    private fun homepageRowCard(
        ctx: Context,
        row: HomeRow,
        index: Int,
        total: Int,
        visible: Boolean,
        onMove: (Int) -> Unit,
        onToggle: (Boolean) -> Unit
    ): HomepageCard {
        val tv = isTv(ctx)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 16, ctx, 1, BORDER)
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8) }
        }

        val bar = View(ctx)
        card.addView(bar, LinearLayout.LayoutParams(dp(ctx, 3), dp(ctx, 40)).apply {
            rightMargin = dp(ctx, 13)
        })

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(ctx).apply {
            text = row.label
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        }
        val sub = TextView(ctx).apply {
            textSize = 11f
            setPadding(0, dp(ctx, 3), 0, 0)
        }
        col.addView(title)
        col.addView(sub)
        card.addView(col)

        fun paint(on: Boolean) {
            bar.background = shape(if (on) ACCENT else BORDER_HI, 2, ctx)
            title.setTextColor(if (on) TEXT else SUBTEXT)
            sub.setTextColor(SUBTEXT)
            sub.text = if (on) row.sub else "Hidden - ${row.sub}"
        }
        paint(visible)

        fun moveCell(label: String, enabled: Boolean, step: Int): TextView =
            TextView(ctx).apply {
                text = label; textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(if (enabled) TEXT else 0x66FFFFFF.toInt())
                setTypeface(typeface, Typeface.BOLD)
                isClickable = enabled
                isFocusable = enabled
                if (tv) {
                    makeFocusableOnTv(this, enabled)
                    background = cellFocusBackground(ctx)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onMove(step)
                }
                clickOnCenterKey(tv)
            }
        val moveGroup = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(SURFACE_2, 11, ctx, 1, BORDER_HI)
        }
        val upCell = moveCell("↑", index > 0, -1)
        moveGroup.addView(
            upCell,
            LinearLayout.LayoutParams(dp(ctx, 34), dp(ctx, 27))
        )
        moveGroup.addView(View(ctx).apply { background = shape(BORDER, 0, ctx) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1)))
        val downCell = moveCell("↓", index < total - 1, 1)
        moveGroup.addView(
            downCell,
            LinearLayout.LayoutParams(dp(ctx, 34), dp(ctx, 27))
        )
        card.addView(moveGroup)

        val sw = themedSwitch(ctx)
        sw.isChecked = visible
        sw.setOnCheckedChangeListener { _: CompoundButton, on: Boolean ->
            paint(on)
            onToggle(on)
        }
        val toggleTarget: View
        if (tv) {
            sw.isFocusable = false
            sw.isFocusableInTouchMode = false
            sw.isClickable = false
            val wrap = FrameLayout(ctx).apply {
                background = cellFocusBackground(ctx)
                setPadding(dp(ctx, 6), dp(ctx, 6), dp(ctx, 6), dp(ctx, 6))
                setOnClickListener { sw.toggle() }
                clickOnCenterKey(true)
                makeFocusableOnTv(this, true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(ctx, 4) }
            }
            wrap.addView(sw, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            card.addView(wrap)
            toggleTarget = wrap
        } else {
            card.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(ctx, 10) })
            toggleTarget = sw
        }

        return HomepageCard(card, upCell, downCell, toggleTarget)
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
            Log.d("JustPlaySettings", "restart failed: ${e.javaClass.simpleName}")
        }
    }
}
