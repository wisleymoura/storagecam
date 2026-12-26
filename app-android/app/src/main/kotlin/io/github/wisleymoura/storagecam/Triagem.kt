package io.github.wisleymoura.storagecam

import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Separa o que vai para o Drive do que fica só no celular, e cuida do espaço. */
object Triagem {
    private class Anterior(val teve: Boolean, val guardado: File?)

    private val anteriores = ConcurrentHashMap<String, Anterior>()

    /** O nome termina em AAAA-MM-DD_HH-MM-SS.mp4. */
    private fun quando(f: File) = f.name.takeLast(23)
    fun dia(f: File) = quando(f).take(10)

    fun mover(f: File, pasta: File, camera: String): File? {
        val destino = File(File(pasta, camera), dia(f)).apply { mkdirs() }
        return File(destino, f.name).takeIf { f.renameTo(it) }
    }

    /** Com movimento ou barulho, envia o trecho, o anterior e o seguinte. O resto fica na guarda. */
    fun triar() {
        for (pasta in Dados.triagem.listFiles().orEmpty()) {
            val nome = pasta.name
            for (f in pasta.listFiles().orEmpty().sortedBy { quando(it) }) {
                val limiar = (Dados.camera(nome)?.limiar?.ifEmpty { null } ?: Dados.conf("LIMIAR")).toDoubleOrNull() ?: 0.2
                // Na dúvida, envia: falha na análise conta como movimento.
                val r = try { Detector.analisar(nome, f, limiar, Dados.conf("BARULHO")) } catch (x: Exception) {
                    Dados.log("[$nome] análise falhou: ${x.message}"); null
                }
                Dados.log("${f.name} ${r ?: "falhou"} ${f.length() / 1000} KB")
                val a = anteriores[nome]
                if (r == null || r.motivo != "nada") {
                    a?.guardado?.takeIf { it.exists() }?.let { mover(it, Dados.pronto, nome) }
                    if (mover(f, Dados.pronto, nome) != null) anteriores[nome] = Anterior(true, null)
                } else if (a?.teve == true) {
                    if (mover(f, Dados.pronto, nome) != null) anteriores[nome] = Anterior(false, null)
                } else mover(f, Dados.guarda, nome)?.let { anteriores[nome] = Anterior(false, it) }
            }
            if (pasta.list()?.isEmpty() == true && Dados.camera(nome) == null) pasta.delete()
        }
    }

    fun livre(): Long = StatFs(Dados.raiz.path).availableBytes

    fun limpar() {
        val limite = System.currentTimeMillis() - Dados.conf("HORAS_LOCAL").toLong() * 3_600_000
        for (base in listOf(Dados.guarda, Dados.enviado)) for (f in Dados.videos(base)) if (f.lastModified() < limite) f.delete()
        // Faltando espaço, apaga os mais antigos: primeiro os que já estão no Drive, depois os sem movimento, e só no fim os que aguardam envio.
        val minimo = Dados.conf("LIVRE_MIN_MB").toLong() * 1_000_000
        for (base in listOf(Dados.enviado, Dados.guarda, Dados.pronto)) {
            if (livre() >= minimo) break
            for (f in Dados.videos(base).sortedBy { quando(it) }) {
                if (livre() >= minimo) break
                Dados.log("pouco espaço no celular, apagando ${f.name}")
                f.delete()
            }
        }
        for (base in listOf(Dados.guarda, Dados.pronto, Dados.enviado)) for (c in base.listFiles().orEmpty()) {
            for (d in c.listFiles().orEmpty()) if (d.name != Dados.hora("yyyy-MM-dd", System.currentTimeMillis())) d.delete()      // só apaga pasta vazia
            c.delete()
        }
    }
}
