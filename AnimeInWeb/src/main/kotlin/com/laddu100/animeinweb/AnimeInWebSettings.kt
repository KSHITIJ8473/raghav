package com.laddu100.animeinweb

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import com.lagradost.cloudstream3.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AnimeInWebSettings {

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

    private const val PREFS = "animeinweb_settings"
    private const val KEY_PARALLEL = "parallel_episodes"
    private const val KEY_CACHE = "response_cache"
    private const val KEY_QUALITY = "best_quality_first"
    private const val KEY_ALL_SERVERS = "show_all_servers"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        AnimeInWebAuth.init(context)
        AnimeInWebPosters.init(context)
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun parallelEpisodes(): Boolean = prefs()?.getBoolean(KEY_PARALLEL, true) ?: true
    fun cacheEnabled(): Boolean = prefs()?.getBoolean(KEY_CACHE, true) ?: true
    fun bestQualityFirst(): Boolean = prefs()?.getBoolean(KEY_QUALITY, true) ?: true
    fun showAllServers(): Boolean = prefs()?.getBoolean(KEY_ALL_SERVERS, true) ?: true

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

    private fun accentBackground(ctx: Context, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.LEFT_RIGHT
            colors = intArrayOf(ACCENT_HI, ACCENT_DEEP)
            cornerRadius = dp(ctx, radiusDp).toFloat()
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
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 18, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 18), dp(ctx, 16), dp(ctx, 18))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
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
            text = title; setTextColor(TEXT); textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(ctx).apply {
            text = sub; setTextColor(SUBTEXT); textSize = 11.5f
            setPadding(0, dp(ctx, 3), 0, 0)
        })
        row.addView(col)
        row.addView(TextView(ctx).apply {
            text = "›"; setTextColor(SUBTEXT); textSize = 24f
            setPadding(dp(ctx, 10), 0, 0, 0)
        })
        row.setOnClickListener { onClick() }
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

    private fun inputField(ctx: Context, hint: String, password: Boolean = false): EditText =
        EditText(ctx).apply {
            this.hint = hint
            setTextColor(TEXT)
            setHintTextColor(SUBTEXT)
            textSize = 14f
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            background = shape(SURFACE, 12, ctx, 1, BORDER)
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
        }

    private fun actionButton(
        ctx: Context,
        label: String,
        filled: Boolean = true,
        onClick: () -> Unit
    ): Button = Button(ctx).apply {
        text = label; textSize = 13f; letterSpacing = 0.16f
        isAllCaps = false
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (filled) Color.WHITE else TEXT)
        background = if (filled) accentBackground(ctx) else shape(SURFACE_2, 14, ctx, 1, BORDER_HI)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 50)
        ).apply { topMargin = dp(ctx, 6) }
        setOnClickListener { onClick() }
    }

    private fun subWindow(
        ctx: Context,
        title: String,
        body: (LinearLayout) -> Unit
    ): Dialog {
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
            text = "RAGHAV REPO · ANIMEINWEB"
            setTextColor(SUBTEXT); textSize = 10f
            letterSpacing = 0.22f
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 20))
        }
        root.addView(sub)

        val scroll = ScrollView(ctx)
        val bodyRoot = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(bodyRoot)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        body(bodyRoot)

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG); background = shape(TEXT, 14, ctx)
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 16) }
            setOnClickListener { dlg.dismiss() }
        }
        root.addView(close)

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))
        dlg.setOnShowListener {
            listOf(header, sub, close).forEachIndexed { i, v -> stagger(v, i, 40L) }
            for (i in 0 until bodyRoot.childCount) {
                stagger(bodyRoot.getChildAt(i), i + 1, 45L)
            }
        }
        dlg.show()
        return dlg
    }

    fun show(context: Context) {
        var ctx = context
        var p: Context? = context
        while (p is ContextWrapper) {
            if (p is Activity) {
                ctx = p
                break
            }
            p = p.baseContext
        }

        val dlg = Dialog(ctx).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(BG, 0, ctx)
            setPadding(dp(ctx, 22), dp(ctx, 36), dp(ctx, 22), dp(ctx, 22))
        }

        fun render() {
            root.removeAllViews()
            buildContent(ctx, root, refresh = { render() }, onClose = { dlg.dismiss() })
        }

        render()
        if (AnimeInWebAuth.isLoggedIn()) {
            CoroutineScope(Dispatchers.Main).launch {
                if (!AnimeInWebAuth.validateSession() && dlg.isShowing) render()
            }
        }
        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))
        dlg.show()
    }

    private fun buildContent(
        ctx: Context,
        root: LinearLayout,
        refresh: () -> Unit,
        onClose: () -> Unit
    ) {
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
            text = "AnimeInWeb"; setTextColor(TEXT); textSize = 27f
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
        val loggedIn = AnimeInWebAuth.isLoggedIn()
        pills.addView(
            statusPill(
                ctx,
                if (loggedIn) "LOGGED IN" else "NOT LOGGED IN",
                withDot = loggedIn
            )
        )
        pills.addView(statusPill(ctx, "SUB INDO", withDot = false))
        hero.addView(pills)
        root.addView(hero)

        val section = sectionHeader(ctx, "OPTIONS")
        root.addView(section, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(ctx, 22); bottomMargin = dp(ctx, 6) })

        val accountRow = homeRow(
            ctx,
            "Account",
            if (loggedIn) "Signed in as ${AnimeInWebAuth.username() ?: "user"}" else "Google or mail login"
        ) { openAccount(ctx, refresh) }
        root.addView(accountRow)

        root.addView(View(ctx), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG)
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFD9D9DE.toInt())
                cornerRadius = dp(ctx, 14).toFloat()
            }
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 24) }
            setOnClickListener { onClose() }
        }
        root.addView(close)

        hero.alpha = 0f; hero.translationY = 28f
        hero.scaleX = 0.94f; hero.scaleY = 0.94f
        section.alpha = 0f; section.translationX = 70f
        accountRow.alpha = 0f; accountRow.translationX = 70f
        close.alpha = 0f

        hero.post {
            hero.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(460).setInterpolator(DecelerateInterpolator()).start()
            slideIn(section, 0)
            slideIn(accountRow, 1)
            close.animate().alpha(1f).setStartDelay(320).setDuration(350)
                .setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun openAccount(ctx: Context, refresh: () -> Unit) {
        lateinit var dlg: Dialog
        dlg = subWindow(ctx, "ACCOUNT") { body ->
            if (AnimeInWebAuth.isLoggedIn()) {
                body.addView(labelBlock(
                    ctx,
                    "Signed in",
                    AnimeInWebAuth.username()?.let { "Watching as $it" } ?: "Session active"
                ))
                body.addView(actionButton(ctx, "REFRESH SESSION") {
                    CoroutineScope(Dispatchers.Main).launch {
                        try {
                            AnimeInWebAuth.loadProfile()
                            Toast.makeText(ctx, "Session refreshed", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            Toast.makeText(ctx, e.message ?: "Refresh failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
                body.addView(actionButton(ctx, "LOGOUT", filled = false) {
                    CoroutineScope(Dispatchers.Main).launch {
                        AnimeInWebAuth.logout()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, "Logged out", Toast.LENGTH_SHORT).show()
                            dlg.dismiss()
                            refresh()
                            try {
                                MainActivity.reloadHomeEvent.invoke(true)
                            } catch (e: Exception) {
                                Log.d("AnimeInWeb", "home reload failed: ${e.message}")
                            }
                        }
                    }
                })
                return@subWindow
            }

            body.addView(labelBlock(
                ctx,
                "Watch with your account",
                "The site asks every viewer to sign in before streaming."
            ))
            body.addView(actionButton(ctx, "CONTINUE WITH GOOGLE") {
                AnimeInWebLoginWeb.show(ctx) { ok ->
                    if (ok) {
                        CoroutineScope(Dispatchers.Main).launch {
                            val valid = AnimeInWebAuth.validateSession()
                            if (!valid) {
                                Toast.makeText(ctx, "Session expired, please login again", Toast.LENGTH_LONG).show()
                                dlg.dismiss()
                                refresh()
                                return@launch
                            }
                            runCatching { AnimeInWebAuth.loadProfile() }
                            Toast.makeText(ctx, "Logged in with Google", Toast.LENGTH_SHORT).show()
                            dlg.dismiss()
                            refresh()
                            try {
                                MainActivity.reloadHomeEvent.invoke(true)
                            } catch (e: Exception) {
                                Log.d("AnimeInWeb", "home reload failed: ${e.message}")
                            }
                        }
                    } else {
                        Toast.makeText(
                            ctx,
                            "Google login was not completed. Try login with mail.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })
            body.addView(actionButton(ctx, "LOGIN WITH MAIL", filled = false) {
                openLogin(ctx) {
                    dlg.dismiss()
                    refresh()
                    try {
                        MainActivity.reloadHomeEvent.invoke(true)
                    } catch (e: Exception) {
                        Log.d("AnimeInWeb", "home reload failed: ${e.message}")
                    }
                }
            })
            body.addView(actionButton(ctx, "CREATE ACCOUNT", filled = false) { openRegister(ctx) })
        }
    }

    private fun openLogin(ctx: Context, onSuccess: () -> Unit) {
        lateinit var dlg: Dialog
        dlg = subWindow(ctx, "LOGIN") { body ->
            body.addView(labelBlock(ctx, "Login with mail", "Use your email or username"))
            val identifier = inputField(ctx, "Email or username")
            val password = inputField(ctx, "Password", password = true)
            body.addView(identifier)
            body.addView(password)
            body.addView(actionButton(ctx, "LOGIN") {
                val id = identifier.text?.toString()?.trim().orEmpty()
                val pass = password.text?.toString().orEmpty()
                if (id.isEmpty() || pass.isEmpty()) {
                    Toast.makeText(ctx, "Fill in both fields", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        AnimeInWebAuth.login(id, pass)
                        runCatching { AnimeInWebAuth.loadProfile() }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, "Logged in", Toast.LENGTH_SHORT).show()
                            dlg.dismiss()
                            onSuccess()
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, e.message ?: "Login failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            })
        }
    }

    private fun openRegister(ctx: Context) {
        subWindow(ctx, "CREATE ACCOUNT") { body ->
            body.addView(labelBlock(
                ctx,
                "New account",
                "Verify the email before the first login"
            ))
            val email = inputField(ctx, "Email")
            val username = inputField(ctx, "Username (letters)")
            val password = inputField(ctx, "Password", password = true)
            body.addView(email)
            body.addView(username)
            body.addView(password)

            body.addView(labelBlock(ctx, "Pick a partner", null))
            var pokemon = "155"
            val chips = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (id in listOf("152", "155", "158")) {
                val chip = TextView(ctx).apply {
                    text = id
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (id == pokemon) Color.WHITE else SUBTEXT)
                    background = if (id == pokemon) accentBackground(ctx, 12)
                    else shape(SURFACE_2, 12, ctx, 1, BORDER_HI)
                    setPadding(dp(ctx, 20), dp(ctx, 10), dp(ctx, 20), dp(ctx, 10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(ctx, 8) }
                    setOnClickListener {
                        pokemon = id
                        for (i in 0 until chips.childCount) {
                            val view = chips.getChildAt(i) as? TextView ?: continue
                            val selected = view.text.toString() == id
                            view.setTextColor(if (selected) Color.WHITE else SUBTEXT)
                            view.background = if (selected) accentBackground(ctx, 12)
                            else shape(SURFACE_2, 12, ctx, 1, BORDER_HI)
                        }
                    }
                }
                chips.addView(chip)
            }
            body.addView(chips)

            body.addView(actionButton(ctx, "REGISTER") {
                val mail = email.text?.toString()?.trim().orEmpty()
                val user = username.text?.toString()?.trim().orEmpty()
                val pass = password.text?.toString().orEmpty()
                if (mail.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                    Toast.makeText(ctx, "Fill in every field", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        val message = AnimeInWebAuth.register(mail, user, pass, pokemon)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, e.message ?: "Registration failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            })
        }
    }
}
