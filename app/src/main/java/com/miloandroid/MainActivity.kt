package com.miloandroid

import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val webView: WebView = findViewById(R.id.webview)

        // Configuration de la WebView
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Ajouter la classe CSS au body après chargement
                val script = "document.body.classList.add('android-app');"
                view?.evaluateJavascript(script, null)
            }
        }

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true

        // User Agent personnalisé pour identifier l'app Android
        webView.settings.userAgentString = "Milo-Android-App/1.0"

        // Charger votre URL
        webView.loadUrl("http://milo.local")
    }
}