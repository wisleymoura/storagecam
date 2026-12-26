package io.github.wisleymoura.storagecam

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest

class ChaveRecusada : IOException("a câmera recusou a chave de acesso")

/** Recebe o que chega da câmera. Tempos em microssegundos desde o começo da conexão. */
interface Destino {
    /** Quadro pronto para mp4 (cada parte precedida do tamanho). */
    fun video(us: Long, dados: ByteArray, chave: Boolean, sps: ByteArray, pps: ByteArray)
    fun audio(us: Long, dados: ByteArray, de: Int, tam: Int)
}

class TrilhaDeSom(val codec: String, val relogio: Int, val canais: Int, val config: ByteArray?)

/** Conversa com a câmera (protocolo RTSP, tudo em uma conexão TCP só) e entrega vídeo H.264 e som. */
class Rtsp(private val c: Camera, private val caminho: String = c.caminho) : Closeable {
    private class Resposta(val codigo: Int, val campos: List<Pair<String, String>>, val corpo: String) {
        fun campo(n: String) = campos.firstOrNull { it.first.equals(n, true) }?.second
    }

    private class Trilha(val video: Boolean, val relogio: Int) {
        private var ultimo = 0L
        private var us = -1L

        /** Converte o relógio de 32 bits da câmera em um tempo que só cresce. */
        fun tempo(ts: Long, chegada: Long): Long {
            val passo = (ts - ultimo).toInt() * 1_000_000L / relogio
            us = if (us < 0) chegada else if (passo in -2_000_000L..10_000_000L) us + passo else maxOf(us + 1, chegada)
            ultimo = ts
            return us
        }
    }

    private val url = "rtsp://${c.host}:${c.porta}$caminho"
    private lateinit var s: Socket
    private lateinit var ent: InputStream
    private var cseq = 0
    private var sessao: String? = null
    private var desafio: Map<String, String>? = null
    private var basico = false
    private var usaGet = false
    private var usoNonce = 0
    private var fechado = false
    private val trilhas = HashMap<Int, Trilha>()
    var som: TrilhaDeSom? = null
        private set
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    fun abrir() {
        val novo = Rede.conectar(c.host, c.porta, 8000)
        synchronized(this) { s = novo; if (fechado) { novo.close(); throw IOException("fechado") } }
        s.soTimeout = 15000
        s.tcpNoDelay = true
        ent = BufferedInputStream(s.getInputStream(), 1 shl 16)
        usaGet = pedir("OPTIONS", url).campo("Public")?.contains("GET_PARAMETER") == true
        val d = pedir("DESCRIBE", url, "Accept: application/sdp")
        val base = d.campo("Content-Base") ?: d.campo("Content-Location") ?: url
        lerDescricao(d.corpo, base)
        pedir("PLAY", if (base.startsWith("rtsp://")) semSenha(base) else url, "Range: npt=0.000-")
    }

    private fun semSenha(u: String) = u.replace(Regex("^rtsp://[^/@]*@"), "rtsp://")

    private fun lerDescricao(sdp: String, base: String) {
        class Midia(val tipo: String, val carga: Int) {
            var codec = ""; var relogio = 0; var canais = 1; var controle = ""
            var extra = emptyMap<String, String>()
        }
        val midias = ArrayList<Midia>()
        for (l in sdp.lines().map { it.trim() }) {
            val m = midias.lastOrNull()
            if (l.startsWith("m=")) {
                val p = l.substring(2).split(' ')
                val carga = p.getOrNull(3)?.toIntOrNull() ?: -1
                midias += Midia(p[0], carga).also {
                    if (carga == 0) { it.codec = "PCMU"; it.relogio = 8000 }
                    if (carga == 8) { it.codec = "PCMA"; it.relogio = 8000 }
                }
            } else if (m == null) continue
            else if (l.startsWith("a=control:")) m.controle = l.substring(10)
            else if (l.startsWith("a=rtpmap:${m.carga} ")) {
                val p = l.substringAfter(' ').split('/')
                m.codec = p[0].uppercase()
                m.relogio = p.getOrNull(1)?.toIntOrNull() ?: m.relogio
                m.canais = p.getOrNull(2)?.toIntOrNull() ?: 1
            } else if (l.startsWith("a=fmtp:${m.carga} ")) {
                m.extra = l.substringAfter(' ').split(';').associate { it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim() }
            }
        }
        val v = midias.find { it.tipo == "video" } ?: throw IOException("a câmera não oferece vídeo")
        if (v.codec != "H264") throw Aviso("Esta câmera envia vídeo em ${v.codec}, que o StorageCam ainda não grava. No app Mibo, mude o formato do vídeo para H.264.")
        v.extra["sprop-parameter-sets"]?.split(',')?.forEach {
            val n = try { android.util.Base64.decode(it, 0) } catch (_: IllegalArgumentException) { ByteArray(0) }
            if (n.isNotEmpty()) guardarConfig(n, 0, n.size)
        }
        val a = midias.find { it.tipo == "audio" && it.codec in listOf("PCMA", "PCMU", "MPEG4-GENERIC") && it.relogio in 8000..48000 }
        var canal = 0
        for (m in listOfNotNull(v, a)) {
            val alvo = if (m.controle.startsWith("rtsp://")) m.controle else if (m.controle.isEmpty()) base else base.trimEnd('/') + "/" + m.controle
            val r = pedir("SETUP", semSenha(alvo), "Transport: RTP/AVP/TCP;unicast;interleaved=$canal-${canal + 1}")
            sessao = r.campo("Session")?.substringBefore(';')?.trim() ?: sessao
            val real = Regex("interleaved=(\\d+)").find(r.campo("Transport") ?: "")?.groupValues?.get(1)?.toInt() ?: canal
            trilhas[real] = Trilha(m === v, if (m === v) 90000 else m.relogio)
            canal += 2
        }
        if (a != null) {
            val cfg = a.extra["config"]?.takeIf { it.length >= 4 && it.length % 2 == 0 }?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
            if (a.codec != "MPEG4-GENERIC" || cfg != null) som = TrilhaDeSom(a.codec, a.relogio, a.canais, cfg)
        }
    }

