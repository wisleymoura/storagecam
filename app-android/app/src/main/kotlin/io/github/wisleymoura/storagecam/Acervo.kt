package io.github.wisleymoura.storagecam

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** As gravações que dá para assistir: as que estão no celular e, quando saíram dele, as que estão no Drive. */
object Acervo {
    private class NoDrive(val id: String, val fim: Long)

    private val nuvem = ConcurrentHashMap<String, Pair<Long, Map<String, NoDrive>>>()      // câmera/dia: consulta e vídeos
    private fun inicio(quando: String): Long = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).parse(quando)!!.time
    private fun quando(nome: String) = nome.takeLast(23).take(19)
    private val valido = Regex(".*_\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d\\.mp4")

    private fun locais(camera: String, dia: String): List<Pair<File, Int>> {
        fun em(base: File) = File(File(base, camera), dia).listFiles().orEmpty().toList()
        val novos = File(Dados.triagem, camera).listFiles().orEmpty().filter { Triagem.dia(it) == dia }
        return (novos + em(Dados.guarda)).map { it to 0 } + (em(Dados.pronto) + em(Dados.enviado)).map { it to 1 }
    }

    private fun noDrive(camera: String, dia: String): Map<String, NoDrive> {
        val chave = "$camera/$dia"
        nuvem[chave]?.let { if (System.currentTimeMillis() - it.first in 0..120_000) return it.second }
        val achados = Drive.gravacoes(camera, dia).filter { valido.matches(it.getString("name")) }
            .associate { quando(it.getString("name")) to NoDrive(it.getString("id"), java.time.Instant.parse(it.getString("modifiedTime")).toEpochMilli()) }
        nuvem[chave] = System.currentTimeMillis() to achados
        return achados
    }

    /** Por câmera: [nome do trecho, começo, duração, 1 se teve movimento ou barulho]. */
    fun lista(dia: String, comDrive: Boolean): JSONObject {
        val cams = JSONObject()
        var falhou = false
        for (c in Dados.cameras()) {
            val trechos = java.util.TreeMap<String, JSONArray>()
            fun por(q: String, fim: Long, tipo: Int) {
                val i = inicio(q)
                trechos[q] = JSONArray(listOf(q, i, (fim - i).coerceIn(1000, 90_000), tipo))
            }
            if (comDrive) try { for ((q, d) in noDrive(c.nome, dia)) por(q, d.fim, 1) } catch (x: java.io.IOException) { falhou = true }
            for ((f, tipo) in locais(c.nome, dia)) if (valido.matches(f.name)) por(quando(f.name), f.lastModified(), tipo)
            cams.put(c.num.toString(), JSONArray(trechos.values))
        }
        return JSONObject().put("agora", System.currentTimeMillis()).put("cams", cams).put("falhou", falhou)
    }

    /** Prepara um trecho a partir de [de] segundos. Null quando ele não existe mais. */
    fun trecho(num: Int, q: String, de: Double): ((OutputStream) -> Unit)? {
        val c = Dados.cameras().find { it.num == num } ?: return null
        val dia = q.take(10)
        // O arquivo pode mudar de pasta entre achar e abrir: tenta de novo.
        repeat(3) {
            val f = locais(c.nome, dia).find { quando(it.first.name) == q }?.first
            if (f != null) try {
                val e = f.inputStream()
                return { s -> e.use { copiar(it, de, s) } }
            } catch (_: java.io.IOException) { }
        }
        val d = try { noDrive(c.nome, dia)[q] } catch (_: java.io.IOException) { null } ?: return null
        return { s -> Drive.baixar(d.id) { copiar(it, de, s) } }
    }

    /** Copia o mp4 pulando os pedaços que terminam antes do ponto pedido. O primeiro enviado sempre começa num quadro completo. */
    fun copiar(entrada: InputStream, de: Double, saida: OutputStream) {
        val e = java.io.DataInputStream(BufferedInputStream(entrada, 65536))
        var relogio = 90000L
        var espera = ArrayList<ByteArray>()
        var comecou = de <= 0
        while (true) {
            val tam = try { e.readInt() } catch (_: java.io.EOFException) { break }
            if (tam !in 8..60_000_000) break
            val caixa = ByteArray(tam)
            java.nio.ByteBuffer.wrap(caixa).putInt(tam)
            try { e.readFully(caixa, 4, tam - 4) } catch (_: java.io.EOFException) { break }      // cortado no fim: usa até aqui
            val tipo = String(caixa, 4, 4, Charsets.ISO_8859_1)
            if (tipo == "ftyp" || tipo == "moov") {
                if (tipo == "moov") achar(caixa, "mdhd")?.let { p -> relogio = numero(caixa, p + if (caixa[p].toInt() == 1) 20 else 12, 4).coerceAtLeast(1) }
                saida.write(caixa)
                continue
            }
            if (!comecou && tipo == "moof") {
                val p = achar(caixa, "tfdt")
                val t = if (p == null) 0L else if (caixa[p].toInt() == 1) numero(caixa, p + 4, 8) else numero(caixa, p + 4, 4)
                if (t.toDouble() / relogio <= de) espera = ArrayList() else comecou = true
                if (comecou) { for (x in espera) saida.write(x); espera = ArrayList() }
            }
            if (comecou) saida.write(caixa) else espera.add(caixa)
        }
        for (x in espera) saida.write(x)
        saida.flush()
    }

    private fun achar(b: ByteArray, tipo: String): Int? {
        val t = tipo.toByteArray()
        for (i in 8..b.size - 24) if (b[i] == t[0] && b[i + 1] == t[1] && b[i + 2] == t[2] && b[i + 3] == t[3]) return i + 4
        return null
    }

    private fun numero(b: ByteArray, p: Int, n: Int): Long { var v = 0L; for (i in p until p + n) v = v shl 8 or (b[i].toLong() and 255); return v }
}
