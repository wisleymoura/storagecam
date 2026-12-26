package io.github.wisleymoura.storagecam

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class Sessao(val csrf: String, val conta: String, @Volatile var ate: Long) {
    @Volatile var aviso: Pair<String, String>? = null
}

/** Usuário e senha do painel, com limite de tentativas. */
object Conta {
    private const val ITERACOES = 300_000
    private const val MAX_ERROS = 5
    private const val BLOQUEIO = 300_000L
    const val DURA = 7 * 86_400L
    private val erros = HashMap<String, Pair<Int, Long>>()
    private val sessoes = ConcurrentHashMap<String, Sessao>()

    fun ler(): JSONObject? = Dados.lerJson("conta.json").takeIf { it.has("hash") }
    val usuario get() = ler()?.getString("usuario") ?: ""

    fun carregar() {
        val s = Dados.lerJson("sessoes.json")
        for (k in s.keys()) s.getJSONObject(k).let { sessoes[k] = Sessao(it.getString("csrf"), it.getString("conta"), it.getLong("ate")) }
    }

    // No arquivo fica só a impressão digital do código da sessão: quem ler o arquivo não consegue entrar.
    private fun guardar() = Dados.gravarJson("sessoes.json", JSONObject().also { j ->
        for ((k, s) in sessoes) j.put(k, JSONObject().put("csrf", s.csrf).put("conta", s.conta).put("ate", s.ate))
    })

    private fun digital(t: String) = Drive.b64(MessageDigest.getInstance("SHA-256").digest(t.toByteArray()))

    private fun resumo(senha: String, sal: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(senha.toCharArray(), sal, ITERACOES, 256)).encoded

    fun gravar(nome: String, senha: String, confirma: String) {
        val usuario = nome.trim()
        if (!Regex("[\\p{L}\\p{N}_.@-]{1,40}").matches(usuario)) throw Aviso("No usuário, use letras, números, ponto ou hífen, sem espaços.")
        if (senha.length < 8) throw Aviso("A senha precisa ter pelo menos 8 caracteres.")
        if (senha != confirma) throw Aviso("As duas senhas estão diferentes.")
        val sal = ByteArray(16).also { SecureRandom().nextBytes(it) }
        // "id" muda a cada troca de senha e derruba as sessões abertas.
        Dados.gravarJson("conta.json", JSONObject().put("id", Drive.sorteio(8)).put("usuario", usuario).put("sal", Drive.b64(sal)).put("hash", Drive.b64(resumo(senha, sal))))
    }

    private fun confere(usuario: String, senha: String): Boolean {
        val c = ler() ?: return false
        val d = java.util.Base64.getUrlDecoder()
        val certo = MessageDigest.isEqual(resumo(senha.ifEmpty { " " }, d.decode(c.getString("sal"))), d.decode(c.getString("hash")))
        return MessageDigest.isEqual(usuario.trim().toByteArray(), c.getString("usuario").toByteArray()) && certo
    }

    /** true ou false para a senha; null quando o aparelho está bloqueado. Uma tentativa por vez. */
    @Synchronized
    fun conferir(ip: String, usuario: String, senha: String): Boolean? {
        val (n, desde) = erros[ip]?.takeIf { System.currentTimeMillis() - it.second < BLOQUEIO } ?: (0 to 0L)
        if (n >= MAX_ERROS) return null
        if (confere(usuario, senha)) { erros.remove(ip); return true }
        if (erros.size > 1000) erros.clear()
        erros[ip] = n + 1 to System.currentTimeMillis()
        return false
    }

    fun sessao(cookie: String?): Sessao? {
        val t = Regex("(?:^|; )sc=([\\w-]+)").find(cookie ?: "")?.groupValues?.get(1) ?: return null
        val s = sessoes[digital(t)] ?: return null
        if (s.conta != ler()?.getString("id") || s.ate < System.currentTimeMillis()) return null
        return s
    }

