package io.github.wisleymoura.storagecam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

class Quadro(val us: Long, val dados: ByteArray)

/** Um trecho que começa em um quadro completo: a menor parte do vídeo que abre sozinha. */
class Bloco(val sps: ByteArray, val pps: ByteArray, val video: List<Quadro>, val som: List<Quadro>, val fimUs: Long) {
    val inicioUs get() = video[0].us
    fun mesmaConfig(o: Bloco) = sps.contentEquals(o.sps) && pps.contentEquals(o.pps)
}

/** Som já em AAC, do jeito que o mp4 pede. */
class SomMp4(val relogio: Int, val canais: Int, val config: ByteArray)

/** Junta os quadros da câmera em blocos e converte o som telefônico (G.711) em AAC. */
class Montador(trilha: TrilhaDeSom?, private val pronto: (Bloco) -> Unit) : Destino {
    private var video = ArrayList<Quadro>()
    private var sons = ArrayList<Quadro>()
    private var sps = ByteArray(0)
    private var pps = ByteArray(0)
    private val g711 = trilha != null && trilha.codec != "MPEG4-GENERIC"
    private val leiA = trilha?.codec == "PCMA"
    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private var pcm = ByteArray(2048)
    private var cheio = 0
    private var pcmUs = 0L
    var som: SomMp4? = null
        private set

    init {
        if (trilha != null && !g711) som = SomMp4(trilha.relogio, trilha.canais, trilha.config!!)
        if (g711) try {
            val r = trilha!!.relogio
            codec = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                configure(MediaFormat.createAudioFormat("audio/mp4a-latm", r, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 32000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            val f = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000).indexOf(r)
            require(f >= 0)
            som = SomMp4(r, 1, byteArrayOf((2 shl 3 or (f shr 1)).toByte(), ((f and 1 shl 7) or (1 shl 3)).toByte()))
        } catch (x: Exception) {      // sem som é melhor que sem vídeo
            Dados.log("som desligado: ${x.message}")
            fechar()
            som = null
        }
    }

    override fun video(us: Long, dados: ByteArray, chave: Boolean, sps: ByteArray, pps: ByteArray) {
        if (chave) { descarregar(us); this.sps = sps; this.pps = pps }
        else if (video.isEmpty()) return      // espera o primeiro quadro completo
        video.add(Quadro(us, dados))
        if (video.size > 3000) descarregar(us)
    }

    fun descarregar(us: Long = -1) {
        if (video.isNotEmpty()) {
            val fim = if (us > video.last().us) us else video.last().us + 50_000
            pronto(Bloco(sps, pps, video, sons, fim))
            sons = ArrayList()
        }
        video = ArrayList()
    }

    override fun audio(us: Long, dados: ByteArray, de: Int, tam: Int) {
        val s = som ?: return
        if (!g711) {      // AAC pronto: 2 bytes por quadro no começo dizem o tamanho de cada um
            if (tam < 4) return
            val n = ((dados[de].toInt() and 255 shl 8) or (dados[de + 1].toInt() and 255)) / 16
            var p = de + 2 + n * 2
            for (i in 0 until n) {
                val c = de + 2 + i * 2
                val t = ((dados[c].toInt() and 255 shl 8) or (dados[c + 1].toInt() and 255)) shr 3
                if (t == 0 || p + t > de + tam) return
                guardar(Quadro(us + i * 1024_000_000L / s.relogio, dados.copyOfRange(p, p + t)))
                p += t
            }
            return
        }
        val esperado = pcmUs + cheio / 2 * 1_000_000L / s.relogio
        if (cheio == 0 || us - esperado !in -200_000L..200_000L) pcmUs = us - cheio / 2 * 1_000_000L / s.relogio
        for (i in de until de + tam) {
            val v = if (leiA) TABELA_A[dados[i].toInt() and 255] else TABELA_U[dados[i].toInt() and 255]
            pcm[cheio++] = v.toByte()
            pcm[cheio++] = (v.toInt() shr 8).toByte()
            if (cheio == pcm.size) { codificar(); cheio = 0; pcmUs += 1024_000_000L / s.relogio }
        }
    }

    private fun guardar(q: Quadro) { if (video.isNotEmpty() || sons.size < 200) sons.add(q) }

    private fun codificar() {
        val m = codec ?: return
        val e = m.dequeueInputBuffer(20_000)
        if (e >= 0) { m.getInputBuffer(e)!!.put(pcm); m.queueInputBuffer(e, 0, pcm.size, pcmUs, 0) }
        while (true) {
            val i = m.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (i < 0) break
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val b = m.getOutputBuffer(i)!!
                b.position(info.offset)
                guardar(Quadro(info.presentationTimeUs, ByteArray(info.size).also { b.get(it) }))
            }
            m.releaseOutputBuffer(i, false)
        }
    }

    fun fechar() {
        try { codec?.release() } catch (_: Exception) { }
        codec = null
    }

