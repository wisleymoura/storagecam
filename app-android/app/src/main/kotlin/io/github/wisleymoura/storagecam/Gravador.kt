package io.github.wisleymoura.storagecam

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Mantém uma câmera gravando para sempre: reconecta quando cai ou trava. O vídeo é copiado sem reprocessar. */
class Gravador(val camera: Camera) : Thread("grava-${camera.nome}") {
    private val nome = camera.nome
    private val pasta = File(Dados.gravando, nome)
    @Volatile private var vivo = true
    @Volatile private var conexao: Rtsp? = null
    @Volatile private var ultimoVideo = 0L
    @Volatile var chaveRecusada = false
        private set
    private val comecou = agora()
    private var saida: FileOutputStream? = null
    private var aberto: File? = null

    val gravando get() = ultimoVideo > 0 && agora() - ultimoVideo < 15_000
    val recente get() = agora() - comecou < 30_000

    // Relógio que não pula quando o celular acerta a hora.
    private fun agora() = android.os.SystemClock.elapsedRealtime()

    override fun run() {
        pasta.mkdirs()
        recolher()
        var semVideo = agora()
        var busca = 0L
        var buscas = 0
        var espera = 5
        while (vivo) {
            // Após 45s sem vídeo, procura na rede: 3 buscas seguidas e depois uma a cada 5 minutos.
            val buscar = agora() - semVideo >= 45_000 && agora() >= busca
            if (buscar) busca = agora() + if (++buscas < 3) 30_000 else 300_000
            val inicio = agora()
            try {
                if (Rede.localizar(nome, buscar) == Rede.Lugar.OUTRO_APARELHO) {
                    Dados.log("[$nome] o IP agora é de outro aparelho, procurando de novo em 1 minuto")
                    dormir(60)
                    continue
                }
                gravar(Dados.camera(nome) ?: return)
            } catch (x: ChaveRecusada) {
                chaveRecusada = true
                Dados.log("[$nome] a câmera recusou a chave de acesso")
            } catch (x: Exception) {
                if (vivo) Dados.log("[$nome] caiu: ${x.message ?: x.javaClass.simpleName}")
            } finally {
                conexao?.close()
                fecharArquivo()
            }
            if (ultimoVideo >= inicio) { semVideo = ultimoVideo; busca = 0; buscas = 0 }
            espera = if (chaveRecusada) 300 else if (agora() - inicio > 60_000) 5 else if (espera < 20) espera * 2 else 30
            dormir(espera)
        }
    }

    private fun gravar(c: Camera) {
        val r = Rtsp(c)
        conexao = r
        if (!vivo) return
        r.abrir()
        chaveRecusada = false
        val segmento = Dados.conf("SEGMENTO").toInt() * 1000L
        var mp4: Mp4? = null
        var atual: Bloco? = null
        var parte = 0L
        lateinit var m: Montador
        m = Montador(r.som) { b ->
            val hora = System.currentTimeMillis() - (b.fimUs - b.inicioUs) / 1000
            // Troca de arquivo na virada do minuto, sempre em um quadro completo.
            if (mp4 == null || hora / segmento != parte || !b.mesmaConfig(atual!!)) {
                fecharArquivo()
                parte = hora / segmento
                atual = b
                mp4 = Mp4(b, m.som)
                val f = File(pasta, "${nome}_${Dados.hora("yyyy-MM-dd_HH-mm-ss", hora)}.mp4")
                aberto = f
                saida = FileOutputStream(f).also { it.write(mp4!!.abertura()) }
            }
            saida!!.write(mp4!!.pedaco(b, atual!!.inicioUs))
        }
        Dados.log("[$nome] conectada" + if (m.som == null) ", sem som" else "")
        try {
            val vigia = object : Destino {
                val zero = agora()
                override fun video(us: Long, dados: ByteArray, chave: Boolean, sps: ByteArray, pps: ByteArray) {
                    ultimoVideo = agora()
                    m.video(us, dados, chave, sps, pps)
                }
                override fun audio(us: Long, dados: ByteArray, de: Int, tam: Int) {
                    // Som chegando e imagem parada também é câmera travada.
                    if (agora() - maxOf(ultimoVideo, zero) > 60_000) throw IOException("sem vídeo novo há 60s")
                    m.audio(us, dados, de, tam)
                }
            }
            r.ler(vigia)
        } finally {
            try { m.descarregar() } finally { m.fechar() }
        }
    }

    private fun fecharArquivo() {
        try { saida?.close() } catch (_: IOException) { }
        saida = null
        aberto = null
        recolher()
    }

    /** Passa para a análise o que já foi fechado. */
    private fun recolher() {
        for (f in pasta.listFiles().orEmpty()) {
            if (f == aberto) continue
            val destino = File(Dados.triagem, nome).apply { mkdirs() }
            if (f.length() == 0L || !f.renameTo(File(destino, f.name))) f.delete()
        }
    }

    private fun dormir(segundos: Int) {
        val fim = agora() + segundos * 1000L
        while (vivo && agora() < fim) try { sleep(minOf(1000, maxOf(1, fim - agora()))) } catch (_: InterruptedException) { }
    }

    fun parar() {
        vivo = false
        conexao?.close()
        interrupt()
    }
}
