package io.github.wisleymoura.storagecam

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/** Transmissão ao vivo para o navegador: uma conexão por câmera assistida, que para sozinha quando ninguém vê. */
object AoVivo {
    private const val LIMITE = 32
    private const val OCIOSO = 15_000_000_000L

    private var series = (System.currentTimeMillis() / 1000).toInt()
    private val sinal = Object()                               // avisa quem assiste que chegou vídeo novo
    private val recusas = HashMap<Camera, Long>()              // chave errada: insistir faz a câmera bloquear o acesso
    private fun avisar() = synchronized(sinal) { sinal.notifyAll() }

    private class Transmissao(val camera: Camera, val serie: Int) : Thread("aovivo-${camera.nome}") {
        val r = Rtsp(camera, if (camera.caminho.startsWith("/cam/realmonitor")) Cameras.QUALIDADES.getValue("eco").second else camera.caminho)
        @Volatile var visto = System.nanoTime()
        @Volatile var erro: String? = null
        @Volatile var recusada = false
        @Volatile var codecs = ""
        @Volatile var abertura: ByteArray? = null
        val partes = java.util.TreeMap<Int, Pair<ByteArray, Double>>()

        override fun run() {
            var m: Montador? = null
            try {
                r.abrir()
                var mp4: Mp4? = null
                var primeiro: Bloco? = null
                var n = 0
                m = Montador(r.som) { b ->
                    val x = mp4 ?: Mp4(b, m!!.som).also { mp4 = it; primeiro = b }
                    if (!b.mesmaConfig(primeiro!!)) throw java.io.IOException("a câmera mudou o formato do vídeo")
                    val dados = x.pedaco(b, primeiro!!.inicioUs)
                    synchronized(partes) {
                        partes[n++] = dados to (b.fimUs - b.inicioUs) / 1e6
                        while (partes.size > 10) partes.pollFirstEntry()
                    }
                    if (abertura == null) { codecs = x.codecs; abertura = x.abertura() }
                    avisar()
                }
                r.ler(m)
            } catch (x: ChaveRecusada) {
                recusada = true
                erro = "A câmera recusou a chave de acesso."
            } catch (x: Exception) {
                erro = (x as? Aviso)?.message ?: "A câmera não enviou o vídeo. Confira se ela está ligada."
            } finally {
                m?.fechar()
                r.close()
                avisar()
            }
        }
    }

    private val ativas = HashMap<String, Transmissao>()

    init {
        Thread({
            while (true) {
                Thread.sleep(3000)
                synchronized(this) { for (t in ativas.values.toList()) if (System.nanoTime() - t.visto > OCIOSO) parar(t.camera.nome) }
            }
        }, "aovivo-vigia").start()
    }

    @Synchronized
    fun iniciar(c: Camera) {
        ativas[c.nome]?.let { if (it.isAlive && it.erro == null && it.camera == c) { it.visto = System.nanoTime(); return } }
        parar(c.nome)
        if (ativas.size >= LIMITE) throw Aviso("Há câmeras demais sendo assistidas. Feche algumas e tente de novo.")
        ativas[c.nome] = Transmissao(c, ++series).also { it.start() }
    }

    @Synchronized
    fun parar(nome: String) { ativas.remove(nome)?.r?.close() }

    @Synchronized
    fun estado(nome: String): JSONObject {
        val t = ativas[nome] ?: return JSONObject().put("erro", "A transmissão parou.")
        t.visto = System.nanoTime()
        t.erro?.let { parar(nome); return JSONObject().put("erro", it) }
        return if (t.abertura == null) JSONObject().put("pronto", false) else JSONObject().put("pronto", true).put("codecs", t.codecs)
    }

    /** O que um aparelho está assistindo de uma câmera: a transmissão e o último pedaço que ele já tem. */
    class Assistida(val num: Int, var serie: Int, var n: Int) { var volta = 0L; var erro = "" }