    private companion object {
        val TABELA_A = ShortArray(256) {
            val a = it xor 0x55
            val e = a shr 4 and 7
            var t = (a and 15 shl 4) + 8
            if (e > 0) t = t + 0x100 shl e - 1
            (if (a and 0x80 != 0) t else -t).toShort()
        }
        val TABELA_U = ShortArray(256) {
            val u = it.inv() and 255
            val t = ((u and 15 shl 3) + 0x84 shl (u shr 4 and 7)) - 0x84
            (if (u and 0x80 != 0) -t else t).toShort()
        }
    }
}

/** Escreve mp4 em pedaços: o arquivo abre até onde foi gravado, mesmo se a energia cair no meio. */
class Mp4(private val b: Bloco, private val som: SomMp4?) {
    val largura: Int
    val altura: Int
    private var numero = 0

    init { val (l, a) = tamanho(b.sps); largura = l; altura = a }

    /** Nome do formato para o navegador saber se consegue tocar. */
    val codecs get() = "avc1.%02x%02x%02x".format(b.sps[1], b.sps[2], b.sps[3]) + if (som != null) ",mp4a.40.2" else ""

    private class Escrita : ByteArrayOutputStream(1024) {
        fun n(v: Int, bytes: Int = 4): Escrita { for (i in bytes - 1 downTo 0) write(v ushr i * 8); return this }
        fun l(v: Long) = n((v ushr 32).toInt()).n(v.toInt())
        fun t(s: String): Escrita { write(s.toByteArray(Charsets.ISO_8859_1)); return this }
        fun b(vararg v: ByteArray): Escrita { for (x in v) write(x, 0, x.size); return this }
        fun z(q: Int): Escrita { repeat(q) { write(0) }; return this }
    }

    private fun caixa(tipo: String, vararg partes: ByteArray) =
        Escrita().n(8 + partes.sumOf { it.size }).t(tipo).b(*partes).toByteArray()

    private fun cx(tipo: String, corpo: Escrita.() -> Unit) = caixa(tipo, Escrita().apply(corpo).toByteArray())

    private val matriz = Escrita().n(0x10000).z(12).n(0x10000).z(12).n(0x40000000).toByteArray()

    fun abertura(): ByteArray {
        val avcc = cx("avcC") {
            write(1); write(b.sps, 1, 3); write(0xff); write(0xe1); n(b.sps.size, 2); b(b.sps); write(1); n(b.pps.size, 2); b(b.pps)
            if (b.sps[1].toInt() in listOf(100, 110, 122)) { write(0xfd); write(0xf8); write(0xf8); write(0) }
        }
        val avc1 = cx("avc1") {
            z(6).n(1, 2).z(16).n(largura, 2).n(altura, 2).n(0x480000).n(0x480000).z(4).n(1, 2).z(32).n(0x18, 2).n(0xffff, 2); b(avcc)
        }
        val v = trilha(1, 90000, "vide", caixa("vmhd", Escrita().n(1).z(8).toByteArray()), avc1)
        val a = som?.let { s ->
            val dec = Escrita().apply { write(4); write(15 + s.config.size); write(0x40); write(0x15); n(0, 3); n(32000); n(32000); write(5); write(s.config.size); b(s.config) }.toByteArray()
            val esds = cx("esds") { n(0); write(3); write(3 + dec.size + 3); n(2, 2); write(0); b(dec); write(6); write(1); write(2) }
            val mp4a = cx("mp4a") { z(6).n(1, 2).z(8).n(s.canais, 2).n(16, 2).z(4).n(s.relogio shl 16); b(esds) }
            trilha(2, s.relogio, "soun", caixa("smhd", ByteArray(8)), mp4a)
        } ?: ByteArray(0)
        val trex = { id: Int -> cx("trex") { n(0).n(id).n(1).z(12) } }
        return caixa("ftyp", Escrita().t("iso5").n(512).t("iso5iso6mp41").toByteArray()) + caixa("moov",
            cx("mvhd") { z(12).n(1000).n(0).n(0x10000).n(0x100, 2).z(10).b(matriz).z(24).n(3) },
            v, a, caixa("mvex", trex(1), if (som != null) trex(2) else ByteArray(0)))
    }

    private fun trilha(id: Int, relogio: Int, tipo: String, cab: ByteArray, amostra: ByteArray): ByteArray {
        val video = tipo == "vide"
        val vazia = Escrita().z(8).toByteArray()
        return caixa("trak",
            cx("tkhd") { n(3).z(8).n(id).z(4).n(0).z(8).n(0, 2).n(0, 2).n(if (video) 0 else 0x100, 2).z(2).b(matriz).n(if (video) largura shl 16 else 0).n(if (video) altura shl 16 else 0) },
            caixa("mdia", cx("mdhd") { z(12).n(relogio).n(0).n(0x55c4, 2).z(2) }, cx("hdlr") { z(8).t(tipo).z(12).t("StorageCam").z(1) },
                caixa("minf", cab, caixa("dinf", cx("dref") { n(0).n(1).b(cx("url ") { n(1) }) }),
                    caixa("stbl", cx("stsd") { n(0).n(1).b(amostra) }, caixa("stts", vazia), caixa("stsc", vazia), caixa("stsz", ByteArray(12)), caixa("stco", vazia)))))
    }

