package io.github.wisleymoura.storagecam

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Abre os vídeos gravados com os decodificadores do próprio Android. */
object Midia {
    private fun abrir(arq: File, tipo: String): Pair<MediaExtractor, MediaFormat>? {
        val x = MediaExtractor()
        try {
            x.setDataSource(arq.path)
            for (i in 0 until x.trackCount) {
                val f = x.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)!!.startsWith(tipo)) { x.selectTrack(i); return x to f }
            }
        } catch (e: Exception) {
            x.release()
            throw IOException("não abriu ${arq.name}", e)
        }
        x.release()
        return null
    }

    /** Passa as amostras de uma trilha pelo decodificador. [saida] devolve false para parar antes do fim. */
    private fun decodificar(arq: File, tipo: String, soChave: Boolean, saida: (MediaCodec, Int, MediaCodec.BufferInfo) -> Boolean): Boolean {
        val (x, f) = abrir(arq, tipo) ?: return false
        val mime = f.getString(MediaFormat.KEY_MIME)!!
        val video = tipo == "video/"
        if (video) f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        var m: MediaCodec? = null
        try {
            m = MediaCodec.createDecoderByType(mime)
            m.configure(f, null, null, 0)
            m.start()
            val info = MediaCodec.BufferInfo()
            var acabou = false
            var parado = System.nanoTime()
            while (System.nanoTime() - parado < 10_000_000_000L) {
                if (!acabou) {
                    if (soChave) while (x.sampleTrackIndex >= 0 && x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0) if (!x.advance()) break
                    val i = m.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = x.readSampleData(m.getInputBuffer(i)!!, 0)
                        if (n < 0) { m.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); acabou = true }
                        else { m.queueInputBuffer(i, 0, n, x.sampleTime, 0); x.advance() }
                    }
                }
                val o = m.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    parado = System.nanoTime()
                    val segue = info.size == 0 || saida(m, o, info)
                    m.releaseOutputBuffer(o, false)
                    if (!segue || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
            throw IOException("o decodificador parou em ${arq.name}")
        } catch (e: IllegalStateException) {
            throw IOException("não decodificou ${arq.name}", e)
        } finally {
            try { m?.release() } catch (_: Exception) { }
            x.release()
        }
    }

    /** Só quadros completos, ou um por segundo quando [porSegundo]. */
    fun imagens(arq: File, porSegundo: Boolean = false, uso: (Image) -> Boolean) {
        var proximo = Long.MIN_VALUE
        decodificar(arq, "video/", !porSegundo) { m, i, info ->
            if (porSegundo && info.presentationTimeUs < proximo) return@decodificar true
            proximo = info.presentationTimeUs + 1_000_000
            val img = m.getOutputImage(i) ?: throw IOException("sem imagem")
            img.use(uso)
        }
    }

    /** Som em blocos de 16 bits: amostras, quantidade, canais e amostras por segundo. */
    fun som(arq: File, uso: (java.nio.ShortBuffer, Int, Int) -> Unit) {
        decodificar(arq, "audio/", false) { m, i, info ->
            val f = m.getOutputFormat(i)
            val b = m.getOutputBuffer(i)!!.order(java.nio.ByteOrder.nativeOrder())
            b.position(info.offset).limit(info.offset + info.size)
            uso(b.asShortBuffer(), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            true
        }
    }

    fun foto(arq: File): ByteArray? {
        var jpg: ByteArray? = null
        imagens(arq) { img ->
            val c = img.cropRect
            val l = 640
            val a = c.height() * l / c.width()
            val (y, u, v) = img.planes
            val px = IntArray(l * a)
            for (j in 0 until a) for (i in 0 until l) {
                val x = c.left + i * c.width() / l
                val z = c.top + j * c.height() / a
                val x2 = minOf(x + 1, c.right - 1)
                val z2 = minOf(z + 1, c.bottom - 1)
                fun lum(a: Int, b: Int) = y.buffer.get(b * y.rowStride + a * y.pixelStride).toInt() and 255
                val yy = (lum(x, z) + lum(x2, z) + lum(x, z2) + lum(x2, z2)) / 4
                val k = z / 2 * u.rowStride + x / 2 * u.pixelStride
                val cb = (u.buffer.get(k).toInt() and 255) - 128
                val cr = (v.buffer.get(z / 2 * v.rowStride + x / 2 * v.pixelStride).toInt() and 255) - 128
                fun cor(n: Double) = n.toInt().coerceIn(0, 255)
                px[j * l + i] = -0x1000000 or (cor(yy + 1.402 * cr) shl 16) or (cor(yy - 0.344 * cb - 0.714 * cr) shl 8) or cor(yy + 1.772 * cb)
            }
            val bmp = Bitmap.createBitmap(px, l, a, Bitmap.Config.ARGB_8888)
            jpg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
            bmp.recycle()
            false
        }
        return jpg
    }
}