    /** Todas as câmeras de uma tela numa conexão só, até o aparelho desligar. Cada mensagem tem tipo, câmera, número e tamanho. */
    fun fluxo(pedidas: List<Assistida>, saida: OutputStream) {
        fun manda(tipo: Int, cam: Int, n: Int, dados: ByteArray) =
            saida.write(java.nio.ByteBuffer.allocate(13 + dados.size).put(tipo.toByte()).putInt(cam).putInt(n).putInt(dados.size).put(dados).array())
        fun agora() = android.os.SystemClock.elapsedRealtime()
        var ultima = 0L
        while (true) {
            var mandou = false
            for (p in pedidas) {
                if (agora() < p.volta) continue
                fun falha(texto: String, segundos: Int) {
                    p.volta = agora() + segundos * 1000L
                    p.serie = 0
                    if (p.erro != texto) { p.erro = texto; manda(3, p.num, 0, texto.toByteArray()); mandou = true }
                }
                val c = Dados.cameras().find { it.num == p.num }
                if (c == null) { falha("Esta câmera foi removida", 60); continue }
                val t = synchronized(this) {
                    val r = recusas[c]
                    val caiu = ativas[c.nome]?.takeIf { it.camera == c && it.erro != null }
                    if (r != null && agora() < r) null
                    else if (caiu != null) caiu.also { parar(c.nome) }      // conta o que houve e só tenta de novo depois da pausa
                    else try { iniciar(c); ativas[c.nome] } catch (_: Aviso) { null }
                }
                if (t == null) { falha(if (synchronized(this) { c in recusas }) "Chave de acesso recusada" else "Sem sinal", 10); continue }
                if (t.erro != null) {
                    if (t.recusada) synchronized(this) { recusas[c] = agora() + 300_000 }
                    falha(if (t.recusada) "Chave de acesso recusada" else "Sem sinal", 10)
                    continue
                }
                val abertura = t.abertura ?: continue
                val novas = synchronized(t.partes) {
                    if (p.serie != t.serie) p.n = t.partes.lastKey() - 1
                    t.partes.tailMap(p.n, false).map { it.key to it.value.first }
                }
                if (p.serie != t.serie) {
                    manda(0, p.num, t.serie, t.codecs.toByteArray())
                    manda(1, p.num, 0, abertura)
                    p.serie = t.serie
                    p.erro = ""
                }
                for ((n, d) in novas) { manda(2, p.num, n, d); p.n = n; mandou = true }
            }
            if (!mandou && agora() - ultima > 5000) { manda(9, 0, 0, ByteArray(0)); mandou = true }
            if (mandou) { saida.flush(); ultima = agora() }
            synchronized(sinal) { sinal.wait(500) }
        }
    }

    fun arquivo(nome: String, arq: String): ByteArray? {
        val t = synchronized(this) { ativas[nome] } ?: return null
        t.visto = System.nanoTime()
        if (arq == "init.mp4") return t.abertura
        synchronized(t.partes) {
            if (arq == "lista.m3u8") {
                if (t.partes.isEmpty()) return null
                val s = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${t.partes.values.maxOf { Math.ceil(it.second).toInt() }}\n" +
                    "#EXT-X-MEDIA-SEQUENCE:${t.partes.firstKey()}\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"init.mp4\"\n")
                for ((n, p) in t.partes) s.append("#EXTINF:%.3f,\ns$n.m4s\n".format(java.util.Locale.ROOT, p.second))
                return s.toString().toByteArray()
            }
            return t.partes[Regex("s(\\d{1,8})\\.m4s").matchEntire(arq)?.groupValues?.get(1)?.toInt() ?: return null]?.first
        }
    }
}

/** Uma imagem recente de cada câmera, para a tela não ficar vazia enquanto o vídeo chega. */
object Fotos {
    private val prontas = HashMap<Int, Pair<Long, ByteArray?>>()

    @Synchronized
    fun da(num: Int): ByteArray? {
        val c = Dados.cameras().find { it.num == num } ?: return null
        prontas[num]?.let { if (System.currentTimeMillis() - it.first in 0..300_000) return it.second }
        val videos = listOf(Dados.triagem, Dados.guarda, Dados.pronto, Dados.enviado).flatMap { Dados.videos(File(it, c.nome)) }.sortedByDescending { it.lastModified() }
        val foto = videos.take(2).firstNotNullOfOrNull { try { Midia.foto(it) } catch (_: Exception) { null } }
        if (foto != null) prontas[num] = System.currentTimeMillis() to foto
        return foto
    }
}

