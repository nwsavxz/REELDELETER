package com.nwsavxz.reeldeleter

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingFiles: ValueCallback<Array<Uri>>? = null

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            pendingFiles?.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            )
            pendingFiles = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Keep messages out of the recent-apps preview. Screenshots still work.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }

        webView = WebView(this)
        val root = FrameLayout(this)
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.page_background))
        root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        // Keep Instagram clear of the status bar, the gesture bar and the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }

        setUpWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(HOME)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            // Look like normal Chrome rather than an embedded web view.
            userAgentString = userAgentString.replace("; wv", "").replace("Version/4.0 ", "")
        }
        CookieManager.getInstance().setAcceptCookie(true)

        val script = buildFilterScript()
        val earlyInjection =
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (earlyInjection) {
            WebViewCompat.addDocumentStartJavaScript(
                webView, script, setOf("https://www.instagram.com", "https://instagram.com")
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = request.isForMainFrame && handleNavigation(view, request.url)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                // Form posts skip shouldOverrideUrlLoading, so check again here: with no
                // address bar, a page from another site must never show inside the app.
                val uri = url?.let(Uri::parse)
                if (uri != null && uri.scheme != "about" && !staysInside(uri)) {
                    view.stopLoading()
                    view.loadUrl(HOME)
                    return
                }
                if (!earlyInjection && isInstagram(url?.let(Uri::parse)?.host)) {
                    view.evaluateJavascript(script, null)
                }
            }

            // Android can kill the page's process to free memory: rebuild, don't crash.
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                recreate()
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                pendingFiles?.onReceiveValue(null)
                pendingFiles = callback
                return try {
                    filePicker.launch(params.createIntent())
                    true
                } catch (e: ActivityNotFoundException) {
                    pendingFiles = null
                    false
                }
            }
        }
    }

    /** Returns true when the app dealt with the link itself. */
    private fun handleNavigation(view: WebView, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        // Drops "open in the Instagram app" links such as instagram:// and intent://
        if (scheme != "https" && scheme != "http") return true

        val host = uri.host?.lowercase()
        if (host == "l.instagram.com") {
            uri.getQueryParameter("u")?.let { openOutside(Uri.parse(it)) }
            return true
        }
        if (staysInside(uri)) {
            if (!isInstagram(host)) return false
            if (!isReelPath(uri.path.orEmpty())) return false
            val from = view.url?.let(Uri::parse)
            val fromChat = isInstagram(from?.host) && from?.path.orEmpty().startsWith("/direct/")
            if (fromChat && SINGLE_REEL.matches(uri.path.orEmpty())) return false
            view.loadUrl(HOME)
            return true
        }
        openOutside(uri)
        return true
    }

    private fun openOutside(uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            // No browser installed: nothing to open it with.
        }
    }

    /** Encrypted Instagram pages only, plus Facebook because some logins pass through it. */
    private fun staysInside(uri: Uri): Boolean {
        val host = uri.host?.lowercase()
        return uri.scheme?.lowercase() == "https" &&
            (isInstagram(host) || host == "facebook.com" || host?.endsWith(".facebook.com") == true)
    }

    private fun isInstagram(host: String?) =
        host == "instagram.com" || host?.endsWith(".instagram.com") == true

    private fun isReelPath(path: String) = REEL_PATH.containsMatchIn(path)

    private fun buildFilterScript(): String {
        val config = JSONObject()
            .put("hideReelsTab", true)
            .put("blockReels", true)
            .put("allowDMReels", true) // a reel sent in a chat opens...
            .put("lockReelScroll", true) // ...but you can't swipe to the next one
            .put("hideExplore", false)
            .put("customCSS", "")
            .put("debug", false)
        val filter = assets.open("filter.js").bufferedReader().use { it.readText() }
        return "(function () {\nif (window.top !== window) return;\n" +
            "var RD_CONFIG = $config;\n$filter\n})();"
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        CookieManager.getInstance().flush() // so the login survives the app being killed
        super.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        const val HOME = "https://www.instagram.com/"
        val SINGLE_REEL = Regex("^/reels?/[^/]+/?$")
        val REEL_PATH = Regex("^/(reels?|[^/]+/reels?)(/|$)")
    }
}
