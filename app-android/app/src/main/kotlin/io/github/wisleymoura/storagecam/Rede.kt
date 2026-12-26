package io.github.wisleymoura.storagecam

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/** Acesso às câmeras pelo Wi-Fi e a busca delas na rede da casa. */
object Rede {
    private lateinit var cm: ConnectivityManager
    @Volatile private var casa: Network? = null
    @Volatile var ipProprio: String? = null
        private set

    fun iniciar(ctx: Context) {
        cm = ctx.getSystemService(ConnectivityManager::class.java)
        // Sem internet, o Android manda tudo pelo chip. As câmeras continuam no Wi-Fi, então a conexão
        // com elas é presa a ele.
        val pedido = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        cm.registerNetworkCallback(pedido, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { casa = n }
            override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) {
                casa = n
                ipProprio = p.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
            }
            override fun onLost(n: Network) { if (casa == n) { casa = null; ipProprio = null } }
        })
    }

    /** Só envia pelo Wi-Fi, para não gastar o plano de dados do chip. */
    fun podeEnviar(): Boolean {
        val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return !c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    fun conectar(host: String, porta: Int, espera: Int): Socket {
        val destino = InetSocketAddress(InetAddress.getByName(host), porta)
        val s = try { casa?.socketFactory?.createSocket() } catch (_: IOException) { null } ?: Socket()
        try {
            s.connect(destino, espera)
        } catch (x: Exception) {
            s.close()
            throw if (x is IOException) x else IOException(x)
        }
        return s
    }

    /** Código próprio da câmera, que ela informa sem pedir senha. "" se não é câmera; null se não responde. */
    fun identificar(ip: String, espera: Int = 2500): String? = try {
        conectar(ip.substringBefore(':'), ip.substringAfter(':', "554").toInt(), espera).use { s ->
            s.soTimeout = 4000
            s.getOutputStream().write(("DESCRIBE rtsp://$ip/cam/realmonitor?channel=1&subtype=0 RTSP/1.0\r\n" +
                "CSeq: 1\r\nAccept: application/sdp\r\n\r\n").toByteArray())
            val b = ByteArray(4096)
            val n = s.getInputStream().read(b)
            Regex("realm=\"Login to (\\w{6,64})\"").find(String(b, 0, maxOf(n, 0), Charsets.ISO_8859_1))?.groupValues?.get(1) ?: ""
        }
    } catch (_: IOException) {
        null
    }

    /** Procura câmeras na rede do celular e na rede dos IPs em [perto]. Devolve código para IP. */
    fun varrer(perto: List<String>): Map<String, String> {
        val bases = (perto.map { it.substringBefore(':') } + listOfNotNull(ipProprio)).filter { privado(it) }
            .map { it.substringBeforeLast('.') }.distinct()
        val equipe = Executors.newFixedThreadPool(64)
        try {
            return bases.flatMap { b -> (1..254).map { "$b.$it" } }
                .map { ip -> ip to equipe.submit<String?> { identificar(ip, 1500) } }
                .mapNotNull { (ip, r) -> r.get()?.takeIf { it.isNotEmpty() }?.let { it to ip } }.toMap()
        } finally {
            equipe.shutdownNow()
        }
    }

    fun privado(ip: String): Boolean {
        val p = ip.split('.').map { it.toIntOrNull() ?: return false }
        return p.size == 4 && p.all { it in 0..255 } &&
            (p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168))
    }

    enum class Lugar { CERTO, MUDOU, OUTRO_APARELHO }

    /** Antes de gravar: confere se o IP ainda é desta câmera e, se não for, procura o código dela na rede. */
    fun localizar(nome: String, buscar: Boolean): Lugar {
        val c = Dados.camera(nome) ?: return Lugar.CERTO
        val atual = identificar(c.ip)
        if (c.id.isEmpty()) {
            if (!atual.isNullOrEmpty() && Dados.cameras().none { it.id == atual }) trocarIp(nome, atual, c.ip)
            return Lugar.CERTO
        }
        if (atual == c.id) return Lugar.CERTO
        if (atual != null || buscar) {
            val ip = varrer(listOf(c.ip))[c.id]
            if (ip != null && trocarIp(nome, c.id, ip)) return Lugar.MUDOU
        }
        return if (atual == null) Lugar.CERTO else Lugar.OUTRO_APARELHO
    }

    fun trocarIp(nome: String, codigo: String, ip: String): Boolean {
        val mudou = Dados.cadastro { lista ->
            val c = lista.find { it.nome == nome && (it.id.isEmpty() || it.id == codigo) }
            if (c == null) lista to false
            else lista.map { if (it === c) c.copy(ip = ip, id = codigo) else it } to (c.ip != ip)
        }
        if (mudou) {
            Dados.log("[$nome] mudou de IP, cadastro atualizado")
            Motor.mudancas[nome] = ip to System.currentTimeMillis()
        }
        return mudou
    }
}
