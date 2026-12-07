package com.laddu100.animeinweb

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AnimeInWebLoginWeb {

    private data class WebSession(
        val user_id: Any? = null,
        val access_token: String? = null,
        val refresh_token: String? = null,
        val session_id: String? = null,
        val access_expires_at: Long = 0,
        val refresh_expires_at: Long = 0,
        val renew_at: Long = 0
    )

    private val handler = Handler(Looper.getMainLooper())

    private fun activityOf(context: Context): Activity? {
        var ctx = context
        var p: Context? = context
        while (p is ContextWrapper) {
            if (p is Activity) {
                ctx = p
                break
            }
            p = p.baseContext
        }
        return ctx as? Activity
    }

    private fun saveSession(raw: String): Boolean {
        return try {
            val session = parseJson<WebSession>(raw)
            val access = session.access_token?.takeIf { it.isNotBlank() } ?: return false
            val refresh = session.refresh_token?.takeIf { it.isNotBlank() } ?: return false
            val sessionId = session.session_id?.takeIf { it.isNotBlank() } ?: return false
            val userId = session.user_id?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: return false
            val stored = AnimeInWebSession(
                userId = userId,
                accessToken = access,
                refreshToken = refresh,
                sessionId = sessionId,
                accessExpiresAt = session.access_expires_at,
                refreshExpiresAt = session.refresh_expires_at,
                renewAt = session.renew_at
            )
            AnimeInWebAuth.storeRaw(stored)
            true
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "session parse failed: ${e.message}")
            false
        }
    }

    private fun clearStoredSession(view: WebView) {
        view.evaluateJavascript(
            "try{localStorage.removeItem('auth_session_v2');" +
                "localStorage.removeItem('auth_pref_v1');}catch(e){}", null
        )
    }

    fun clearSiteStorage(context: Context) {
        handler.post {
            try {
                val activity = com.lagradost.cloudstream3.CommonActivity.activity
                val view = WebView(activity ?: context)
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        clearStoredSession(view)
                        view.postDelayed({ view.destroy() }, 400L)
                    }
                }
                view.loadUrl("https://animeinweb.com/login")
            } catch (e: Exception) {
                Log.d("AnimeInWeb", "storage clear failed: ${e.message}")
            }
        }
    }

    fun show(context: Context, onComplete: (Boolean) -> Unit) {
        val activity = activityOf(context) ?: run {
            onComplete(false)
            return
        }
        activity.runOnUiThread {
            try {
                open(activity, onComplete)
            } catch (e: Exception) {
                Log.d("AnimeInWeb", "login window failed: ${e.message}")
                onComplete(false)
            }
        }
    }

    private fun open(activity: Activity, onComplete: (Boolean) -> Unit) {
        val done = BooleanArray(1)
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
        }
        val root = FrameLayout(activity).apply { setBackgroundColor(Color.rgb(7, 7, 9)) }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 40, 16, 12)
            setBackgroundColor(Color.rgb(10, 10, 12))
        }
        bar.addView(TextView(activity).apply {
            text = "Sign in with Google"
            setTextColor(Color.WHITE)
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(TextView(activity).apply {
            text = "CLOSE"
            setTextColor(Color.rgb(152, 152, 159))
            textSize = 12f
            letterSpacing = 0.14f
            setPadding(16, 12, 16, 12)
            setOnClickListener {
                if (done[0]) return@setOnClickListener
                done[0] = true
                dialog.dismiss()
                onComplete(false)
            }
        })
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val webView = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.mediaPlaybackRequiresUserGesture = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        }
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        var popupDialog: Dialog? = null

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val popup = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.setSupportMultipleWindows(true)
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = WebViewClient()
                    webChromeClient = object : WebChromeClient() {
                        override fun onCloseWindow(window: WebView) {
                            popupDialog?.dismiss()
                            popupDialog = null
                        }
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = popup
                resultMsg.sendToTarget()
                popupDialog = Dialog(activity).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    setContentView(popup)
                    window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setOnDismissListener {
                        popup.destroy()
                        popupDialog = null
                    }
                    show()
                }
                return true
            }
        }

        val poll = object : Runnable {
            override fun run() {
                if (done[0]) return
                webView.evaluateJavascript(
                    "(function(){try{return localStorage.getItem('auth_session_v2')}catch(e){return null}})()"
                ) { value ->
                    if (done[0]) return@evaluateJavascript
                    val json = try {
                        parseJson<String>(value)
                    } catch (e: Exception) {
                        Log.d("AnimeInWeb", "session response unreadable: ${e.message}")
                        null
                    }?.trim()
                    if (!json.isNullOrEmpty() && json.startsWith("{") && json.contains("access_token")) {
                        done[0] = true
                        val ok = saveSession(json)
                        dialog.dismiss()
                        onComplete(ok)
                        return@evaluateJavascript
                    }
                    handler.postDelayed(this, 650L)
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                return false
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                clearStoredSession(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("https://animeinweb.com") &&
                    !url.contains("/login") && !url.contains("/cdn-cgi/")
                ) {
                    clearStoredSession(view)
                    view.loadUrl("https://animeinweb.com/login")
                    return
                }
                handler.removeCallbacks(poll)
                handler.postDelayed(poll, 700L)
            }
        }

        dialog.setContentView(root)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        dialog.setOnDismissListener {
            handler.removeCallbacks(poll)
            webView.destroy()
            popupDialog?.dismiss()
            if (!done[0]) {
                done[0] = true
                onComplete(false)
            }
        }
        dialog.show()
        webView.loadUrl("https://animeinweb.com/login")

        handler.postDelayed({
            if (!done[0]) {
                done[0] = true
                dialog.dismiss()
                onComplete(false)
            }
        }, 180_000L)
    }
}
