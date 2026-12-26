package io.github.wisleymoura.storagecam

import android.accounts.Account
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Conexão com o Google Drive. A permissão pedida só alcança os arquivos criados pelo próprio StorageCam. */
object Drive {
    class Erro(val codigo: Int, texto: String) : IOException(texto)

    // Nos testes, um Google de mentira no computador. No app de verdade, sempre o Google.
    private fun google(real: String) = if (BuildConfig.DEBUG && Dados.conf("GOOGLE_TESTE").isNotEmpty()) Dados.conf("GOOGLE_TESTE") else real
    private val api get() = google("https://www.googleapis.com")
    private const val ALCANCE = "https://www.googleapis.com/auth/drive.file"
    private const val PASTA = "application/vnd.google-apps.folder"
    private val pastas = ConcurrentHashMap<String, String>()
    private val nascimento = System.currentTimeMillis()
    private val tentados = HashSet<String>()
    @Volatile var falhou = false; private set
    @Volatile var livre: Double? = null; private set
    @Volatile var consultado = 0L; private set
    @Volatile private var consultando = false

    private fun conta() = Dados.lerJson("google.json")
    // "refresh" é a conexão feita nas versões antigas: vale até o Google responder à primeira renovação.
    val conectado get() = conta().let { it.has("conta") || it.has("refresh") }

    /** O Google cancelou a autorização: só a pessoa resolve, conectando de novo. */
    val recusado get() = conta().optBoolean("recusado")
    @Volatile private var recusadoEm = 0L

    // ---------------------------------------------------------------- login
    // Quem guarda a conta é o próprio Android. O Google reconhece o app pela assinatura dele,
    // então não existe código secreto aqui: o app só recebe acessos curtos, de até uma hora.

