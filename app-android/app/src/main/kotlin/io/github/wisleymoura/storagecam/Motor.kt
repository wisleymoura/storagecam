package io.github.wisleymoura.storagecam

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import java.util.concurrent.ConcurrentHashMap

/** Liga e desliga as tarefas do app. Existe um só, enquanto o serviço estiver no ar. */
@SuppressLint("StaticFieldLeak")
object Motor {
    private lateinit var ctx: Context
    private val gravadores = LinkedHashMap<String, Gravador>()
    private val sinalEnvio = Object()
    @Volatile private var preparado = false

    /** Câmeras que trocaram de IP: nome para (IP novo, quando). */
    val mudancas = ConcurrentHashMap<String, Pair<String, Long>>()
    var aoMudar: () -> Unit = {}

    val ligado get() = Dados.conf("LIGADO") == "sim"

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    @Synchronized
    fun preparar(c: Context) {
        if (preparado) return
        preparado = true
        ctx = c.applicationContext
        Dados.abrir(ctx)
        Dados.log("app iniciado, versão ${BuildConfig.VERSION_NAME}")
        Rede.iniciar(ctx)
        // Tela apagada: o processador e o Wi-Fi continuam acordados.
        ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StorageCam:gravar").acquire()
        ctx.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StorageCam:gravar").acquire()
        Servidor.iniciar(ctx)
        tarefa("triagem", 5) { Triagem.triar() }
        tarefa("espaco", 30) { Triagem.limpar() }
        tarefa("avisos", 10) { aoMudar() }
        tarefa("limpeza-drive", 3600) { Drive.limpar() }
        Thread({
            while (true) {
                val bom = try { Drive.enviar() } catch (x: Exception) { Dados.log("envio: ${x.message}"); false }
                synchronized(sinalEnvio) { sinalEnvio.wait(if (bom) 10_000 else 60_000) }
            }
        }, "envio").start()
        sincronizar()
    }

    fun acordarEnvio() = synchronized(sinalEnvio) { sinalEnvio.notifyAll() }

    private fun tarefa(nome: String, segundos: Int, f: () -> Unit) = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        while (true) {
            try { f() } catch (x: Exception) { Dados.log("$nome: ${x.message ?: x.javaClass.simpleName}") }
            Thread.sleep(segundos * 1000L)
        }
    }, nome).start()

    fun ligar() {
        if (Dados.cameras().isEmpty()) throw Aviso("Cadastre uma câmera antes de iniciar a gravação.")
        Dados.mudarConf("LIGADO" to "sim")
        sincronizar()
    }

    fun desligar() {
        Dados.mudarConf("LIGADO" to "nao")
        sincronizar()
    }

    /** Deixa rodando exatamente as câmeras do cadastro. Só reinicia a que mudou. */
    @Synchronized
    fun sincronizar() {
        val querem = if (ligado) Dados.cameras() else emptyList()
        for ((nome, g) in gravadores.toMap()) {
            val c = querem.find { it.nome == nome }
            // IP e código novos o próprio gravador já lê ao reconectar.
            if (c != null && g.isAlive && c.chave == g.camera.chave && c.caminho == g.camera.caminho && (c.ip == g.camera.ip || mudancas[nome]?.first == c.ip)) continue
            gravadores.remove(nome)
            g.parar()
            g.join(3000)
        }
        for (c in querem) if (c.nome !in gravadores) gravadores[c.nome] = Gravador(c).also { it.start() }
        aoMudar()
    }

    /** Classe e texto do estado, para a tela Início. */
    @Synchronized
    fun estado(nome: String): Pair<String, String> {
        val g = gravadores[nome]
        return when {
            !ligado || g == null -> "parado" to "Parada"
            g.gravando -> "ok" to "Gravando"
            g.chaveRecusada -> "erro" to "Chave recusada"
            g.recente -> "parado" to "Conectando"
            else -> "erro" to "Sem vídeo"
        }
    }

    /** Frase única sobre a gravação, usada no aviso fixo do Android. */
    fun resumo(): String {
        val n = Dados.cameras().size
        if (!ligado || n == 0) return if (n == 0) "Nenhuma câmera ainda" else "Gravação parada"
        val estados = Dados.cameras().map { estado(it.nome) }
        val boas = estados.count { it.first == "ok" }
        return when {
            boas == n -> if (n == 1) "Gravando 1 câmera" else "Gravando $n câmeras"
            estados.any { it.second == "Conectando" } -> "Conectando às câmeras"
            boas == 0 -> "Nenhuma câmera gravando"
            else -> "Gravando $boas de $n câmeras"
        }
    }
}
