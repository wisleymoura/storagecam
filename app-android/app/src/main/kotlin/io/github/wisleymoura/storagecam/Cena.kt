package io.github.wisleymoura.storagecam

import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock

/** Recorta uma cena das gravações e entrega um mp4 comum, com a imagem e o som originais, sem gravar de novo. */
object Cena {
    const val LIMITE = 600_000L
    private val trava = ReentrantLock()
    private val pasta get() = File(Dados.raiz, "cena")

    /** Monta a cena e passa o arquivo para [uso]. O arquivo é temporário: some logo depois. */
    fun <T> montar(num: Int, de: Long, ate: Long, uso: (File, String) -> T): T {
        val c = Dados.cameras().find { it.num == num } ?: throw Aviso("Esta câmera não existe mais.")
        if (ate - de !in 1000..LIMITE) throw Aviso("Escolha uma cena de até 10 minutos.")
        if (!trava.tryLock(120, java.util.concurrent.TimeUnit.SECONDS)) throw Aviso("Outra cena ainda está sendo salva. Tente de novo daqui a pouco.")
        try {
            pasta.deleteRecursively()
            pasta.mkdirs()
            if (Triagem.livre() < 500_000_000) throw Aviso("Falta espaço no celular para salvar a cena.")
            val pronto = File(pasta, "cena.mp4")
            juntar(c, de, ate, pronto)
            return uso(pronto, "${c.nome}_${Dados.hora("yyyy-MM-dd_HH-mm-ss", de)}.mp4")
        } finally {
            pasta.deleteRecursively()
            trava.unlock()
        }
    }

    private class Trecho(val q: String, val ini: Long, val fim: Long)

    /** Diz se há um buraco na cena. Até 1,6 s é só o arredondamento da hora no nome dos arquivos. */
    private fun falta(l: List<Trecho>, de: Long, ate: Long): Boolean {
        var ate1 = de
        for (t in l) { if (t.ini - ate1 > 1600) return true; ate1 = maxOf(ate1, t.fim) }
        return ate - ate1 > 1600
    }

    private fun trechos(num: Int, de: Long, ate: Long, comDrive: Boolean): List<Trecho> =
        listOf(de, ate).map { Dados.hora("yyyy-MM-dd", it) }.distinct().flatMap { dia ->
            val r = Acervo.lista(dia, comDrive)
            if (r.getBoolean("falhou")) throw Aviso("Uma parte desta cena não está no celular e o Google Drive não respondeu. Confira a internet e tente de novo.")
            val a = r.getJSONObject("cams").optJSONArray(num.toString()) ?: JSONArray()
            (0 until a.length()).map { a.getJSONArray(it) }.map { Trecho(it.getString(0), it.getLong(1), it.getLong(1) + it.getLong(2)) }
        }.filter { it.ini < ate && it.fim > de }.sortedBy { it.ini }

