package com.miloandroid

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * L'interface de Milō, plein écran, avec ce que Milo-iOS a appris :
 * sondage du backend avant d'afficher la page, écran d'erreur, reconnexion
 * automatique, retour d'arrière-plan sans rechargement inutile, `window.open`
 * vers le navigateur et boutons de volume qui règlent Milō.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var root: View
    private lateinit var topStrip: View
    private lateinit var bottomStrip: View
    private lateinit var webView: WebView
    private lateinit var errorView: View
    private lateinit var reconnectingOverlay: View
    private lateinit var volumeKeys: MiloVolumeKeys

    private var isConnected = false
        set(value) {
            if (field == value) return
            field = value
            // Hors de la maison, capturer les boutons les rendrait muets.
            volumeKeys.enabled = value
            scheduleConnectivityCheck()
            updateStatusBarIcons()
        }

    /** Le contenu qui passe sous la barre d'état est-il sombre ? Mesuré sur le rendu, pas déduit du thème. */
    private var contentUnderStatusBarIsDark = false
        set(value) {
            if (field == value) return
            field = value
            updateStatusBarIcons()
        }

    /**
     * Vrai dès qu'une première navigation a abouti ou échoué : avant, le retour
     * au premier plan (qui suit aussitôt `onCreate`) n'a rien à recharger.
     */
    private var hasCompletedFirstLoad = false

    /** Moment du passage en arrière-plan, pour juger si la page mérite un rechargement. */
    private var backgroundedAt: Long? = null

    /** Navigation en cours, pour ne pas couper un chargement seulement lent. */
    private var isLoading = false
    private var navigationStartedAt = 0L

    /** Vrai si la navigation principale en cours a échoué (la WebView affiche alors sa propre erreur). */
    private var mainFrameFailed = false

    private var connectivityJob: Job? = null
    private var pollInterval = 0L
    private var initialErrorJob: Job? = null
    private var statusBarHeight = 0
    private var systemBarInsets = Insets.NONE

    /**
     * Les marges système que la page ne voit pas dans `env(safe-area-inset-*)`.
     * Une WebView ancienne n'en transmet qu'une partie : WebView 124 sur
     * Android 15 donne le haut (la découpe de la caméra) mais 0 en bas, et le
     * dock de Milō passait sous la barre de navigation. L'app décale alors la
     * WebView de ces bords-là seulement, et colore la bande dégagée comme la
     * page à ce bord. Une WebView récente transmet tout : rien ne bouge.
     */
    private var pageMissingInsets = Insets.NONE
        set(value) {
            if (field == value) return
            field = value
            applyPageMissingInsets()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Barres système transparentes ; la couleur des icônes suit le contenu (voir `updateStatusBarIcons`).
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        topStrip = findViewById(R.id.top_strip)
        bottomStrip = findViewById(R.id.bottom_strip)
        webView = findViewById(R.id.webview)
        errorView = findViewById(R.id.error_view)
        reconnectingOverlay = findViewById(R.id.reconnecting_overlay)
        volumeKeys = MiloVolumeKeys(this)

        // Les insets ne sont pas consommés : la WebView les reçoit et les
        // expose à la page par `env(safe-area-inset-*)`.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            systemBarInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            statusBarHeight = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            // Rotation, barre de navigation qui change : la page voit-elle les nouvelles marges ?
            measurePageInsets()
            ViewCompat.onApplyWindowInsets(view, insets)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // Le frontend reconnaît l'app à ce préfixe (`isPhone`, frontend/src/utils/phone.js).
            userAgentString = USER_AGENT
            // `window.open` après un `await` (connexion Qobuz) : voir `onCreateWindow`.
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
        }
        webView.addJavascriptInterface(PageBridge(), "MiloAndroid")
        webView.webViewClient = MiloWebViewClient()
        webView.webChromeClient = MiloChromeClient()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isConnected && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    // Comme le bouton d'accueil : l'app garde sa page, au lieu
                    // de la recharger depuis zéro au prochain lancement.
                    moveTaskToBack(true)
                }
            }
        })

        tryConnectToMilo()

        // L'erreur après 2,5 s seulement : un Milō qui répond vite ne la montre jamais.
        initialErrorJob = lifecycleScope.launch {
            delay(INITIAL_ERROR_DELAY_MS)
            if (!isConnected) fade(errorView, visible = true)
        }
    }

    override fun onStart() {
        super.onStart()
        // Le lecteur de l'écran verrouillé ne peut ouvrir sa carte que l'app visible.
        MiloPlaybackService.appVisible.value = true
        MiloPlaybackService.start(this)
        handleReturnFromBackground()
        scheduleConnectivityCheck(force = true)
    }

    override fun onStop() {
        super.onStop()
        MiloPlaybackService.appVisible.value = false
        connectivityJob?.cancel()
        connectivityJob = null
        backgroundedAt = SystemClock.elapsedRealtime()
        // Le réseau a pu changer pendant l'absence : les boutons attendent le sondage.
        volumeKeys.enabled = false
        reconnectingOverlay.animate().cancel()
        reconnectingOverlay.alpha = 1f
        reconnectingOverlay.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        volumeKeys.handle(event) || super.dispatchKeyEvent(event)

    // MARK: - Connexion

    private fun tryConnectToMilo() {
        navigationStartedAt = SystemClock.elapsedRealtime()
        webView.loadUrl(MiloApi.BASE_URL)
    }

    private fun handleReturnFromBackground() {
        // Lancement à froid : le chargement lancé par `onCreate` est déjà en route.
        if (!hasCompletedFirstLoad) return

        val awayFor = backgroundedAt?.let { SystemClock.elapsedRealtime() - it } ?: Long.MAX_VALUE
        backgroundedAt = null

        // Absence courte et page toujours affichée : la recharger ferait
        // repartir l'interface de zéro (vue courante, défilement) pour rien.
        if (isConnected && awayFor < RELOAD_AFTER_BACKGROUND_MS) {
            fade(reconnectingOverlay, visible = false)
        } else {
            tryConnectToMilo()
        }
        // `onStart` lance aussitôt un sondage : c'est lui qui retire l'overlay
        // si Milō ne répond plus.
    }

    /** (Re)lance le sondage de Milō à la cadence de l'état courant ; le premier passage est immédiat si [force]. */
    private fun scheduleConnectivityCheck(force: Boolean = false) {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        val interval = if (isConnected) CONNECTED_POLL_MS else DISCONNECTED_POLL_MS
        if (!force && connectivityJob?.isActive == true && interval == pollInterval) return
        connectivityJob?.cancel()
        pollInterval = interval
        connectivityJob = lifecycleScope.launch {
            if (force) checkMiloAndConnect()
            while (true) {
                delay(interval)
                checkMiloAndConnect()
            }
        }
    }

    private suspend fun checkMiloAndConnect() {
        val probe = MiloApi.probe()

        // Page affichée et Milō qui répond : de retour d'arrière-plan, c'est
        // ce qui rend les boutons à Milō.
        if (probe == MiloProbe.READY && isConnected) volumeKeys.enabled = true

        if (probe == MiloProbe.READY && !isConnected) {
            // Pas pendant une navigation en vol : la relancer l'annulerait, et
            // le chargement repartirait à chaque sondage.
            if (!isLoading) tryConnectToMilo()
        } else if (probe == MiloProbe.UNREACHABLE || (probe == MiloProbe.STARTING && !isConnected)) {
            // Un backend qui redémarre sous une page affichée ne compte pas :
            // la page gère elle-même sa reconnexion.
            isConnected = false
            showMiloUnavailable()
        }
    }

    /** Milō absent : l'erreur, sans attendre une navigation qui peut traîner une minute sur `milo.local`. */
    private fun showMiloUnavailable() {
        MiloWidget.noteReachable(this, reachable = false)
        if (isLoading && SystemClock.elapsedRealtime() - navigationStartedAt > STALE_NAVIGATION_MS) {
            webView.stopLoading()
            isLoading = false
        }
        hasCompletedFirstLoad = true
        initialErrorJob?.cancel()
        showErrorView()
    }

    private fun showErrorView() {
        fade(reconnectingOverlay, visible = false)
        fade(errorView, visible = true)
        fade(webView, visible = false, keepVisibility = true)
    }

    private fun revealMilo() {
        MiloWidget.noteReachable(this, reachable = true)
        isConnected = true
        volumeKeys.enabled = true
        initialErrorJob?.cancel()

        webView.evaluateJavascript(PAGE_SETUP_SCRIPT, null)
        measurePageInsets()
        sampleContentUnderStatusBar()

        lifecycleScope.launch { MiloApi.syncVolumeStep(this@MainActivity) }

        fade(errorView, visible = false)
        fade(reconnectingOverlay, visible = false)
        fade(webView, visible = true, keepVisibility = true)
    }

    private fun onMainFrameFailed() {
        hasCompletedFirstLoad = true
        // Sans cette remise à zéro, le sondage ne retenterait jamais : il ne
        // recharge que quand `isConnected` est faux.
        isConnected = false
        showErrorView()
    }

    // MARK: - WebView

    private inner class MiloWebViewClient : WebViewClient() {

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            isLoading = true
            mainFrameFailed = false
        }

        override fun onPageFinished(view: WebView, url: String?) {
            isLoading = false
            if (mainFrameFailed) return
            hasCompletedFirstLoad = true

            // Une page chargée ne prouve pas que Milō soit prêt : nginx la sert
            // avant que le backend ne réponde. On la garde cachée, et le sondage
            // la recharge dès que le backend répond.
            lifecycleScope.launch {
                if (MiloApi.probe() == MiloProbe.READY) {
                    revealMilo()
                } else {
                    isConnected = false
                    showErrorView()
                }
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            mainFrameFailed = true
            onMainFrameFailed()
        }
    }

    private inner class MiloChromeClient : WebChromeClient() {

        /**
         * `window.open` venu de la page (ex. la connexion au compte Qobuz) : la
         * page s'ouvre dans le navigateur plutôt que dans la WebView, qui
         * perdrait l'interface de Milō. L'URL n'est connue qu'une fois la
         * fenêtre créée : une WebView jetable la reçoit et la transmet.
         */
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            val popup = WebView(this@MainActivity)
            popup.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    openInBrowser(request.url)
                    view.destroy()
                    return true
                }
            }
            (resultMsg.obj as WebView.WebViewTransport).webView = popup
            resultMsg.sendToTarget()
            return true
        }
    }

    /** Du web seulement : un `tel:` ou le schéma d'une autre app partirait sans qu'on ait touché quoi que ce soit. */
    private fun openInBrowser(uri: Uri) {
        if (uri.scheme?.lowercase() !in listOf("http", "https")) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
        }
    }

    /** Appelée par la page (voir `PAGE_SETUP_SCRIPT`) quand ce qui passe sous la barre d'état a pu changer. */
    private inner class PageBridge {
        @JavascriptInterface
        fun contentChanged() {
            runOnUiThread { sampleContentUnderStatusBar() }
        }
    }

    // MARK: - Marges système

    /** Compare ce que la page voit de chaque marge à la marge réelle ; décale la WebView des bords manquants. */
    private fun measurePageInsets() {
        if (!isConnected) return
        webView.evaluateJavascript(SAFE_AREA_SCRIPT) { result ->
            val seen = result?.trim('"')?.split(',')?.mapNotNull { it.toFloatOrNull() } ?: return@evaluateJavascript
            if (seen.size != 4) return@evaluateJavascript
            val density = resources.displayMetrics.density
            val margins = pageMissingInsets
            // Un bord déjà décalé ne déborde plus : la page y voit 0, à juste titre.
            fun missing(seenCss: Float, system: Int, applied: Int) =
                if (applied > 0 || seenCss * density + 2 < system) system else 0
            pageMissingInsets = Insets.of(
                missing(seen[0], systemBarInsets.left, margins.left),
                missing(seen[1], systemBarInsets.top, margins.top),
                missing(seen[2], systemBarInsets.right, margins.right),
                missing(seen[3], systemBarInsets.bottom, margins.bottom),
            )
            sampleContentUnderStatusBar()
        }
    }

    private fun applyPageMissingInsets() {
        val m = pageMissingInsets
        (webView.layoutParams as FrameLayout.LayoutParams).let {
            it.setMargins(m.left, m.top, m.right, m.bottom)
            webView.layoutParams = it
        }
        for ((strip, height) in listOf(topStrip to m.top, bottomStrip to m.bottom)) {
            strip.layoutParams = strip.layoutParams.also { it.height = height }
            strip.visibility = if (height > 0) View.VISIBLE else View.GONE
        }
    }

    // MARK: - Barre d'état

    private fun updateStatusBarIcons() {
        // Hors page (erreur, logo de reconnexion), le fond est clair.
        val lightContent = isConnected && contentUnderStatusBarIsDark
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !lightContent
    }

    /**
     * Mesure la luminance du rendu sous la barre d'état, sur une vignette de
     * quelques pixels. L'écart entre les deux seuils évite que les icônes
     * clignotent sur un contenu de luminance moyenne. En repli, les bandes
     * dégagées prennent la couleur de la page à leur bord.
     */
    private fun sampleContentUnderStatusBar() {
        val height = statusBarHeight
        if (!isConnected || height <= 0 || root.width <= 0) return
        val m = pageMissingInsets

        // Bande en repli : la barre d'état surplombe une bande vide, on lit la page juste dessous.
        val statusRect = if (m.top > 0) Rect(0, m.top, root.width, m.top + SAMPLE_STRIP_PX) else Rect(0, 0, root.width, height)
        sampleColor(statusRect) { color, luminance ->
            if (m.top > 0) topStrip.setBackgroundColor(color)
            if (contentUnderStatusBarIsDark) {
                if (luminance > 0.55) contentUnderStatusBarIsDark = false
            } else if (luminance < 0.4) {
                contentUnderStatusBarIsDark = true
            }
        }
        if (m.bottom > 0) {
            val bottom = root.height - m.bottom
            sampleColor(Rect(0, bottom - SAMPLE_STRIP_PX, root.width, bottom)) { color, luminance ->
                bottomStrip.setBackgroundColor(color)
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = luminance > 0.5
            }
        }
    }

    /** Couleur moyenne et luminance d'une zone de la fenêtre, lues sur une vignette de 8 × 2 pixels. */
    private fun sampleColor(rect: Rect, onResult: (color: Int, luminance: Double) -> Unit) {
        if (rect.isEmpty) return
        // Fenêtre cachée (arrière-plan, écran verrouillé) : plus de surface à
        // lire, et PixelCopy lève une exception au lieu d'échouer. La page
        // signale pourtant ses changements — la barre de volume d'un cran
        // donné écran verrouillé, par exemple — : on lira au retour.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val bitmap = Bitmap.createBitmap(8, 2, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(window, rect, bitmap, { result -> onCopied(bitmap, result, onResult) }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            // La surface a disparu entre le test et la copie.
            bitmap.recycle()
        }
    }

    private fun onCopied(bitmap: Bitmap, result: Int, onResult: (color: Int, luminance: Double) -> Unit) {
        if (result != PixelCopy.SUCCESS) {
            bitmap.recycle()
            return
        }
        var red = 0; var green = 0; var blue = 0
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            red += Color.red(p); green += Color.green(p); blue += Color.blue(p)
        }
        val count = bitmap.width * bitmap.height
        bitmap.recycle()
        val (r, g, b) = Triple(red / count, green / count, blue / count)
        onResult(Color.rgb(r, g, b), (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255)
    }

    // MARK: - Animations

    /**
     * Fondu de 0,3 s. Une vue masquée passe en `GONE` pour ne pas intercepter
     * les touchers, sauf la WebView ([keepVisibility]), qui doit continuer de
     * se dessiner pour se charger.
     */
    private fun fade(view: View, visible: Boolean, keepVisibility: Boolean = false) {
        view.animate().cancel()
        if (visible) {
            view.visibility = View.VISIBLE
            view.animate().alpha(1f).setDuration(FADE_MS).start()
        } else {
            view.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
                if (!keepVisibility) view.visibility = View.GONE
            }.start()
        }
    }

    private companion object {
        const val USER_AGENT = "Milo-Android-App/1.0"

        const val FADE_MS = 300L
        const val INITIAL_ERROR_DELAY_MS = 2_500L

        /** Cadence du sondage : espacée quand tout va bien, serrée quand on attend le retour de Milō. */
        const val CONNECTED_POLL_MS = 15_000L
        const val DISCONNECTED_POLL_MS = 3_000L

        /** En deçà, la page est réputée encore valide au retour d'arrière-plan. */
        const val RELOAD_AFTER_BACKGROUND_MS = 30_000L

        /** Au-delà, une navigation en vol est arrêtée quand Milō ne répond plus. */
        const val STALE_NAVIGATION_MS = 8_000L

        /** Hauteur de page lue au bord d'une bande dégagée, en repli. */
        const val SAMPLE_STRIP_PX = 6

        /** `env(safe-area-inset-*)` tel que la page le voit, en pixels CSS : « gauche,haut,droite,bas ». */
        const val SAFE_AREA_SCRIPT = """
            (() => ['left', 'top', 'right', 'bottom'].map((side) => {
              const probe = document.createElement('div');
              probe.style.cssText = 'position:fixed;top:0;visibility:hidden;height:env(safe-area-inset-' + side + ',0px)';
              document.body.appendChild(probe);
              const size = probe.getBoundingClientRect().height;
              probe.remove();
              return size;
            }).join(','))()
        """

        /**
         * Injecté à chaque affichage de la page, une seule fois par document :
         *  - la classe `android-app` sur `<body>` ;
         *  - le flou progressif sous la barre d'état, repris de Milo-iOS :
         *    trois couches de `backdrop-filter` de rayon croissant, chacune
         *    masquée plus près du haut, transparentes aux touchers. Un fond uni
         *    flouté reste identique : l'effet n'apparaît que sous du contenu ;
         *  - un guetteur qui prévient l'app (150 ms au plus souvent) quand ce qui
         *    passe sous la barre d'état a pu changer : défilement, vue qui
         *    s'ouvre, fin de transition. Les textes qui changent chaque seconde
         *    (temps écoulé) ne comptent pas.
         */
        val PAGE_SETUP_SCRIPT = """
            (() => {
              document.body.classList.add('android-app');
              if (document.getElementById('android-status-bar-blur')) return;

              const style = document.createElement('style');
              style.textContent = `
                #android-status-bar-blur {
                  position: fixed; top: 0; left: 0; right: 0;
                  height: env(safe-area-inset-top, 0px);
                  pointer-events: none; z-index: 2147483646;
                }
                #android-status-bar-blur > div { position: absolute; inset: 0; }
                #android-status-bar-blur > div:nth-child(1) {
                  backdrop-filter: blur(2px);
                  mask-image: linear-gradient(to bottom, #000 40%, transparent 100%);
                }
                #android-status-bar-blur > div:nth-child(2) {
                  backdrop-filter: blur(6px);
                  mask-image: linear-gradient(to bottom, #000 20%, transparent 70%);
                }
                #android-status-bar-blur > div:nth-child(3) {
                  backdrop-filter: blur(12px);
                  mask-image: linear-gradient(to bottom, #000 0%, transparent 45%);
                }`;
              document.head.appendChild(style);
              const blur = document.createElement('div');
              blur.id = 'android-status-bar-blur';
              blur.setAttribute('aria-hidden', 'true');
              for (let i = 0; i < 3; i++) blur.appendChild(document.createElement('div'));
              document.body.appendChild(blur);

              let pending = false;
              const ping = () => {
                if (pending) return;
                pending = true;
                setTimeout(() => { pending = false; MiloAndroid.contentChanged(); }, 150);
              };
              document.addEventListener('scroll', ping, { capture: true, passive: true });
              document.addEventListener('transitionend', ping, true);
              document.addEventListener('animationend', ping, true);
              const isElement = (node) => node.nodeType === Node.ELEMENT_NODE;
              new MutationObserver((records) => {
                if (records.some((r) => r.type === 'attributes'
                    || [...r.addedNodes].some(isElement) || [...r.removedNodes].some(isElement))) ping();
              }).observe(document.documentElement,
                { subtree: true, childList: true, attributes: true, attributeFilter: ['class'] });
            })();
        """.trimIndent()
    }
}