/**
 * Diz se um trecho gravado tem movimento ou barulho alto.
 *
 * A imagem vira uma grade de 16x9 quadradinhos. Para cada um, o detector aprende quanto ele costuma
 * mudar (planta no vento, relógio, chuvisco) e só conta o que passa disso. Com o som é igual: compara
 * com o volume normal daquele lugar.
 */
object Detector {
    private const val COLUNAS = 16
    private const val CELULAS = COLUNAS * 9
    private const val HISTORICO = 60           // trechos lembrados (cerca de 1 hora)
    private const val MINIMO = 10              // antes disso ainda não dá para saber o que é normal
    private const val COMUM = 0.30             // o que se repete em 70% dos trechos é normal do lugar
    private const val FOLGA = 0.05             // parte do quadradinho que pode mudar sem contar
    private const val VARIA = 2.2              // quanto o que é normal pode variar para mais
    private const val CEGOS = CELULAS / 3      // no máximo um terço da imagem pode ser ignorado por completo
    private const val MUDOU = 20               // diferença de brilho (0 a 255) que conta como mudança
    private const val SEMPRE_ALTO = -12.0      // acima disto é barulho mesmo com a TV ligada
    private val BARULHOS = mapOf("alta" to (-48.0 to 14), "normal" to (-40.0 to 20), "baixa" to (-30.0 to 26))
    private const val L = 160
    private const val A = 90

    class Resultado(val motivo: String, val movimento: Double, val som: Double?) {
        override fun toString() = "$motivo %.2f %s".format(java.util.Locale.ROOT, movimento, som?.toInt() ?: "-")
    }

    /** Reduz a imagem para 160x90 em tons de cinza, tirando a média de cada pedaço. */
    private fun reduzir(img: Image): IntArray {
        val c = img.cropRect
        val p = img.planes[0]
        val linha = ByteArray(c.width())
        val soma = IntArray(L * A)
        val qtd = IntArray(L * A)
        val passo = maxOf(1, c.width() / 640)       // em Full HD, um ponto a cada três já dá a mesma média
        for (y in 0 until c.height() step passo) {
            p.buffer.position((c.top + y) * p.rowStride + c.left * p.pixelStride)
            if (p.pixelStride == 1) p.buffer.get(linha) else for (x in linha.indices) linha[x] = p.buffer.get((c.top + y) * p.rowStride + (c.left + x) * p.pixelStride)
            val j = y * A / c.height() * L
            for (x in 0 until c.width() step passo) { val k = j + x * L / c.width(); soma[k] += linha[x].toInt() and 255; qtd[k]++ }
        }
        return IntArray(L * A) { if (qtd[it] == 0) 0 else soma[it] / qtd[it] }
    }

    /** Uma lista por par de quadros: a parte de cada quadradinho que mudou, de 0 a 1. */
    private fun mudancas(arq: File): List<DoubleArray> {
        for (porSegundo in listOf(false, true)) {
            val pares = ArrayList<DoubleArray>()
            var antes: IntArray? = null
            Midia.imagens(arq, porSegundo) { img ->
                val q = reduzir(img)
                antes?.let { a ->
                    val g = DoubleArray(CELULAS)
                    for (i in q.indices) if (abs(q[i] - a[i]) > MUDOU) g[i / L / 10 * COLUNAS + i % L / 10] += 0.01
                    pares += g
                }
                antes = q
                true
            }
            if (pares.isNotEmpty()) return pares
        }
        return emptyList()
    }

