package com.ascan.ascanagent.ui

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ascan.ascanagent.data.AppConfig

/**
 * Banner Adsterra 320x50 na Home — aparece para TODOS os ativados
 * (a Home so existe com licenca ativa). A tag e servida pelo servidor
 * em /ads/banner, entao troca sem APK novo. Sem popunder/social bar.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AdBanner() {
    Box(modifier = Modifier.fillMaxWidth().height(50.dp), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(50.dp),
            factory = { ctx ->
                WebView(ctx).apply {
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.loadsImagesAutomatically = true
                    settings.mediaPlaybackRequiresUserGesture = true
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    loadUrl(AppConfig.SERVER_BASE.trim().trimEnd('/') + "/ads/banner")
                }
            }
        )
    }
}