    private fun juntar(c: Camera, de: Long, ate: Long, saida: File) {
        // Só consulta o Drive quando o que está no celular não cobre a cena.
        var lista = trechos(c.num, de, ate, false)
        if (falta(lista, de, ate)) lista = trechos(c.num, de, ate, true)
        val m = MediaMuxer(saida.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val e = Escrita(m)
        try {
            var fimAnterior = 0L
            for (t in lista) {
                val f = File(pasta, "trecho.mp4")
                val copia = Acervo.trecho(c.num, t.q, 0.0) ?: throw Aviso("Uma parte desta cena não pôde ser lida. Confira a internet e tente de novo.")
                try { f.outputStream().use(copia) } catch (x: IOException) { throw Aviso("Uma parte desta cena não pôde ser lida. Confira a internet e tente de novo.") }
                // O nome do arquivo só tem segundos: o trecho seguinte encosta no anterior.
                val ini = if (fimAnterior > 0 && t.ini - fimAnterior in -1600..1600) fimAnterior else t.ini
                fimAnterior = ini + e.trecho(f, (de - ini) * 1000, (ate - ini) * 1000) / 1000
            }
            if (e.quadros == 0) throw Aviso("Não há gravação da câmera ${c.nome} neste horário.")
            m.stop()
        } catch (x: IllegalStateException) {
            throw IOException("a cena não pôde ser montada: ${x.message}")
        } finally { try { m.release() } catch (_: IllegalStateException) { } }
    }

    private class Escrita(private val m: MediaMuxer) {
        var quadros = 0; private set
        private var video = -1
        private var som = -1
        private var formato: MediaFormat? = null
        private var agora = 0L      // onde a próxima parte começa no arquivo final
        private val ultimo = longArrayOf(-1, -1)
        private val b = ByteBuffer.allocateDirect(4 shl 20)
        private val info = MediaCodec.BufferInfo()

        private fun igual(a: MediaFormat, o: MediaFormat) = listOf("csd-0", "csd-1").all { a.getByteBuffer(it)?.duplicate()?.rewind() == o.getByteBuffer(it)?.duplicate()?.rewind() }

        /** Copia de um arquivo o que fica entre os dois pontos (em microssegundos). Devolve a duração do arquivo. */
        fun trecho(f: File, de: Long, ate: Long): Long {
            var fim = 0L
            var chave = 0L
            fun <T> ler(uso: (MediaExtractor, Int, Int) -> T): T {
                val x = MediaExtractor()
                try {
                    x.setDataSource(f.path)
                    val tipos = (0 until x.trackCount).map { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME) ?: "" }
                    return uso(x, tipos.indexOfFirst { it.startsWith("video/") }, tipos.indexOfFirst { it.startsWith("audio/") })
                } finally { x.release() }
            }
            // Primeira passada: o quadro completo mais próximo antes do começo. O vídeo só abre a partir de um deles.
            ler { x, v, _ ->
                if (v >= 0) x.selectTrack(v)
                while (v >= 0 && x.sampleTime >= 0) {
                    if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0 && x.sampleTime <= maxOf(de, 0)) chave = x.sampleTime
                    fim = x.sampleTime + 50_000
                    if (!x.advance()) break
                }
            }
            if (fim == 0L || chave >= ate || fim <= de) return fim
            ler { x, v, s ->
                val fv = x.getTrackFormat(v)
                if (formato == null) {
                    formato = fv
                    video = m.addTrack(fv)
                    if (s >= 0) som = m.addTrack(x.getTrackFormat(s))
                    m.start()
                } else if (!igual(formato!!, fv)) throw Aviso("A câmera mudou de configuração no meio desta cena. Escolha um pedaço menor.")
                x.selectTrack(v)
                if (s >= 0 && som >= 0) x.selectTrack(s)
                var maior = agora
                while (x.sampleTime >= 0) {
                    val t = x.sampleTime
                    val eVideo = x.sampleTrackIndex == v
                    if (t in chave until ate) {
                        val n = x.readSampleData(b, 0)
                        val k = if (eVideo) 0 else 1
                        val us = maxOf(agora + t - chave, ultimo[k] + 1)
                        info.set(0, n, us, if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        m.writeSampleData(if (eVideo) video else som, b, info)
                        ultimo[k] = us
                        if (eVideo) { quadros++; maior = maxOf(maior, us + 50_000) }
                    }
                    if (!x.advance()) break
                }
                agora = maior
            }
            return fim
        }
    }

    /** Coloca o vídeo no álbum StorageCam da galeria do celular. */
    fun galeria(f: File, nome: String): Uri {
        val ctx = Dados.ctx
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION") val album = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "StorageCam").apply { mkdirs() }
            val destino = File(album, nome)
            f.copyTo(destino, overwrite = true)
            MediaScannerConnection.scanFile(ctx, arrayOf(destino.path), arrayOf("video/mp4"), null)
            return Uri.EMPTY
        }
        val r = ctx.contentResolver
        val dados = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, nome)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/StorageCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), dados) ?: throw IOException("a galeria não aceitou o vídeo")
        try {
            (r.openOutputStream(uri) ?: throw IOException("a galeria não abriu o arquivo")).use { s -> f.inputStream().use { it.copyTo(s) } }
            r.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (x: Exception) {
            r.delete(uri, null, null)
            throw x
        }
        return uri
    }
}