    fun abrir(): Pair<Sessao, String> {
        sessoes.values.removeIf { it.ate < System.currentTimeMillis() }
        val t = Drive.sorteio(32)
        val s = Sessao(Drive.sorteio(24), ler()!!.getString("id"), System.currentTimeMillis() + DURA * 1000)
        sessoes[digital(t)] = s
        guardar()
        return s to cookie(t)
    }

    private fun cookie(t: String) = "sc=$t; HttpOnly; SameSite=Strict; Path=/; Max-Age=$DURA"

    /** Quem usa o painel toda semana não precisa entrar de novo. */
    fun renovar(s: Sessao, cookie: String?): String? {
        if (s.ate - System.currentTimeMillis() > DURA * 500) return null
        s.ate = System.currentTimeMillis() + DURA * 1000
        guardar()
        return cookie(Regex("(?:^|; )sc=([\\w-]+)").find(cookie ?: "")!!.groupValues[1])
    }

    fun sair(s: Sessao) { sessoes.values.remove(s); guardar() }
}

/** Servidor do painel. Atende a tela do próprio app e os outros aparelhos do Wi-Fi. */
object Servidor {
    const val PORTA = 8090
    const val APP = "StorageCamApp"      // como a tela do app se identifica
    private lateinit var ctx: Context
    private val trava = ReentrantLock()       // configuração: uma mudança por vez
    private val testando = ReentrantLock()    // um teste de câmera por vez
    var conectarGoogle: ((Sessao) -> Unit)? = null
    /** Altura das barras do Android em cima e embaixo da janela do app, para o fundo passar por trás delas. */
    @Volatile var bordas = 0 to 0
    private val equipe = ThreadPoolExecutor(0, 48, 30, TimeUnit.SECONDS, SynchronousQueue())
    private val fixos = HashMap<String, Pair<ByteArray, String>>()

    fun recurso(nome: String): ByteArray = ctx.assets.open(nome).use { it.readBytes() }

    fun iniciar(c: Context) {
        ctx = c
        for ((n, t) in listOf("estilo.css" to "text/css; charset=utf-8", "app.js" to "text/javascript; charset=utf-8", "visoes.css" to "text/css; charset=utf-8", "visoes.js" to "text/javascript; charset=utf-8",
            "icone.svg" to "image/svg+xml",
            "icone-app.svg" to "image/svg+xml", "app.webmanifest" to "application/manifest+json", "figtree.woff2" to "font/woff2")) fixos["/$n"] = recurso(n) to t
        Telas.carregar()
        Conta.carregar()
        Thread({
            while (true) try {
                ServerSocket(PORTA).use { s ->
                    while (true) {
                        val x = s.accept()
                        try { equipe.execute { atender(x) } } catch (_: RejectedExecutionException) { x.close() }
                    }
                }
            } catch (x: IOException) {
                Dados.log("painel não abriu: ${x.message}")
                Thread.sleep(5000)
            }
        }, "painel").start()
    }

    private class Pedido(val metodo: String, val rota: String, val q: Map<String, String>, val campos: Map<String, String>, val corpo: ByteArray, val ip: String, val local: Boolean) {
        val noApp get() = local && campos["user-agent"]?.contains(APP) == true
    }

    private class Resposta(val codigo: Int, val tipo: String, val corpo: ByteArray, val extras: List<Pair<String, String>> = emptyList(), val cache: String = "no-store",
        val fluxo: ((java.io.OutputStream) -> Unit)? = null)      // resposta sem fim, enviada aos poucos

    private fun html(t: String, codigo: Int = 200, extras: List<Pair<String, String>> = emptyList()) = Resposta(codigo, "text/html; charset=utf-8", t.toByteArray(), extras)
    private fun json(j: JSONObject, codigo: Int = 200) = Resposta(codigo, "application/json", j.toString().toByteArray())
    private fun ir(destino: String, cookie: String? = null) = Resposta(303, "text/plain", ByteArray(0), listOfNotNull("Location" to destino, cookie?.let { "Set-Cookie" to it }))

