package io.github.wisleymoura.storagecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes

private const val GOOGLE = 2

/** A janela do app: mostra o painel que o próprio celular serve. */
class Atividade : Activity() {
    private lateinit var web: WebView
    private lateinit var moldura: FrameLayout
    private var cheia: View? = null
    private var sairDaCheia: WebChromeClient.CustomViewCallback? = null
    private val base = "http://127.0.0.1:${Servidor.PORTA}"
    private val espera = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(estado: Bundle?) {
        super.onCreate(estado)
        Servico.ligar(this)
        web = WebView(this).apply {
            setBackgroundColor(getColor(R.color.fundo))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true      // lembra qual visão estava aberta
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString += " " + Servidor.APP
            webViewClient = Paginas()
            addJavascriptInterface(Celular(), "Celular")      // só as páginas do próprio painel abrem aqui
            webChromeClient = Janelas()
        }
        moldura = FrameLayout(this).apply { setBackgroundColor(getColor(R.color.fundo)); addView(web) }
        setContentView(moldura)
        val abrir = { if (estado == null || web.restoreState(estado) == null) web.loadUrl(base) }
        // O fundo da página passa por trás das barras do Android; o conteúdo desvia delas e do teclado.
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            moldura.setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val teclado = i.getInsets(WindowInsets.Type.ime()).bottom
                if (cheia == null) {
                    v.setPadding(b.left, 0, b.right, teclado)
                    val d = resources.displayMetrics.density
                    val novas = (b.top / d).toInt() to if (teclado > 0) 0 else (b.bottom / d).toInt()
                    val primeira = web.url == null
                    if (novas != Servidor.bordas) {
                        Servidor.bordas = novas
                        web.evaluateJavascript("var r=document.documentElement.style;r.setProperty('--cima','${novas.first}px');r.setProperty('--baixo','${novas.second}px')", null)
                    }
                    if (primeira) abrir()
                } else v.setPadding(0, 0, 0, 0)
                WindowInsets.CONSUMED
            }
        } else abrir()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); web.saveState(b) }

    override fun onResume() {
        super.onResume()
        web.onResume()
        Servidor.conectarGoogle = { s -> runOnUiThread { google(s) } }
        espera.postDelayed(::pedirBateria, 1000)
    }

    override fun onPause() {
        espera.removeCallbacksAndMessages(null)
        web.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) Servidor.conectarGoogle = null
        web.destroy()
        super.onDestroy()
    }

    /** Sem esta permissão, o Android pode cortar a rede do app com a tela apagada. Pede quando a gravação liga. */
    @SuppressLint("BatteryLife")
    private fun pedirBateria() {
        if (isDestroyed) return
        val livre = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val prefs = getPreferences(MODE_PRIVATE)
        if (!livre && Motor.ligado && !prefs.getBoolean("bateria", false)) {
            prefs.edit().putBoolean("bateria", true).apply()
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: ActivityNotFoundException) { }
        } else if (!livre) espera.postDelayed(::pedirBateria, 2000)
    }

    // ------------------------------------------------- login do Google, na janela do próprio Android

    private var quemConecta: Sessao? = null

    private fun google(s: Sessao) {
        quemConecta = s
        Identity.getAuthorizationClient(this).authorize(Drive.pedido()).addOnCompleteListener { t ->
            if (isDestroyed) return@addOnCompleteListener
            try {
                val r = t.getResult(ApiException::class.java)
                if (r.hasResolution()) startIntentSenderForResult(r.pendingIntent!!.intentSender, GOOGLE, null, 0, 0, 0) else autorizou(r)
            } catch (x: Exception) { naoConectou(x) }
        }
    }

    @Deprecated("Mesmo motivo do onBackPressed.")
    override fun onActivityResult(pedido: Int, resultado: Int, dados: Intent?) {
        if (pedido != GOOGLE) return super.onActivityResult(pedido, resultado, dados)
        try { autorizou(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(dados)) } catch (x: Exception) { naoConectou(x) }
    }

    private fun autorizou(r: AuthorizationResult) {
        val acesso = r.accessToken ?: return aviso("erro" to "O Google não liberou o acesso ao Drive. Tente conectar de novo.")
        Thread { val a = Drive.concluir(acesso); runOnUiThread { aviso(a) } }.start()
    }

    private fun naoConectou(x: Exception) {
        val codigo = (x as? ApiException)?.statusCode
        Dados.log("login do Google: ${codigo ?: x.javaClass.simpleName} ${x.message}")
        aviso("erro" to when (codigo) {
            CommonStatusCodes.CANCELED, 12501 -> "A autorização foi cancelada no Google."
            CommonStatusCodes.NETWORK_ERROR -> "Não consegui falar com o Google. Confira a internet e tente de novo."
            CommonStatusCodes.API_NOT_CONNECTED, CommonStatusCodes.SERVICE_DISABLED -> "Este celular está sem o Google Play Services, que faz o login do Google."
            else -> "O Google não concluiu a conexão (código ${codigo ?: 0}). Tente de novo."
        })
    }

    private fun aviso(a: Pair<String, String>) {
        if (isDestroyed) return
        quemConecta?.aviso = a
        web.loadUrl("$base/config?t=${System.currentTimeMillis()}#drive")      // com o "t", a página recarrega e mostra o aviso
    }

    private fun externo(u: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: ActivityNotFoundException) {
            AlertDialog.Builder(this).setMessage("Instale um navegador, como o Chrome, para continuar.").setPositiveButton("OK", null).show()
        }
    }

    /** Nas telas de assistir, a tela não apaga sozinha. A de câmeras é sempre escura, então os ícones do Android ficam claros. */
    private fun ajustar(url: String?) {
        val rota = Uri.parse(url ?: "").path ?: ""
        val cameras = rota == "/cameras"
        web.keepScreenOn = cameras || rota.startsWith("/ao-vivo/")
        val fundo = if (cameras) 0xff041c25.toInt() else getColor(R.color.fundo)
        web.setBackgroundColor(fundo)
        moldura.setBackgroundColor(fundo)
        if (Build.VERSION.SDK_INT >= 30) {
            val claro = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val noite = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            window.insetsController?.setSystemBarsAppearance(if (cameras || noite) 0 else claro, claro)
        }
    }

    private inner class Celular {
        /** Até o Android 9, salvar na galeria pede permissão. Devolve false enquanto a pessoa não permitir. */
        @JavascriptInterface
        fun galeria(): Boolean {
            if (Build.VERSION.SDK_INT >= 29 || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return true
            runOnUiThread { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 3) }
            return false
        }

        /** Abre na galeria a cena recém-salva. */
        @JavascriptInterface
        fun ver(uri: String) {
            val u = Uri.parse(uri)
            if (u.scheme != "content" || u.authority != "media") return
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: ActivityNotFoundException) { }
            }
        }

        /** Na montagem de visões, puxar um canto perto da borda não pode virar o gesto Voltar. */
        @JavascriptInterface
        fun cantos(cima: Float, baixo: Float) {
            if (Build.VERSION.SDK_INT < 29) return
            val d = resources.displayMetrics.density
            val lado = (40 * d).toInt()
            web.post {
                web.systemGestureExclusionRects = if (baixo < 0) emptyList() else listOf(cima, baixo).flatMap {
                    val y = ((it - 32) * d).toInt()
                    listOf(Rect(0, y, lado, y + (64 * d).toInt()), Rect(web.width - lado, y, web.width, y + (64 * d).toInt()))
                }
            }
        }
    }

    private inner class Paginas : WebViewClient() {
        override fun doUpdateVisitedHistory(v: WebView, url: String?, denovo: Boolean) = ajustar(url)

        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
            if (r.url.host == "127.0.0.1" && r.url.port == Servidor.PORTA) return false
            if (r.url.scheme == "https") externo(r.url)
            return true
        }

        override fun onReceivedError(v: WebView, r: WebResourceRequest, x: WebResourceError) {
            if (!r.isForMainFrame) return
            // O serviço ainda está ligando: em vez da página de erro do Android, tenta de novo.
            v.loadData("", "text/html", "utf-8")
            espera.postDelayed({ v.loadUrl(base) }, 500)
        }
    }

    private inner class Janelas : WebChromeClient() {
        override fun onJsConfirm(v: WebView, url: String, texto: String, r: JsResult): Boolean {
            AlertDialog.Builder(this@Atividade).setMessage(texto).setPositiveButton("Continuar") { _, _ -> r.confirm() }
                .setNegativeButton("Cancelar") { _, _ -> r.cancel() }.setOnCancelListener { r.cancel() }.show()
            return true
        }

        override fun onShowCustomView(v: View, c: CustomViewCallback) {
            if (cheia != null) return c.onCustomViewHidden()
            cheia = v
            sairDaCheia = c
            v.setBackgroundColor(0xff000000.toInt())
            moldura.addView(v)
            barras(false)
        }

        override fun onHideCustomView() {
            moldura.removeView(cheia ?: return)
            cheia = null
            barras(true)
        }

        private fun barras(mostrar: Boolean) {
            if (Build.VERSION.SDK_INT >= 30) window.insetsController?.run { if (mostrar) show(WindowInsets.Type.systemBars()) else hide(WindowInsets.Type.systemBars()) }
            moldura.requestApplyInsets()
        }
    }

    @Deprecated("Ainda é o jeito que funciona em todas as versões do Android que o app aceita.")
    override fun onBackPressed() {
        if (cheia != null) sairDaCheia?.onCustomViewHidden()
        else if (web.canGoBack()) web.goBack()
        else moveTaskToBack(true)
    }
}