    // ------------------------------------------------------------- pedidos

    private fun md5(t: String) = MessageDigest.getInstance("MD5").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun autorizacao(metodo: String, alvo: String): String? {
        if (basico) return "Basic " + android.util.Base64.encodeToString("admin:${c.chave}".toByteArray(), android.util.Base64.NO_WRAP)
        val d = desafio ?: return null
        val realm = d["realm"] ?: ""
        val nonce = d["nonce"] ?: ""
        val a1 = md5("admin:$realm:${c.chave}")
        val a2 = md5("$metodo:$alvo")
        var t = "Digest username=\"admin\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$alvo\""
        if (d["qop"]?.split(',')?.any { it.trim() == "auth" } == true) {
            val nc = "%08x".format(++usoNonce)
            val cn = "%08x".format((System.nanoTime() and 0x7fffffff).toInt())
            t += ", qop=auth, nc=$nc, cnonce=\"$cn\", response=\"${md5("$a1:$nonce:$nc:$cn:auth:$a2")}\""
        } else t += ", response=\"${md5("$a1:$nonce:$a2")}\""
        d["opaque"]?.let { t += ", opaque=\"$it\"" }
        return t
    }

    private fun mandar(metodo: String, alvo: String, vararg extras: String) {
        val t = StringBuilder("$metodo $alvo RTSP/1.0\r\nCSeq: ${++cseq}\r\nUser-Agent: StorageCam\r\n")
        autorizacao(metodo, alvo)?.let { t.append("Authorization: $it\r\n") }
        sessao?.let { t.append("Session: $it\r\n") }
        for (x in extras) t.append(x).append("\r\n")
        s.getOutputStream().write(t.append("\r\n").toString().toByteArray())
    }

    private fun aprenderDesafio(r: Resposta) {
        val w = r.campos.filter { it.first.equals("WWW-Authenticate", true) }.map { it.second }
        val dig = w.firstOrNull { it.startsWith("Digest", true) && !it.contains("SHA-256") }
        desafio = dig?.let { t -> Regex("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").findAll(t).associate { it.groupValues[1].lowercase() to (it.groupValues[2] + it.groupValues[3]) } }
        basico = dig == null
        usoNonce = 0
    }

    private fun pedir(metodo: String, alvo: String, vararg extras: String): Resposta {
        repeat(2) { vez ->
            mandar(metodo, alvo, *extras)
            val r = resposta()
            if (r.codigo in 200..299) return r
            if (r.codigo != 401) throw IOException("a câmera respondeu ${r.codigo} em $metodo")
            // Uma tentativa por conexão: insistir com a chave errada faz a câmera bloquear o acesso.
            if (vez == 1) throw ChaveRecusada()
            aprenderDesafio(r)
        }
        throw ChaveRecusada()
    }

    private fun ler1() = ent.read().also { if (it < 0) throw EOFException("a câmera encerrou a conexão") }

    private fun encher(b: ByteArray, tam: Int) {
        var n = 0
        while (n < tam) { val r = ent.read(b, n, tam - n); if (r < 0) throw EOFException("a câmera encerrou a conexão"); n += r }
    }

    private fun linha(primeiro: Int = -1): String {
        val b = StringBuilder()
        if (primeiro >= 0) b.append(primeiro.toChar())
        while (b.length < 8192) { val x = ler1(); if (x == 10) break; if (x != 13) b.append(x.toChar()) }
        return b.toString()
    }