    fun sorteio(bytes: Int): String = b64(ByteArray(bytes).also { SecureRandom().nextBytes(it) })
    fun b64(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun u(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Pedido feito com a tela aberta: sempre deixa escolher a conta. */
    fun pedido(): AuthorizationRequest = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(ALCANCE)))
        .setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT).build()

    /** Guarda a conexão recém-autorizada e cria a pasta. Devolve o aviso para a tela. */
    fun concluir(acesso: String): Pair<String, String> {
        val email = try {
            pedir("GET", "$api/drive/v3/about?fields=user(emailAddress)", null, "", acesso).optJSONObject("user")?.optString("emailAddress") ?: ""
        } catch (x: IOException) {
            if (x is Erro && x.codigo in listOf(401, 403)) return "erro" to "O Google não liberou o acesso ao Drive. Tente conectar de novo."
            ""
        }
        guardar(acesso, email)
        pastas.clear()
        consultado = 0
        falhou = false
        // Daqui em diante já está conectado: o que falhar vira ressalva, não erro.
        try { pasta(Dados.conf("PASTA")) } catch (_: IOException) {
            return "erro" to "O Google autorizou, mas não consegui criar a pasta. Confira a internet e se há espaço no Drive e salve a pasta abaixo."
        }
        Motor.acordarEnvio()
        return "ok" to "Google Drive conectado. Os vídeos com movimento já podem ser enviados."
    }

    @Synchronized
    private fun guardar(acesso: String, email: String) =
        Dados.gravarJson("google.json", JSONObject().put("conta", email).put("acesso", acesso).put("vence", System.currentTimeMillis() + 45 * 60_000))

    /** Um acesso novo do Google de mentira dos testes. */
    val teste get() = BuildConfig.DEBUG && Dados.conf("GOOGLE_TESTE").isNotEmpty()
    fun acessoDeTeste(): String = pedir("POST", google("") + "/token", ByteArray(0), "text/plain", null).getString("access_token")

    private fun recusar(c: JSONObject): Nothing {
        recusadoEm = System.currentTimeMillis()
        Dados.gravarJson("google.json", c.put("recusado", true).put("vence", 0))
        Dados.log("o Google pediu para autorizar de novo")
        throw IOException("o Google pediu para autorizar de novo")
    }

    /** Pega um acesso sem mostrar nada na tela. Só pode ser chamado fora da linha principal. */
    private fun silencioso(c: JSONObject, vencido: String): String {
        val cliente = Identity.getAuthorizationClient(Dados.ctx)
        try {
            if (vencido.isNotEmpty()) Tasks.await(cliente.clearToken(ClearTokenRequest.builder().setToken(vencido).build()), 30, TimeUnit.SECONDS)
            val r = Tasks.await(cliente.authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(ALCANCE))).apply {
                c.optString("conta").ifEmpty { null }?.let { setAccount(Account(it, "com.google")) }
            }.build()), 30, TimeUnit.SECONDS)
            if (!r.hasResolution()) r.accessToken?.let { return it }
        } catch (x: ExecutionException) {
            val codigo = (x.cause as? ApiException)?.statusCode
            // Conta removida do celular ou acesso cancelado. O resto (sem internet, celular ainda bloqueado) passa sozinho.
            if (codigo != CommonStatusCodes.SIGN_IN_REQUIRED && codigo != CommonStatusCodes.INVALID_ACCOUNT)
                throw IOException("o Google do celular não respondeu (${codigo ?: x.cause?.javaClass?.simpleName})")
        } catch (_: TimeoutException) {
            throw IOException("o Google do celular demorou a responder")
        }
        recusar(c)
    }

    @Synchronized
    private fun acesso(renovar: Boolean = false): String {
        val c = conta()
        if (!renovar && c.optLong("vence") > System.currentTimeMillis()) return c.getString("acesso")
        if (!conectado) throw IOException("Drive não conectado")
        val novo = if (teste) try { acessoDeTeste() } catch (x: Erro) { if (x.codigo in 400..401) recusar(c) else throw x }
        else silencioso(c, if (renovar) c.optString("acesso") else "")
        guardar(novo, c.optString("conta"))
        return novo
    }

    // -------------------------------------------------------------- pedidos

    private fun abrir(metodo: String, url: String, acesso: String?) = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = metodo
        connectTimeout = 20_000
        readTimeout = 60_000
        instanceFollowRedirects = false
        if (acesso != null) setRequestProperty("Authorization", "Bearer $acesso")
    }

    private fun resposta(h: HttpURLConnection): JSONObject {
        val cod = h.responseCode
        val t = (if (cod < 400) h.inputStream else h.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        if (cod !in 200..299) throw Erro(cod, "o Google respondeu $cod" + (Regex("\"reason\": *\"(\\w+)\"").find(t)?.let { " (${it.groupValues[1]})" } ?: ""))
        return if (t.isBlank()) JSONObject() else JSONObject(t)
    }

    private fun pedir(metodo: String, url: String, corpo: ByteArray?, tipo: String, acesso: String?): JSONObject {
        val h = abrir(metodo, url, acesso)
        try {
            if (corpo != null) {
                h.doOutput = true
                h.setRequestProperty("Content-Type", tipo)
                h.setFixedLengthStreamingMode(corpo.size)
                h.outputStream.use { it.write(corpo) }
            }
            return resposta(h)
        } finally { h.disconnect() }
    }

    private fun <T> comAcesso(f: (String) -> T): T = try { f(acesso()) } catch (x: Erro) {
        if (x.codigo != 401) throw x
        f(acesso(true))
    }

    private fun api(metodo: String, caminho: String, corpo: JSONObject? = null): JSONObject =
        comAcesso { pedir(metodo, "$api/drive/v3$caminho", corpo?.toString()?.toByteArray(), "application/json; charset=utf-8", it) }

    private fun aspas(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    private fun listar(q: String, campos: String): List<JSONObject> {
        val saida = ArrayList<JSONObject>()
        var pagina = ""
        do {
            val r = api("GET", "/files?pageSize=1000&fields=${u("nextPageToken,files($campos)")}&q=${u("$q and trashed = false")}" + if (pagina.isEmpty()) "" else "&pageToken=${u(pagina)}")
            val a = r.optJSONArray("files") ?: JSONArray()
            for (i in 0 until a.length()) saida += a.getJSONObject(i)
            pagina = r.optString("nextPageToken")
        } while (pagina.isNotEmpty())
        return saida
    }

    // -------------------------------------------------------------- arquivos

    /** Encontra a pasta do caminho ou cria o que faltar. Devolve o código dela no Drive. */
    @Synchronized
    fun pasta(caminho: String): String {
        pastas[caminho]?.let { return it }
        val mae = if ('/' in caminho) pasta(caminho.substringBeforeLast('/')) else "root"
        val nome = caminho.substringAfterLast('/')
        val id = listar("name = '${aspas(nome)}' and mimeType = '$PASTA' and '$mae' in parents", "id").firstOrNull()?.getString("id")
            ?: api("POST", "/files?fields=id", JSONObject().put("name", nome).put("mimeType", PASTA).put("parents", JSONArray(listOf(mae)))).getString("id")
        pastas[caminho] = id
        return id
    }

    /** Vídeos de uma câmera num dia. Só procura: não cria pasta. */
    fun gravacoes(camera: String, dia: String): List<JSONObject> {
        if (!conectado || recusado) return emptyList()
        var mae = "root"
        for (nome in "${Dados.conf("PASTA")}/$camera/$dia".split('/'))
            mae = listar("name = '${aspas(nome)}' and mimeType = '$PASTA' and '$mae' in parents", "id").firstOrNull()?.getString("id") ?: return emptyList()
        return listar("'$mae' in parents and mimeType != '$PASTA'", "id,name,modifiedTime")
    }

    fun baixar(id: String, uso: (java.io.InputStream) -> Unit) = comAcesso { chave ->
        val h = abrir("GET", "$api/drive/v3/files/${u(id)}?alt=media", chave)
        try {
            if (h.responseCode != 200) resposta(h)
            h.inputStream.use(uso)
        } finally { h.disconnect() }
    }

    fun salvarPasta(texto: String) {
        val nome = texto.trim().trim('/')
        if (nome.length > 80 || !Regex("[\\p{L}\\p{N}_][\\p{L}\\p{N}_ ().+-]*(/[\\p{L}\\p{N}_][\\p{L}\\p{N}_ ().+-]*)*").matches(nome) || Regex(" (/|$)").containsMatchIn(nome))
            throw Aviso("No nome da pasta, use letras, números, espaço, ponto, hífen e parênteses.")
        if (!conectado) throw Aviso("Conecte o Google Drive antes de escolher a pasta.")
        try { pastas.clear(); pasta(nome) } catch (_: IOException) {
            throw Aviso("Não consegui criar a pasta no Google Drive. Confira a internet e a conexão com o Google.")
        }
        Dados.mudarConf("PASTA" to nome)
    }

    fun testar() {
        if (!conectado) throw Aviso("Conecte o Google Drive antes de testar.")
        try {
            pastas.clear()
            val t = File(Dados.raiz, "teste-storagecam.txt").apply { writeText("Teste do StorageCam\n") }
            api("DELETE", "/files/" + subir(t, Dados.conf("PASTA"), "text/plain"))
            t.delete()
        } catch (_: IOException) {
            throw Aviso("O envio falhou. Confira a internet ou conecte o Google Drive de novo.")
        }
    }

    /** Envia e só confirma depois de o Google devolver a mesma impressão digital do arquivo. */
    private fun subir(f: File, destino: String, tipo: String): String = comAcesso { chave ->
        val dados = JSONObject().put("name", f.name).put("parents", JSONArray(listOf(pasta(destino))))
            .put("modifiedTime", java.time.Instant.ofEpochMilli(f.lastModified()).toString())
        val h = abrir("POST", "$api/upload/drive/v3/files?uploadType=resumable&fields=id,md5Checksum", chave)
        val sessao = try {
            h.doOutput = true
            h.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            h.setRequestProperty("X-Upload-Content-Type", tipo)
            h.outputStream.use { it.write(dados.toString().toByteArray()) }
            resposta(h)
            h.getHeaderField("Location") ?: throw IOException("o Google não abriu o envio")
        } finally { h.disconnect() }
        val e = abrir("PUT", sessao, chave)
        val soma = MessageDigest.getInstance("MD5")
        try {
            e.doOutput = true
            e.setRequestProperty("Content-Type", tipo)
            e.setFixedLengthStreamingMode(f.length())
            e.outputStream.use { s ->
                f.inputStream().use { x -> val b = ByteArray(65536); while (true) { val n = x.read(b); if (n < 0) break; soma.update(b, 0, n); s.write(b, 0, n) } }
            }
            val r = resposta(e)
            if (r.optString("md5Checksum") != hex(soma.digest())) {
                api("DELETE", "/files/" + r.getString("id"))
                throw IOException("${f.name} chegou diferente no Drive")
            }
            r.getString("id")
        } finally { e.disconnect() }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun impressao(f: File): String {
        val m = MessageDigest.getInstance("MD5")
        f.inputStream().use { x -> val b = ByteArray(65536); while (true) { val n = x.read(b); if (n < 0) break; m.update(b, 0, n) } }
        return hex(m.digest())
    }

    /** Envia tudo o que está pronto, do mais antigo para o mais novo. Devolve false se algo falhou. */
    fun enviar(): Boolean {
        val fila = Dados.videos(Dados.pronto).sortedBy { it.name.takeLast(23) }
        if (fila.isEmpty() || !conectado || !Rede.podeEnviar()) return true
        // Recusado: confere de novo a cada meia hora, para o caso de ter sido passageiro.
        if (recusado && (System.currentTimeMillis() - recusadoEm < 1_800_000 || try { acesso(true); false } catch (_: IOException) { true })) return true
        for (f in fila) {
            val destino = "${Dados.conf("PASTA")}/${f.parentFile!!.parentFile!!.name}/${Triagem.dia(f)}"
            try {
                // A resposta pode ter se perdido depois de o arquivo chegar: confere antes de mandar em dobro.
                val duvida = !tentados.add(f.name) || f.lastModified() < nascimento
                val ja = duvida && listar("name = '${aspas(f.name)}' and '${pasta(destino)}' in parents", "md5Checksum").any { it.optString("md5Checksum") == impressao(f) }
                if (!ja) subir(f, destino, "video/mp4")
                if (Triagem.mover(f, Dados.enviado, f.parentFile!!.parentFile!!.name) == null) f.delete()
                tentados.remove(f.name)
                falhou = false
                Dados.mudarConf("ULTIMO_ENVIO" to System.currentTimeMillis().toString())
            } catch (x: Exception) {
                if (!f.exists()) continue      // apagado por falta de espaço no meio do envio
                if (x is Erro && x.codigo == 404) pastas.clear()      // alguém apagou a pasta no Drive
                falhou = true
                Dados.log("envio falhou (${fila.size} na fila): ${x.message}")
                return false
            }
        }
        return true
    }

    /** Apaga em definitivo os vídeos do StorageCam com mais dias que o escolhido. */
    fun limpar() {
        val dias = Dados.conf("DIAS_NUVEM").toInt()
        if (dias <= 0 || !conectado || recusado || !Rede.podeEnviar()) return
        val limite = Dados.hora("yyyy-MM-dd", System.currentTimeMillis() - dias * 86_400_000L)
        val video = Regex("[a-z0-9-]+_\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d\\.mp4")
        for (camera in listar("mimeType = '$PASTA' and '${pasta(Dados.conf("PASTA"))}' in parents", "id,name"))
            for (dia in listar("mimeType = '$PASTA' and '${camera.getString("id")}' in parents", "id,name")) {
                if (!Regex("\\d{4}-\\d\\d-\\d\\d").matches(dia.getString("name")) || dia.getString("name") >= limite) continue
                val dentro = listar("'${dia.getString("id")}' in parents", "id,name")
                val nossos = dentro.filter { video.matches(it.getString("name")) }
                for (f in nossos) api("DELETE", "/files/" + f.getString("id"))
                // A pasta vazia vai para a lixeira, e não em definitivo: pode haver nela algo que o app não enxerga.
                if (nossos.size == dentro.size) api("PATCH", "/files/" + dia.getString("id"), JSONObject().put("trashed", true))
                pastas.values.remove(dia.getString("id"))
                Dados.log("Drive: ${nossos.size} vídeos de ${dia.getString("name")} apagados")
            }
    }

    /** Espaço livre, buscado em segundo plano para nunca segurar a tela. */
    fun espaco(): String {
        if (System.currentTimeMillis() - consultado > 600_000 && !consultando) {
            consultando = true
            Thread {
                livre = try {
                    api("GET", "/about?fields=storageQuota").getJSONObject("storageQuota").let { if (it.has("limit")) it.getString("limit").toDouble() - it.getString("usage").toDouble() else null }
                } catch (_: Exception) { null }
                consultado = System.currentTimeMillis()
                consultando = false
            }.start()
        }
        return livre?.let { Dados.gb(maxOf(0.0, it)) } ?: if (consultando) "Consultando" else "Não informado"
    }
}
