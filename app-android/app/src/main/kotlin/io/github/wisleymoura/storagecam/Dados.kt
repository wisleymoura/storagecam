package io.github.wisleymoura.storagecam

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Erro com texto pronto para mostrar à pessoa. */
class Aviso(texto: String) : Exception(texto)

data class Camera(
    val nome: String, val ip: String, val chave: String, val caminho: String,
    val limiar: String = "", val id: String = "",
    val num: Int = 0,      // número fixo da câmera nas visões: continua o mesmo quando o nome ou o IP mudam
) {
    // A chave nunca pode aparecer em registro ou mensagem de erro.
    override fun toString() = "Camera($nome)"
    val host get() = ip.substringBefore(':')
    val porta get() = ip.substringAfter(':', "554").toInt()
}

/** Tudo o que o app guarda no celular. Fica na área privada do app, que abre mesmo com a tela bloqueada. */
object Dados {
    lateinit var raiz: File private set
    private lateinit var conf: JSONObject
    private lateinit var lista: List<Camera>
    private var proximo = 1

    val gravando get() = File(raiz, "gravando")     // trecho ainda aberto
    val triagem get() = File(raiz, "triagem")       // fechado, aguardando análise
    val guarda get() = File(raiz, "guarda")         // sem movimento: fica só no celular por um tempo
    val pronto get() = File(raiz, "pronto")         // com movimento: aguardando envio

    val enviado get() = File(raiz, "enviado")       // já está no Drive: fica para assistir pelo mesmo prazo

    private val padrao = mapOf(
        "LIGADO" to "nao", "PASTA" to "StorageCam", "LIMIAR" to "0.2", "BARULHO" to "normal",
        "HORAS_LOCAL" to "24", "DIAS_NUVEM" to "0", "LIVRE_MIN_MB" to "3000", "SEGMENTO" to "60", "ULTIMO_ENVIO" to "0", "GOOGLE_TESTE" to "",
    )

    lateinit var ctx: Context; private set

    fun abrir(ctx: Context) {
        this.ctx = ctx.applicationContext ?: ctx
        raiz = File(ctx.createDeviceProtectedStorageContext().filesDir, "dados")
        for (p in listOf(raiz, gravando, triagem, guarda, pronto, enviado, File(raiz, "estado"))) p.mkdirs()
        conf = lerJson("conf.json")
        val c = lerJson("cameras.json").optJSONArray("cameras") ?: JSONArray()
        lista = (0 until c.length()).map { c.getJSONObject(it) }.map {
            Camera(it.getString("nome"), it.getString("ip"), it.getString("chave"), it.getString("caminho"),
                it.optString("limiar"), it.optString("id"), it.optInt("num"))
        }
        proximo = maxOf(lerJson("cameras.json").optInt("proximo", 1), (lista.maxOfOrNull { it.num } ?: 0) + 1)
        if (lista.any { it.num == 0 }) cadastro { it.toList() to Unit }
    }

    fun lerJson(nome: String): JSONObject = try {
        JSONObject(File(raiz, nome).readText())
    } catch (_: Exception) {
        JSONObject()
    }

    /** Grava num arquivo ao lado e troca de uma vez: uma queda no meio não estraga o que já existia. */
    @Synchronized
    fun gravarJson(nome: String, dados: JSONObject) {
        val tmp = File(raiz, "$nome.tmp")
        tmp.outputStream().use { it.write(dados.toString().toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(File(raiz, nome))) throw java.io.IOException("não gravou $nome")
    }

    @Synchronized
    fun conf(chave: String): String = conf.optString(chave).ifEmpty { padrao.getValue(chave) }

    @Synchronized
    fun mudarConf(vararg novos: Pair<String, String>) {
        for ((k, v) in novos) conf.put(k, v)
        gravarJson("conf.json", conf)
    }

    @Synchronized
    fun cameras(): List<Camera> = lista

    fun camera(nome: String?) = cameras().find { it.nome == nome }

    /** Muda o cadastro sem que duas tarefas se atropelem. */
    @Synchronized
    fun <T> cadastro(mudar: (List<Camera>) -> Pair<List<Camera>, T>): T {
        val (pedida, volta) = mudar(lista)
        val nova = pedida.map { if (it.num == 0) it.copy(num = proximo++) else it }
        if (nova != lista) {
            gravarJson("cameras.json", JSONObject().put("proximo", proximo).put("cameras", JSONArray(nova.map {
                JSONObject().put("nome", it.nome).put("ip", it.ip).put("chave", it.chave)
                    .put("caminho", it.caminho).put("limiar", it.limiar).put("id", it.id).put("num", it.num)
            })))
            lista = nova
        }
        return volta
    }

    fun videos(pasta: File): List<File> = pasta.walkTopDown().filter { it.isFile && it.name.endsWith(".mp4") }.toList()

    fun hora(formato: String, quando: Long): String = SimpleDateFormat(formato, Locale.ROOT).format(Date(quando))

    fun gb(bytes: Double): String = String.format(Locale.ROOT, "%.1f", bytes / 1e9).replace('.', ',') + " GB"

    /** Diário do app, para investigar problemas. Nunca recebe chave, senha ou endereço com chave. */
    @Synchronized
    fun log(texto: String) {
        Log.i("StorageCam", texto)
        try {
            val f = File(raiz, "diario.log")
            if (f.length() > 1_000_000) f.renameTo(File(raiz, "diario-anterior.log"))
            f.appendText(hora("yyyy-MM-dd HH:mm:ss", System.currentTimeMillis()) + " " + texto + "\n")
        } catch (_: Exception) {
        }
    }
}
