package com.ascan.ascanagent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Message
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.CookieManager
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ascan.ascanagent.data.AppConfig

/**
 * Anuncios Adsterra na Home — aparecem para TODOS os ativados
 * (a Home so existe com licenca ativa). As tags sao servidas pelo
 * servidor em /ads/banner e /ads/social, entao trocam sem APK novo.
 *
 * Clique no anuncio abre o anunciante no NAVEGADOR EXTERNO (Chrome),
 * nunca dentro do espacinho do banner (era o bug: pagina carregava
 * dentro da WebView de 50dp e ficava branco).
 */
private fun openExternal(ctx: Context, url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val uri = try { Uri.parse(url) } catch (_: Exception) { return false }
    if (uri.scheme != "http" && uri.scheme != "https") return false
    // So a pagina do anuncio no NOSSO servidor fica na WebView.
    // Qualquer outro host (anunciante/redirect) abre fora, mesmo se
    // o caminho dele comecar com /ads/.
    val ownHost = try { Uri.parse(AppConfig.SERVER_BASE).host } catch (_: Exception) { null }
    if (uri.host.equals(ownHost, ignoreCase = true) && uri.path?.startsWith("/ads/") == true) return false
    return try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun adWebView(ctx: Context, path: String): WebView {
    return WebView(ctx).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadsImagesAutomatically = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return openExternal(ctx, request?.url?.toString())
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return openExternal(ctx, url)
            }
        }
        webChromeClient = object : WebChromeClient() {
            // Anuncio com target=_blank: captura a URL da nova janela
            // e abre no navegador externo em vez de criar janela morta.
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
            ): Boolean {
                // Atalho pelo hit-test SO para link de texto: nesse tipo o
                // extra e o href. Para imagem com link
                // (SRC_IMAGE_ANCHOR_TYPE) o extra e o SRC DA IMAGEM, nao o
                // destino — abrir ele mandava o usuario para a imagem
                // estatica do criativo em vez da pagina do anunciante
                // (Botan, 2026-12-14). Imagem com link cai no popup abaixo,
                // que recebe a navegacao real do clique (click-through).
                val hit = view?.hitTestResult
                val hitUrl = hit?.extra
                if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE &&
                    !hitUrl.isNullOrBlank() && hitUrl != "about:blank" && openExternal(ctx, hitUrl)
                ) {
                    return true
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(ctx)
                popup.settings.javaScriptEnabled = true
                popup.settings.domStorageEnabled = true
                CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
                var forwarded = false
                popup.webViewClient = object : WebViewClient() {
                    // A carga inicial da nova janela pode nao passar pelo
                    // shouldOverrideUrlLoading; onPageStarted garante que a
                    // URL real do clique (redirect do anunciante) abre fora.
                    override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        if (!forwarded && !url.isNullOrBlank() && url != "about:blank" && openExternal(ctx, url)) {
                            forwarded = true
                            v?.post { v.destroy() }
                        }
                    }

                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString()
                        if (!forwarded && !url.isNullOrBlank() && url != "about:blank") {
                            forwarded = true
                            openExternal(ctx, url)
                            v?.post { v.destroy() }
                        }
                        return true
                    }

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean {
                        if (!forwarded && !url.isNullOrBlank() && url != "about:blank") {
                            forwarded = true
                            openExternal(ctx, url)
                            v?.post { v.destroy() }
                        }
                        return true
                    }
                }
                transport.webView = popup
                resultMsg.sendToTarget()
                popup.postDelayed({ runCatching { popup.destroy() } }, 15_000)
                return true
            }
        }
        loadUrl(AppConfig.SERVER_BASE.trim().trimEnd('/') + path)
    }
}

@Composable
fun AdBanner() {
    Box(modifier = Modifier.fillMaxWidth().height(50.dp), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(50.dp),
            factory = { ctx -> adWebView(ctx, "/ads/banner") }
        )
    }
}

/**
 * Social Bar Adsterra: widget flutuante no canto inferior.
 * WebView transparente sobre a Home; clique abre fora (mesma regra).
 */
@Composable
fun SocialBar(modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier.size(width = 340.dp, height = 150.dp),
        factory = { ctx -> adWebView(ctx, "/ads/social") }
    )
}
