package com.moviesmod

import android.R
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONTokener
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class CeoSolverResult(
    val finalUrl: String,
    val cookies: String?,
    val userAgent: String?,
    // Full page HTML rendered by the WebView when captureHtml was requested.
    val html: String? = null
)

/**
 * Solves moviesmod.ceo's Cloudflare challenge inside a real, attached (off-screen) WebView.
 *
 * CloudStream's built-in CloudflareKiller uses an unattached WebView and only handles
 * non-interactive JS challenges; moviesmod.ceo regularly serves an interactive Turnstile widget
 * ("Verify you are human"). This solver renders the challenge in an attached WebView, taps the
 * Turnstile checkbox when one is shown, and waits until the real page (not a challenge page)
 * has loaded so the refreshed cf_clearance is stored in CookieManager.
 */
object CeoSolver {
    private const val TAG = "MoviesModCeoSolver"
    private const val POLL_MS = 1_000L
    private const val CLICK_RETRY_MS = 2_600L

    private fun looksLikeChallenge(title: String?, url: String?): Boolean {
        val t = title.orEmpty().trim().lowercase()
        val u = url.orEmpty().lowercase()
        if (u.contains("/cdn-cgi/challenge-platform") || u.contains("challenges.cloudflare.com")) return true
        if (t.isBlank()) return true
        return t.contains("just a moment") || t.contains("attention required") ||
            t.contains("checking your browser") || t.contains("verify you are human") ||
            t.contains("لحظة") || t.contains("التحقق") || t.contains("تحقق")
    }

    // Finds the Turnstile iframe and returns the click point of its checkbox in CSS pixels.
    private val CLICK_JS = """
        (function(){
            try {
                var el = document.querySelector('iframe[src*="challenges.cloudflare.com"]');
                if (!el) el = document.querySelector('#challenge-stage iframe, .cf-turnstile iframe, #cf-turnstile iframe, #challenge-form iframe');
                if (!el) return "NO_BOX";
                var r = el.getBoundingClientRect();
                if (r.width <= 0 || r.height <= 0) return "NO_BOX";
                var x = r.left + Math.min(36, Math.max(18, r.height * 0.5));
                var y = r.top + r.height / 2;
                return x + "," + y;
            } catch (e) { return "ERROR"; }
        })();
    """.trimIndent()

    private const val HTML_JS =
        "(function(){try{return document.documentElement.outerHTML;}catch(e){return null;}})()"

    // evaluateJavascript hands back a JSON-encoded value; decode it to the raw HTML string.
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    suspend fun solve(
        activity: Activity?,
        initialUrl: String,
        timeoutMs: Long = 35_000L,
        captureHtml: Boolean = false
    ): CeoSolverResult? {
        if (activity == null || activity.isFinishing) return null
        return suspendCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            main.post {
                val rootView = runCatching { activity.findViewById<ViewGroup>(R.id.content) }.getOrNull()
                if (rootView == null) {
                    cont.resume(null)
                    return@post
                }
                val cookieManager = CookieManager.getInstance()
                runCatching { cookieManager.setAcceptCookie(true) }
                val webView = WebView(activity)
                webView.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                webView.alpha = 0.01f
                webView.translationX = 10000f
                webView.translationY = 10000f
                webView.isFocusable = false
                webView.isFocusableInTouchMode = false
                webView.isClickable = false
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                runCatching { cookieManager.setAcceptThirdPartyCookies(webView, true) }
                // Keep the WebView's default user agent: cf_clearance is bound to it.
                val userAgent = runCatching { webView.settings.userAgentString }.getOrNull()
                val density = activity.resources.displayMetrics.density

                var finished = false
                var polling = false
                var lastClickAt = 0L

                fun complete(reason: String, html: String?) {
                    val finalUrl = runCatching { webView.url }.getOrNull() ?: initialUrl
                    val cookies = runCatching {
                        cookieManager.flush()
                        cookieManager.getCookie(finalUrl) ?: cookieManager.getCookie(initialUrl)
                    }.getOrNull()
                    Log.i(TAG, "solver finished ($reason): $finalUrl cookies=${!cookies.isNullOrBlank()} html=${html?.length ?: 0}")
                    main.removeCallbacksAndMessages(null)
                    runCatching {
                        rootView.removeView(webView)
                        webView.stopLoading()
                        webView.destroy()
                    }
                    cont.resume(CeoSolverResult(finalUrl, cookies, userAgent, html))
                }

                fun finish(reason: String) {
                    if (finished) return
                    finished = true
                    main.removeCallbacksAndMessages(null)
                    if (!captureHtml) {
                        complete(reason, null)
                        return
                    }
                    // Read the final DOM before tearing the WebView down; some pages (the /search/
                    // results) are only reachable inside the WebView that solved the challenge.
                    var done = false
                    val fallback = Runnable {
                        if (!done) {
                            done = true
                            complete(reason, null)
                        }
                    }
                    main.postDelayed(fallback, 2_000L)
                    runCatching {
                        webView.evaluateJavascript(HTML_JS) { raw ->
                            main.post {
                                if (done) return@post
                                done = true
                                main.removeCallbacks(fallback)
                                complete(reason, decodeJsString(raw))
                            }
                        }
                    }.onFailure {
                        if (!done) {
                            done = true
                            main.removeCallbacks(fallback)
                            complete(reason, null)
                        }
                    }
                }

                fun tap(x: Float, y: Float) {
                    val px = x * density
                    val py = y * density
                    val downTime = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                    runCatching { webView.dispatchTouchEvent(down) }
                    down.recycle()
                    main.postDelayed({
                        if (finished) return@postDelayed
                        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, px, py, 0)
                        runCatching { webView.dispatchTouchEvent(up) }
                        up.recycle()
                    }, 70L)
                }

                fun poll() {
                    if (finished) return
                    val url = runCatching { webView.url }.getOrNull()
                    val title = runCatching { webView.title }.getOrNull()
                    val progress = runCatching { webView.progress }.getOrNull() ?: 0
                    val challenge = looksLikeChallenge(title, url)
                    if (!challenge && progress >= 100) {
                        // Real page reached; give it a moment to settle before reading the cookies.
                        main.postDelayed({ finish("page loaded") }, 700L)
                        return
                    }
                    val now = SystemClock.uptimeMillis()
                    if (challenge && now - lastClickAt >= CLICK_RETRY_MS) {
                        lastClickAt = now
                        runCatching {
                            webView.evaluateJavascript(CLICK_JS) { raw ->
                                val clean = raw?.trim()?.removeSurrounding("\"")
                                if (!clean.isNullOrBlank() && clean != "NO_BOX" && clean != "ERROR" && clean != "null") {
                                    val parts = clean.split(",")
                                    val x = parts.getOrNull(0)?.toFloatOrNull()
                                    val y = parts.getOrNull(1)?.toFloatOrNull()
                                    if (x != null && y != null) tap(x, y)
                                }
                            }
                        }
                    }
                    main.postDelayed({ poll() }, POLL_MS)
                }

                fun startPolling() {
                    if (polling || finished) return
                    polling = true
                    main.postDelayed({ poll() }, 600L)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        startPolling()
                    }
                }

                main.postDelayed({ finish("timeout") }, timeoutMs)
                runCatching {
                    rootView.addView(webView)
                    webView.loadUrl(initialUrl)
                    startPolling()
                }.onFailure { finish("load failed") }
            }
        }
    }
}