    private fun partes(t: String): Map<String, String> = t.split('&').filter { it.isNotEmpty() }.reversed().associate {
        dec(it.substringBefore('=')) to dec(it.substringAfter('=', ""))
    }

    private fun dec(t: String) = try { URLDecoder.decode(t, "UTF-8") } catch (_: IllegalArgumentException) { "" }

    private fun atender(s: Socket) {
        try {
            s.use {
                s.soTimeout = 30_000
                s.tcpNoDelay = true
                val ent = BufferedInputStream(s.getInputStream())
                while (umPedido(s, ent)) { }
            }
        } catch (_: IOException) {
        } catch (x: Exception) {
            Dados.log("painel: ${x.javaClass.simpleName} ${x.message}")
        }
    }

    private fun linha(e: BufferedInputStream): String? {
        val b = StringBuilder()
        while (true) {
            val x = e.read()
            if (x < 0) return null
            if (x == 10) return b.toString()
            if (x != 13) b.append(x.toChar())
            if (b.length > 8192) throw IOException("pedido grande demais")
        }
    }

    private fun umPedido(s: Socket, ent: BufferedInputStream): Boolean {
        val p = linha(ent)?.split(' ') ?: return false
        if (p.size != 3) return false
        val campos = HashMap<String, String>()
        while (true) {
            val l = linha(ent) ?: return false
            if (l.isEmpty()) break
            if (campos.size > 60) return false
            campos[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':', "").trim()
        }
        val tam = campos["content-length"]?.let { it.toIntOrNull() ?: -1 } ?: 0
        val grande = tam !in 0..(if (p[1] == "/visoes") 300_000 else 20_000) || "transfer-encoding" in campos
        val corpo = ByteArray(if (grande) 0 else tam)
        var n = 0
        while (n < corpo.size) { val r = ent.read(corpo, n, corpo.size - n); if (r < 0) return false; n += r }
        val r = if (grande) html("Pedido inválido", 413) else {
            val ip = s.inetAddress
            try {
                responder(Pedido(p[0], p[1].substringBefore('?'), partes(p[1].substringAfter('?', "")), campos, corpo, ip.hostAddress ?: "", ip.isLoopbackAddress))
            } catch (x: Exception) {
                Dados.log("painel ${p[1].substringBefore('?')}: ${x.javaClass.simpleName} ${x.message}")
                html("Algo deu errado. Volte e tente de novo.", 500)
            }
        }
        val segue = !grande && r.fluxo == null && campos["connection"]?.lowercase() != "close" && p[2] == "HTTP/1.1"
        val t = StringBuilder("HTTP/1.1 ${r.codigo} ${if (r.codigo < 400) "OK" else "Erro"}\r\nContent-Type: ${r.tipo}\r\n${if (r.fluxo == null) "Content-Length: ${r.corpo.size}\r\n" else ""}Cache-Control: ${r.cache}\r\n" +
            "X-Content-Type-Options: nosniff\r\nReferrer-Policy: same-origin\r\nConnection: ${if (segue) "keep-alive" else "close"}\r\n" +
            "Content-Security-Policy: default-src 'self'; img-src 'self' data:; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'\r\n")
        for ((k, v) in r.extras) t.append("$k: $v\r\n")
        s.getOutputStream().apply { write(t.append("\r\n").toString().toByteArray() + if (p[0] == "HEAD") ByteArray(0) else r.corpo); flush(); if (p[0] == "GET") r.fluxo?.invoke(this) }
        return segue
    }

    private fun responder(p: Pedido): Resposta {
        // Só aceita IP ou localhost: impede que um site externo se passe pelo painel.
        val host = p.campos["host"] ?: ""
        if (!Regex("(localhost|\\d{1,3}(\\.\\d{1,3}){3})(:\\d+)?").matches(host)) return html("Endereço inválido", 400)
        return when (p.metodo) {
            "GET", "HEAD" -> pegar(p)
            "POST" -> {
                val origem = p.campos["origin"]
                if (origem != null && origem.substringAfter("://") != host) html("Origem inválida", 403) else mandar(p)
            }
            else -> html("Pedido inválido", 405)
        }
    }