    /** Volume de cada meio segundo, em dB. Vazio se a câmera não manda som. */
    private fun volumes(arq: File): List<Double> {
        val db = ArrayList<Double>()
        var b0 = 0.0; var b1 = 0.0; var a1 = 0.0; var a2 = 0.0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        var soma = 0.0
        var n = 0
        var taxa = 0
        Midia.som(arq) { b, canais, r ->
            if (taxa != r) {      // tira o ronco abaixo de 120 Hz (vento, motor)
                taxa = r
                val w = 2 * PI * 120 / r
                val alfa = sin(w) / (2 * 0.707)
                b0 = (1 + cos(w)) / 2 / (1 + alfa); b1 = -(1 + cos(w)) / (1 + alfa)
                a1 = -2 * cos(w) / (1 + alfa); a2 = (1 - alfa) / (1 + alfa)
            }
            while (b.remaining() >= canais) {
                val x = b.get() / 32768.0
                repeat(canais - 1) { b.get() }
                val y = b0 * x + b1 * x1 + b0 * x2 - a1 * y1 - a2 * y2
                x2 = x1; x1 = x; y2 = y1; y1 = y
                soma += y * y
                if (++n >= r / 2) { db += maxOf(-90.0, 20 * log10(sqrt(soma / n) + 1e-9)); soma = 0.0; n = 0 }
            }
        }
        return if (db.size > 2) db.drop(1) else db      // o primeiro pedaço traz o estalo do início
    }

    private fun comum(v: List<Double>, parte: Double) = v.sorted()[(v.size * parte).toInt()]

    private fun lista(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getDouble(it) }

    fun analisar(camera: String, arq: File, limiar: Double, barulho: String): Resultado {
        val pares = mudancas(arq)
        if (pares.isEmpty()) throw IOException("sem imagem para comparar")
        val nota = "estado/$camera.normal"
        val n = Dados.lerJson(nota)
        val mapas = n.optJSONArray("mapa")?.let { m -> (0 until m.length()).map { lista(m.getJSONArray(it)) } }
            ?.takeIf { m -> m.all { it.size == CELULAS } } ?: emptyList()
        val sons = lista(n.optJSONArray("som"))

        var corte = List(CELULAS) { FOLGA }
        if (mapas.size >= MINIMO) {
            corte = List(CELULAS) { c -> VARIA * comum(mapas.map { it[c] }, COMUM) + FOLGA }
            // Uma TV ligada pode ser ignorada. A imagem quase toda, não.
            if (corte.count { it >= 1 } > CEGOS) corte = corte.map { minOf(0.9, it) }
        }
        val mov = pares.maxOf { p -> p.indices.sumOf { if (p[it] > corte[it]) p[it] else 0.0 } } * 100 / CELULAS

        val regra = BARULHOS[barulho]
        val db = if (regra == null) emptyList() else try { volumes(arq) } catch (x: IOException) { Dados.log("[$camera] som não analisado: ${x.message}"); emptyList() }
        var alto = false
        val novos = JSONArray()
        if (db.isNotEmpty()) {
            val meio = comum(db, 0.5)
            val base = if (sons.size >= MINIMO) comum(sons, 0.5) else meio
            alto = db.max() >= minOf(SEMPRE_ALTO, maxOf(regra!!.first, base + regra.second))
            (sons + meio).takeLast(HISTORICO).forEach { novos.put(it) }
        } else sons.forEach { novos.put(it) }

        val mapa = List(CELULAS) { c -> Math.round(pares.maxOf { it[c] } * 100) / 100.0 }
        Dados.gravarJson(nota, JSONObject().put("som", novos)
            .put("mapa", JSONArray((mapas + listOf(mapa)).takeLast(HISTORICO).map { JSONArray(it) })))
        return Resultado(if (mov >= limiar) "movimento" else if (alto) "barulho" else "nada", mov, db.maxOrNull())
    }
}