    /** Um bloco pronto para gravar ou transmitir. [base]: tempo do bloco que abriu o arquivo. */
    fun pedaco(x: Bloco, base: Long): ByteArray {
        val r = som?.relogio ?: 1
        fun t90(us: Long) = (us - base) * 9 / 100
        val sons = if (som == null) emptyList() else x.som.filter { it.us >= base }
        numero++
        // O tamanho do cabeçalho entra dentro dele: monta uma vez para medir e outra para valer.
        fun montar(desvio: Int): ByteArray {
            val tv = caixa("traf", cx("tfhd") { n(0x020020).n(1).n(0x01010000) }, cx("tfdt") { n(0x01000000).l(t90(x.inicioUs)) },
                cx("trun") {
                    n(0x305).n(x.video.size).n(desvio).n(0x02000000)
                    x.video.forEachIndexed { i, q ->
                        val fim = x.video.getOrNull(i + 1)?.us ?: x.fimUs
                        n(maxOf(1, t90(fim) - t90(q.us)).toInt()).n(q.dados.size)
                    }
                })
            val ta = if (sons.isEmpty()) ByteArray(0) else {
                caixa("traf", cx("tfhd") { n(0x020000).n(2) }, cx("tfdt") { n(0x01000000).l((sons[0].us - base) * r / 1_000_000) },
                    cx("trun") {
                        n(0x301).n(sons.size).n(desvio + x.video.sumOf { it.dados.size })
                        sons.forEachIndexed { i, q ->
                            val pulo = ((sons.getOrNull(i + 1)?.us ?: q.us) - q.us) * r / 1_000_000
                            n(if (pulo > 1024 + r / 5) pulo.toInt() else 1024).n(q.dados.size)
                        }
                    })
            }
            return caixa("moof", cx("mfhd") { n(0).n(numero) }, tv, ta)
        }
        val moof = montar(montar(0).size + 8)
        val dados = x.video.sumOf { it.dados.size } + sons.sumOf { it.dados.size }
        val s = Escrita().b(moof).n(8 + dados).t("mdat")
        for (q in x.video) s.b(q.dados)
        for (q in sons) s.b(q.dados)
        return s.toByteArray()
    }

    private companion object {
        /** Largura e altura, lidas da configuração que a câmera manda (SPS do H.264). */
        fun tamanho(sps: ByteArray): Pair<Int, Int> {
            val r = ByteArrayOutputStream()
            for (i in 1 until sps.size) if (!(i > 2 && sps[i].toInt() == 3 && sps[i - 1].toInt() == 0 && sps[i - 2].toInt() == 0)) r.write(sps[i].toInt())
            val d = r.toByteArray()
            var p = 24
            fun bit(): Int { val v = if (p / 8 < d.size) d[p / 8].toInt() shr 7 - p % 8 and 1 else 0; p++; return v }
            fun bits(n: Int): Int { var v = 0; repeat(n) { v = v shl 1 or bit() }; return v }
            fun ue(): Int { var z = 0; while (bit() == 0 && z < 31) z++; return (1 shl z) - 1 + bits(z) }
            fun se(): Int { val v = ue(); return if (v and 1 == 1) (v + 1) / 2 else -v / 2 }
            ue()
            var croma = 1
            if (d[0].toInt() and 255 in listOf(100, 110, 122, 244, 44, 83, 86, 118, 128)) {
                croma = ue(); if (croma == 3) bit()
                ue(); ue(); bit()
                if (bit() == 1) for (i in 0 until if (croma == 3) 12 else 8) if (bit() == 1) {
                    var ant = 8; var prox = 8
                    for (j in 0 until if (i < 6) 16 else 64) { if (prox != 0) prox = (ant + se() + 256) % 256; if (prox != 0) ant = prox }
                }
            }
            ue()
            when (ue()) { 0 -> ue(); 1 -> { bit(); se(); se(); repeat(ue().coerceAtMost(255)) { se() } } }
            ue(); bit()
            val l = (ue() + 1) * 16
            val h = ue() + 1
            val progressivo = bit()
            var a = h * 16 * (2 - progressivo)
            if (progressivo == 0) bit()
            bit()
            var lg = l
            if (bit() == 1) {
                val ux = if (croma == 1 || croma == 2) 2 else 1
                val uy = (if (croma == 1) 2 else 1) * (2 - progressivo)
                lg -= (ue() + ue()) * ux
                a -= (ue() + ue()) * uy
            }
            if (lg !in 16..8192 || a !in 16..8192) throw java.io.IOException("tamanho de vídeo inválido")
            return lg to a
        }
    }
}