/** Regras do cadastro de câmeras: conferir, testar, salvar e procurar. */
object Cameras {
    val QUALIDADES = linkedMapOf(
        "hd" to ("HD" to "/cam/realmonitor?channel=1&subtype=0"),
        "eco" to ("Econômica" to "/cam/realmonitor?channel=1&subtype=1"),
        "ic" to ("Única (linha iC)" to "/live/mpeg4"))
    val SENSIBILIDADES = linkedMapOf("0.1" to "Alta", "0.2" to "Normal", "1" to "Baixa")

    fun qualidade(c: Camera) = QUALIDADES.entries.find { it.value.second == c.caminho }?.key ?: "atual"

    fun validarIp(texto: String): String {
        val m = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})(?::(\\d{1,5}))?").matchEntire(texto.trim()) ?: throw Aviso("Digite um IP como 192.168.0.15.")
        val partes = m.groupValues[1].split('.').map { it.toInt() }
        if (partes.any { it > 255 }) throw Aviso("Digite um IP como 192.168.0.15.")
        val ip = partes.joinToString(".")
        val porta = m.groupValues[2].ifEmpty { null }?.toInt()
        if (!Rede.privado(ip) || (porta != null && porta !in 1..65535)) throw Aviso("Use o IP da câmera na sua rede, como 192.168.0.15.")
        return if (porta == null || porta == 554) ip else "$ip:$porta"
    }

    /** Lê IP e chave do formulário. Chave em branco mantém a que já está salva. */
    private fun dados(f: Map<String, String>): Triple<String, String, Camera?> {
        val ip = validarIp(f["ip"] ?: "")
        var chave = f["chave"] ?: ""
        val salva = Dados.camera(f["original"])
        if (!f["original"].isNullOrEmpty() && salva == null) throw Aviso("Esta câmera não existe mais. Recarregue a página.")
        if (chave.isEmpty() && salva != null) {
            // A chave guardada só pode ir para o IP a que ela já pertence.
            if (salva.ip != ip) throw Aviso("Digite a chave de acesso de novo, porque o IP mudou.")
            chave = salva.chave
        }
        if (chave.isEmpty()) throw Aviso("Digite a chave de acesso da câmera.")
        if (chave.length > 64 || chave.any { it.isISOControl() }) throw Aviso("A chave de acesso tem caracteres inválidos.")
        return Triple(ip, chave, salva)
    }

    fun salvar(f: Map<String, String>): String {
        val nome = (f["nome"] ?: "").trim().lowercase().replace(' ', '-')
        if (!Regex("[a-z0-9][a-z0-9-]{0,29}").matches(nome)) throw Aviso("No nome, use só letras sem acento, números e hífen.")
        val (ip, chave, salva) = dados(f)
        val q = f["qualidade"]
        val caminho = if (q == "atual" && salva != null) salva.caminho else QUALIDADES[q]?.second ?: throw Aviso("Escolha a qualidade.")
        val limiar = f["limiar"] ?: ""
        if (limiar !in SENSIBILIDADES && limiar != salva?.limiar) throw Aviso("Escolha a sensibilidade.")
        val codigo = Rede.identificar(ip)?.ifEmpty { null } ?: if (salva?.ip == ip) salva.id else ""
        Dados.cadastro { lista ->
            val outras = lista.filter { it.nome != f["original"] }
            if (outras.any { it.nome == nome }) throw Aviso("Já existe uma câmera chamada $nome.")
            outras.find { codigo.isNotEmpty() && it.id == codigo }?.let { throw Aviso("Esta câmera já está cadastrada como ${it.nome}.") }
            val nova = Camera(nome, ip, chave, caminho, limiar, codigo, salva?.num ?: 0)
            (if (salva != null) lista.map { if (it.nome == salva.nome) nova else it } else lista + nova) to Unit
        }
        return nome
    }

    fun remover(nome: String) {
        Dados.cadastro { lista -> lista.filter { it.nome != nome } to Unit }
        AoVivo.parar(nome)
    }

    fun testar(f: Map<String, String>): JSONObject {
        val (ip, chave, salva) = dados(f)
        val host = ip.substringBefore(':')
        try { Rede.conectar(host, ip.substringAfter(':', "554").toInt(), 5000).close() } catch (_: java.io.IOException) {
            throw Aviso("Não encontrei a câmera neste IP. Confira se ela está ligada e se o IP está certo.")
        }
        val medidas = org.json.JSONArray()
        var foto: ByteArray? = null
        var motivo: Aviso? = null
        val opcoes = QUALIDADES.values.toMutableList()
        if (salva != null && opcoes.none { it.second == salva.caminho }) opcoes.add(0, "Atual" to salva.caminho)
        val arq = File(Dados.raiz, "teste.mp4")
        try {
            for ((rotulo, caminho) in opcoes) {
                if (medidas.length() > 0 && caminho == QUALIDADES.getValue("ic").second) break      // só interessa quando as outras não existem
                try {
                    val (mp4, us) = amostra(Camera("teste", ip, chave, caminho), arq)
                    medidas.put(JSONObject().put("qualidade", rotulo).put("resolucao", "${mp4.largura}x${mp4.altura}")
                        .put("gb", Dados.gb(arq.length() * 86_400e6 / us)))
                    if (foto == null) foto = Midia.foto(arq)
                } catch (_: ChaveRecusada) {      // não insiste: a câmera bloqueia após várias recusas
                    throw Aviso("A câmera recusou a chave de acesso. Confira a chave antes de testar de novo.")
                } catch (x: Aviso) { motivo = x } catch (_: java.io.IOException) { }
            }
        } finally { arq.delete() }
        if (medidas.length() == 0) throw motivo ?: Aviso("A câmera respondeu, mas não enviou vídeo. Reinicie a câmera e teste de novo.")
        return JSONObject().put("medidas", medidas)
            .put("foto", foto?.let { "data:image/jpeg;base64," + android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    }

    private class Chega : java.io.IOException()

    /** Grava 6 segundos para medir a qualidade. */
    private fun amostra(c: Camera, arq: File): Pair<Mp4, Long> {
        var mp4: Mp4? = null
        var base = 0L
        var fim = 0L
        Rtsp(c).use { r ->
            r.abrir()
            FileOutputStream(arq).use { s ->
                val limite = System.nanoTime() + 15_000_000_000L
                val m = Montador(r.som) { b ->
                    val x = mp4 ?: Mp4(b, null).also { mp4 = it; base = b.inicioUs; s.write(it.abertura()) }
                    s.write(x.pedaco(b, base))
                    fim = b.fimUs
                }
                try {
                    r.ler(object : Destino by m {
                        override fun video(us: Long, dados: ByteArray, chave: Boolean, sps: ByteArray, pps: ByteArray) {
                            m.video(us, dados, chave, sps, pps)
                            if (us > 6_000_000 || System.nanoTime() > limite) { m.descarregar(); throw Chega() }
                        }
                    })
                } catch (_: Chega) { } finally { m.fechar() }
            }
        }
        return (mp4 ?: throw java.io.IOException("sem vídeo")) to maxOf(1, fim - base)
    }

    fun procurar(): org.json.JSONArray {
        val cams = Dados.cameras()
        val achadas = Rede.varrer(cams.map { it.ip })
        val saida = org.json.JSONArray()
        for ((codigo, ip) in achadas.entries.sortedBy { it.value.substringAfterLast('.').toInt() }) {
            val c = cams.find { it.id == codigo } ?: cams.find { it.id.isEmpty() && it.ip == ip }
            if (c != null) Rede.trocarIp(c.nome, codigo, ip)
            saida.put(JSONObject().put("ip", ip).put("mac", "").put("nome", c?.nome ?: ""))
        }
        return saida
    }
}
