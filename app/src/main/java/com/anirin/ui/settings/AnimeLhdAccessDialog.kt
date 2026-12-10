package com.anirin.ui.settings

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anirin.data.remote.AnimeLhdAccess
import com.anirin.data.remote.CloudflareClearanceStore
import com.anirin.diagnostics.DiagnosticsLog
import com.anirin.diagnostics.WebViewProcessController
import com.anirin.ui.localization.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun AnimeLhdAccessDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pageLoaded by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Completa la verificación que solicite AnimeLHD y pulsa Comprobar acceso.") }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    Text("Verificar AnimeLHD", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Cerrar") }
                }
                Text(message, modifier = Modifier.padding(vertical = 8.dp))
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            com.anirin.security.configureRemoteWebSettings(settings)
                            settings.allowContentAccess = false
                            settings.setSupportMultipleWindows(false)
                            CookieManager.getInstance().setAcceptCookie(true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                                    request?.isForMainFrame == true && !allowed(request.url)

                                @Suppress("DEPRECATION")
                                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
                                    !allowed(Uri.parse(url.orEmpty()))

                                private fun allowed(uri: Uri): Boolean =
                                    uri.scheme == "https" && uri.host in setOf(AnimeLhdAccess.HOST, "animelatinohd.com")

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    pageLoaded = false
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    pageLoaded = allowed(Uri.parse(url.orEmpty()))
                                }

                                @android.annotation.TargetApi(Build.VERSION_CODES.O)
                                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                    pageLoaded = false
                                    message = "El navegador se cerró. Cierra esta ventana y vuelve a intentarlo."
                                    return true
                                }
                            }
                            WebViewProcessController.register(this, "animelhd-manual-access")
                            loadUrl(AnimeLhdAccess.URL)
                        }
                    },
                    onRelease = { view ->
                        view.stopLoading()
                        view.webViewClient = WebViewClient()
                        view.settings.javaScriptEnabled = false
                        CookieManager.getInstance().flush()
                        WebViewProcessController.release(view, "animelhd-manual-access")
                        view.destroy()
                    },
                )
                Button(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    enabled = pageLoaded && !checking,
                    onClick = {
                        if (verified) {
                            onDismiss()
                        } else {
                            checking = true
                            CloudflareClearanceStore.harvest(AnimeLhdAccess.URL, AnimeLhdAccess.HOST)
                            scope.launch {
                                try {
                                    AnimeLhdAccess.verify()
                                    verified = true
                                    message = "Acceso confirmado desde AniRin. Vuelve a abrir el título para consultar sus proveedores."
                                    DiagnosticsLog.event("AnimeLHD manual catalogue access confirmed")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    message = failure.message ?: "No se pudo comprobar el acceso. Vuelve a intentarlo."
                                    DiagnosticsLog.throwable("AnimeLHD manual access check failed", failure)
                                } finally {
                                    checking = false
                                }
                            }
                        }
                    },
                ) {
                    Text(if (checking) "Comprobando…" else if (verified) "Listo" else "Comprobar acceso")
                }
            }
        }
    }
}