    private fun pegar(p: Pedido): Resposta {
        if ((p.rota == "/estilo.css" || p.rota == "/visoes.css") && p.noApp) return Resposta(200, "text/css; charset=utf-8",
            fixos.getValue(p.rota).first + ":root{--cima:${bordas.first}px;--baixo:${bordas.second}px}".toByteArray())
        fixos[p.rota]?.let { (b, t) -> return Resposta(200, t, b, cache = if (t == "font/woff2") "public, max-age=31536000, immutable" else "no-cache") }
        val cookie = p.campos["cookie"]
        val s = Conta.sessao(cookie)
        if (p.rota == "/situacao") return if (s != null) html(Telas.situacao(s, p.noApp)) else html("", 401)
        if (Conta.ler() == null) return html(Telas.criar(p.local))
        if (s == null) return when {
            p.rota.startsWith("/ao-vivo/") && p.rota.count { it == '/' } > 2 -> html("", 401)
            p.rota == "/fluxo" || p.rota == "/gravacoes" || p.rota.startsWith("/foto/") || p.rota.startsWith("/trecho/") || p.rota.startsWith("/cena/") -> html("", 401)
            p.rota == "/entrar" -> html(Telas.entrar())
            else -> ir("/entrar")
        }
        val novo = listOfNotNull(Conta.renovar(s, cookie)?.let { "Set-Cookie" to it })
        if (p.rota == "/") return html(Telas.inicio(s, p.noApp), extras = novo)
        if (p.rota == "/config") return html(Telas.config(s, p.noApp), extras = novo)
        if (p.rota == "/cameras") return html(Telas.cameras(s), extras = novo)
        if (p.rota.startsWith("/foto/")) return p.rota.substring(6).toIntOrNull()?.let(Fotos::da)?.let { Resposta(200, "image/jpeg", it, cache = "private, max-age=60") } ?: html("", 404)
        if (p.rota == "/gravacoes") {
            val dia = p.q["dia"] ?: ""
            if (!Regex("\\d{4}-\\d\\d-\\d\\d").matches(dia)) return html("", 400)
            return json(Acervo.lista(dia, p.q["nuvem"] == "1"))
        }
        Regex("/trecho/(\\d{1,9})/(\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d)").matchEntire(p.rota)?.let { m ->
            val manda = Acervo.trecho(m.groupValues[1].toInt(), m.groupValues[2], p.q["de"]?.toDoubleOrNull() ?: 0.0) ?: return html("", 404)
            return Resposta(200, "video/mp4", ByteArray(0), fluxo = manda)
        }
        // Em outro aparelho, a cena é baixada ali. No app, vai para a galeria (POST /cena).
        Regex("/cena/(\\d{1,9})").matchEntire(p.rota)?.let { m ->
            return try {
                Cena.montar(m.groupValues[1].toInt(), p.q["de"]?.toLongOrNull() ?: 0, p.q["ate"]?.toLongOrNull() ?: 0) { f, nome ->
                    // Sai da pasta temporária e é apagado assim que termina de ser enviado.
                    val copia = java.io.File.createTempFile("cena", ".mp4", Dados.ctx.cacheDir).also { f.copyTo(it, overwrite = true) }
                    Resposta(200, "video/mp4", ByteArray(0), listOf("Content-Disposition" to "attachment; filename=\"$nome\"")) { s ->
                        try { copia.inputStream().use { it.copyTo(s, 65536) } } finally { copia.delete() }
                    }
                }
            } catch (x: Aviso) { json(JSONObject().put("erro", x.message), 409) }
        }
        if (p.rota == "/fluxo") {
            val pedidas = (p.q["c"] ?: "").split(',').take(32).mapNotNull { x ->
                x.split('.').map { it.toIntOrNull() ?: return@mapNotNull null }.takeIf { it.size == 3 }?.let { (c, serie, n) -> AoVivo.Assistida(c, serie, n) }
            }.distinctBy { it.num }
            if (pedidas.isEmpty()) return html("", 400)
            return Resposta(200, "application/octet-stream", ByteArray(0)) { AoVivo.fluxo(pedidas, it) }
        }
        val m = Regex("/ao-vivo/([a-z0-9-]+)(?:/([\\w.]+))?").matchEntire(p.rota) ?: return ir("/")
        val (_, nome, arq) = m.groupValues
        return when (arq) {
            "" -> Dados.camera(nome)?.let { html(Telas.aoVivo(s, it)) } ?: ir("/")
            "estado" -> json(AoVivo.estado(nome))
            else -> AoVivo.arquivo(nome, arq)?.let { Resposta(200, if (arq.endsWith("m3u8")) "application/vnd.apple.mpegurl" else "video/mp4", it) } ?: html("", 404)
        }
    }

