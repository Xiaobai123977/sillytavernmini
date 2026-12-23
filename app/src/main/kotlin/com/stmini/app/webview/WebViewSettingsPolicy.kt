package com.stmini.app.webview

import android.annotation.SuppressLint
import android.webkit.WebSettings

internal data class WebViewSettingsPolicy(
    val allowFileAccess: Boolean = false,
    val allowContentAccess: Boolean = false,
    val allowFileAccessFromFileURLs: Boolean = false,
    val allowUniversalAccessFromFileURLs: Boolean = false,
    val mixedContentMode: Int = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW,
    val javaScriptCanOpenWindowsAutomatically: Boolean = false,
    val supportMultipleWindows: Boolean = false,
    val blockNetworkLoads: Boolean = false,
) {
    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION") // Set legacy flags explicitly on every supported API.
    fun applyTo(settings: WebSettings) = with(settings) {
        javaScriptEnabled = true
        domStorageEnabled = false
        setGeolocationEnabled(false)
        allowFileAccess = this@WebViewSettingsPolicy.allowFileAccess
        allowContentAccess = this@WebViewSettingsPolicy.allowContentAccess
        allowFileAccessFromFileURLs = this@WebViewSettingsPolicy.allowFileAccessFromFileURLs
        allowUniversalAccessFromFileURLs = this@WebViewSettingsPolicy.allowUniversalAccessFromFileURLs
        mixedContentMode = this@WebViewSettingsPolicy.mixedContentMode
        javaScriptCanOpenWindowsAutomatically = this@WebViewSettingsPolicy.javaScriptCanOpenWindowsAutomatically
        setSupportMultipleWindows(this@WebViewSettingsPolicy.supportMultipleWindows)
        blockNetworkLoads = this@WebViewSettingsPolicy.blockNetworkLoads
    }
}