    private fun resposta(primeiro: Int = -1): Resposta {
        var p = if (primeiro >= 0) primeiro else ler1()
        while (p == '$'.code) {      // vídeo que ainda vinha chegando
            ler1(); val t = ler1() shl 8 or ler1(); encher(pacote, t); p = ler1()
        }
        while (p == 10 || p == 13) p = ler1()
        val inicio = linha(p)
        val codigo = inicio.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("resposta estranha da câmera")
        val campos = ArrayList<Pair<String, String>>()
        while (campos.size < 100) { val l = linha(); if (l.isEmpty()) break; campos += l.substringBefore(':').trim() to l.substringAfter(':', "").trim() }
        val tam = campos.firstOrNull { it.first.equals("Content-Length", true) }?.second?.toIntOrNull() ?: 0
        if (tam !in 0..65535) throw IOException("resposta grande demais")
        val corpo = ByteArray(tam).also { encher(it, tam) }
        return Resposta(codigo, campos, String(corpo))
    }

    // --------------------------------------------------------------- vídeo

    private val pacote = ByteArray(65536)
    private val quadro = ByteArrayOutputStream(1 shl 17)
    private var quadroTs = -1L
    private var quadroUs = 0L
    private var quadroChave = false
    private var fatia: ByteArrayOutputStream? = null

    /** Lê até a conexão cair, a câmera calar por 15 segundos ou alguém chamar [close]. */
    fun ler(d: Destino) {
        val zero = System.nanoTime()
        var vivo = zero
        while (true) {
            val b = ler1()
            if (b != '$'.code) {
                if (b == 10 || b == 13) continue
                val r = resposta(b)
                if (r.codigo == 401) aprenderDesafio(r)
                continue
            }
            val canal = ler1()
            val tam = ler1() shl 8 or ler1()
            encher(pacote, tam)
            val agora = System.nanoTime()
            trilhas[canal]?.let { receber(it, tam, (agora - zero) / 1000, d) }
            if (agora - vivo > 25_000_000_000L) {      // sem este sinal, a câmera desliga em 1 minuto
                vivo = agora
                mandar(if (usaGet) "GET_PARAMETER" else "OPTIONS", url)
            }
        }
    }

    private fun u(i: Int) = pacote[i].toInt() and 0xff

    private fun receber(t: Trilha, tam: Int, chegada: Long, d: Destino) {
        if (tam < 12 || u(0) shr 6 != 2) return
        var i = 12 + (u(0) and 15) * 4
        var fim = tam
        if (u(0) and 0x20 != 0) fim -= u(tam - 1)
        if (u(0) and 0x10 != 0 && i + 4 <= fim) i += 4 + 4 * (u(i + 2) shl 8 or u(i + 3))
        if (i >= fim) return
        val ts = (u(4).toLong() shl 24) or (u(5).toLong() shl 16) or (u(6).toLong() shl 8) or u(7).toLong()
        if (!t.video) { d.audio(t.tempo(ts, chegada), pacote, i, fim - i); return }
        if (ts != quadroTs) {
            entregar(d)
            quadroTs = ts
            quadroUs = t.tempo(ts, chegada)
        }
        when (val tipo = u(i) and 31) {
            in 1..23 -> parte(pacote, i, fim - i)
            24 -> {      // várias partes pequenas no mesmo pacote
                var p = i + 1
                while (p + 2 < fim) { val n = u(p) shl 8 or u(p + 1); if (n == 0 || p + 2 + n > fim) break; parte(pacote, p + 2, n); p += 2 + n }
            }
            28 -> {      // uma parte grande dividida em vários pacotes
                if (fim - i < 3) return
                if (u(i + 1) and 0x80 != 0) fatia = ByteArrayOutputStream(1 shl 16).also { it.write((u(i) and 0xe0) or (u(i + 1) and 31)) }
                val f = fatia ?: return
                f.write(pacote, i + 2, fim - i - 2)
                if (f.size() > 4 shl 20) throw IOException("quadro grande demais")
                if (u(i + 1) and 0x40 != 0) { val x = f.toByteArray(); fatia = null; parte(x, 0, x.size) }
            }
            else -> if (tipo != 0) return
        }
    }

    private fun guardarConfig(b: ByteArray, de: Int, tam: Int) {
        when (b[de].toInt() and 31) {
            7 -> if (tam > 4) sps = b.copyOfRange(de, de + tam)
            8 -> pps = b.copyOfRange(de, de + tam)
        }
    }

    private fun parte(b: ByteArray, de: Int, tam: Int) {
        val tipo = b[de].toInt() and 31
        if (tipo == 7 || tipo == 8) return guardarConfig(b, de, tam)
        if (tipo == 9 || tipo == 6 || tipo > 12) return
        if (tipo == 5) quadroChave = true
        for (n in intArrayOf(24, 16, 8, 0)) quadro.write(tam ushr n)
        quadro.write(b, de, tam)
        if (quadro.size() > 8 shl 20) throw IOException("quadro grande demais")
    }

    private fun entregar(d: Destino) {
        val a = sps
        val b = pps
        if (quadro.size() > 0 && a != null && b != null) d.video(quadroUs, quadro.toByteArray(), quadroChave, a, b)
        quadro.reset()
        quadroChave = false
        fatia = null
    }

    override fun close() {
        synchronized(this) { fechado = true }
        if (::s.isInitialized) try { s.close() } catch (_: IOException) { }
    }
}