    /** Guarda as visões, só com os campos conhecidos: a tela de todos os aparelhos lê este arquivo. */
    private fun guardarVisoes(texto: String): Boolean = try {
        val v = JSONObject(texto).getJSONArray("v")
        require(v.length() in 1..100)
        val limpas = org.json.JSONArray((0 until v.length()).map { v.getJSONObject(it) }.map {
            JSONObject().put("id", it.getString("id").take(40)).put("nome", it.getString("nome").take(24)).put("cams", it.getJSONArray("cams"))
                .put("L", it.getJSONObject("L")).put("R", it.getJSONObject("R")).apply { if (it.optBoolean("auto")) put("auto", true) }
        })
        Dados.gravarJson("visoes.json", JSONObject().put("v", limpas))
        true
    } catch (_: org.json.JSONException) { false } catch (_: IllegalArgumentException) { false }

    private fun mandar(p: Pedido): Resposta {
        val f = partes(String(p.corpo))
        fun c(n: String) = f[n] ?: ""
        if (p.rota == "/criar") {
            trava.lock()
            try {
                if (Conta.ler() != null || !p.local) return ir("/")
                Conta.gravar(c("usuario"), c("senha"), c("confirma"))
            } catch (x: Aviso) {
                return html(Telas.criar(true, c("usuario"), x.message!!), 400)
            } finally { trava.unlock() }
            return ir("/", Conta.abrir().second)
        }
        if (p.rota == "/entrar") return when (Conta.conferir(p.ip, c("usuario"), c("senha"))) {
            null -> html(Telas.entrar(c("usuario"), "Muitas tentativas. Espere 5 minutos e tente de novo."), 429)
            false -> html(Telas.entrar(c("usuario"), "Usuário ou senha incorretos."), 401)
            true -> ir("/", Conta.abrir().second)
        }
        val s = Conta.sessao(p.campos["cookie"]) ?: return if (p.rota in listOf("/camera/testar", "/camera/procurar", "/ao-vivo", "/visoes", "/cena")) json(JSONObject(), 401) else ir("/entrar")
        if (!MessageDigest.isEqual(c("csrf").toByteArray(), s.csrf.toByteArray())) return html("Sessão inválida. Volte e recarregue a página.", 403)
        when (p.rota) {
            "/camera/testar" -> {
                if (!testando.tryLock()) return json(JSONObject().put("erro", "Já há um teste em andamento. Espere ele terminar."), 409)
                return try { json(Cameras.testar(f)) } catch (x: Aviso) { json(JSONObject().put("erro", x.message), 400) } finally { testando.unlock() }
            }
            "/camera/procurar" -> return json(JSONObject().put("cameras", Cameras.procurar()))
            "/ao-vivo" -> return try {
                AoVivo.iniciar(Dados.camera(c("nome")) ?: throw Aviso("Esta câmera não existe mais."))
                json(JSONObject())
            } catch (x: Aviso) { json(JSONObject().put("erro", x.message), 409) }
            "/visoes" -> return if (guardarVisoes(c("dados"))) json(JSONObject()) else json(JSONObject().put("erro", "Visões inválidas."), 400)
            "/cena" -> return try {
                if (!p.noApp) throw Aviso("A galeria só recebe cenas salvas dentro do app.")
                val uri = Cena.montar(c("cam").toIntOrNull() ?: 0, c("de").toLongOrNull() ?: 0, c("ate").toLongOrNull() ?: 0, Cena::galeria)
                Dados.log("cena salva na galeria")
                json(JSONObject().put("uri", uri.toString()))
            } catch (x: Aviso) { json(JSONObject().put("erro", x.message), 409) }
            "/sair" -> { Conta.sair(s); return ir("/entrar") }
        }
        var destino = "/config"
        var cookie: String? = null
        var dona = s
        trava.lock()
        try {
            val texto = when (p.rota) {
                "/servico" -> {
                    destino = "/"
                    if (c("acao") == "iniciar") { Motor.ligar(); "Gravação iniciada." } else { Motor.desligar(); "Gravação parada." }
                }
                "/camera" -> {
                    destino = "/config#cameras"
                    val nome = try { Cameras.salvar(f) } catch (x: Aviso) {
                        if (c("original").isNotEmpty() && Dados.camera(c("original")) == null) throw x      // não há mais formulário dela para mostrar o erro
                        return html(Telas.config(s, p.noApp, f, x.message!!), 400)
                    }
                    Motor.sincronizar()
                    "Câmera $nome salva." + if (Motor.ligado) " Já está gravando com os novos dados." else ""
                }
                "/camera/remover" -> {
                    destino = "/config#cameras"
                    Cameras.remover(c("nome"))
                    Motor.sincronizar()
                    "Câmera ${c("nome")} removida."
                }
                "/drive/conectar" -> {
                    destino = "/config#drive"
                    if (Drive.teste) return Drive.concluir(Drive.acessoDeTeste()).let { s.aviso = it; ir(destino) }
                    // A janela do Google é do Android: só abre em cima do app. A resposta chega depois, pela Atividade.
                    val abrir = conectarGoogle
                    if (!p.noApp || abrir == null) throw Aviso("Faça a conexão dentro do app StorageCam, no celular que grava.")
                    abrir(s)
                    return ir(destino)
                }
                "/drive/pasta" -> { destino = "/config#drive"; Drive.salvarPasta(c("pasta")); "Pasta salva. Os próximos vídeos vão para ela." }
                "/drive/testar" -> { destino = "/config#drive"; Drive.testar(); "O envio para o Google Drive está funcionando." }
                "/gravacao" -> {
                    destino = "/config#gravacao"
                    if ((c("horas") !in Telas.HORAS && c("horas") != Dados.conf("HORAS_LOCAL")) || (c("dias") !in Telas.DIAS && c("dias") != Dados.conf("DIAS_NUVEM"))) throw Aviso("Escolha uma das opções da lista.")
                    Dados.mudarConf("HORAS_LOCAL" to c("horas"), "DIAS_NUVEM" to c("dias"))
                    "Configuração de gravação salva."
                }
                "/senha" -> {
                    destino = "/config#conta"
                    when (Conta.conferir(p.ip, Conta.usuario, c("atual"))) {
                        null -> throw Aviso("Muitas tentativas. Espere 5 minutos e tente de novo.")
                        false -> throw Aviso("A senha atual está incorreta.")
                        true -> Conta.gravar(c("usuario"), c("senha"), c("confirma"))
                    }
                    Conta.abrir().let { (nova, ck) -> dona = nova; cookie = ck }
                    "Senha trocada. Os outros aparelhos precisam entrar de novo."
                }
                else -> return ir("/")
            }
            dona.aviso = "ok" to texto
        } catch (x: Aviso) {
            dona.aviso = "erro" to x.message!!
        } finally { trava.unlock() }
        return ir(destino, cookie)
    }
}
