package io.github.wisleymoura.storagecam

/** As telas aprovadas do StorageCam: as mesmas no app e no navegador dos outros aparelhos. */
object Telas {
    val HORAS = linkedMapOf("6" to "6 horas", "12" to "12 horas", "24" to "24 horas", "48" to "2 dias", "72" to "3 dias")
    val DIAS = linkedMapOf("0" to "Nunca", "7" to "Depois de 7 dias", "15" to "Depois de 15 dias", "30" to "Depois de 30 dias")

    private lateinit var logo: String
    private lateinit var lente: String
    private lateinit var capa: String
    private lateinit var iconeInicio: String
    private lateinit var iconeConfig: String
    private lateinit var iconeCameras: String

    fun carregar() {
        fun t(n: String) = String(Servidor.recurso(n))
        logo = t("logo.svg"); lente = t("lente.svg"); capa = t("capa.svg"); iconeInicio = t("menu-inicio.svg"); iconeConfig = t("menu-config.svg"); iconeCameras = t("menu-cameras.svg")
    }

    private fun e(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#x27;")

    private fun alerta(erro: String) = if (erro.isEmpty()) "" else """<p class="aviso erro" role="alert">${e(erro)}</p>"""

    private fun pagina(titulo: String, corpo: String, s: Sessao? = null, aqui: String = ""): String {
        val menu = if (s == null) "" else """<nav aria-label="Principal">""" + listOf(Triple("/", "Início", iconeInicio), Triple("/cameras", "Câmeras", iconeCameras), Triple("/config", "Configurações", iconeConfig))
            .joinToString("") { (h, t, i) -> """<a href="$h"${if (h == aqui) " aria-current=page" else ""}>$i$t</a>""" } + "</nav>"
        val aviso = s?.aviso?.let { (tipo, texto) -> s.aviso = null; """<p class="aviso $tipo" role="${if (tipo == "erro") "alert" else "status"}">${e(texto)}</p>""" } ?: ""
        return """<!doctype html><html lang="pt-BR"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><title>${e(titulo)} | StorageCam</title>
<meta name="csrf" content="${s?.csrf ?: ""}"><meta name="color-scheme" content="light dark">
<meta name="theme-color" media="(prefers-color-scheme:light)" content="#f1f7f7"><meta name="theme-color" media="(prefers-color-scheme:dark)" content="#041c25">
<meta name="apple-mobile-web-app-capable" content="yes"><meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<link rel="preload" href="/figtree.woff2" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="/estilo.css"><link rel="manifest" href="/app.webmanifest"><link rel="icon" href="/icone.svg" type="image/svg+xml">
<script src="/app.js" defer></script></head><body>
<header><div class="faixa"><span class="marca">$logo</span></div></header>$menu
<main class="faixa">$aviso${if (s != null) "" else capa}$corpo</main></body></html>"""
    }

    private fun campo(rotulo: String, nome: String, valor: String = "", tipo: String = "text", ajuda: String = "", extra: String = "", uid: String = ""): String {
        val i = uid + nome
        return """<div class="campo"><label for="$i">$rotulo</label><input id="$i" name="$nome" type="$tipo" value="${e(valor)}"${if (ajuda.isEmpty()) "" else " aria-describedby=\"$i-dica\""} $extra>""" +
            (if (ajuda.isEmpty()) "" else """<small id="$i-dica">$ajuda</small>""") + "</div>"
    }

    private fun escolha(rotulo: String, nome: String, opcoes: Map<String, String>, atual: String, uid: String = "", ajuda: String = ""): String {
        val i = uid + nome
        return """<div class="campo"><label for="$i">$rotulo</label><select id="$i" name="$nome"${if (ajuda.isEmpty()) "" else " aria-describedby=\"$i-dica\""}>""" +
            opcoes.entries.joinToString("") { (k, v) -> """<option value="${e(k)}"${if (k == atual) " selected" else ""}>${e(v)}</option>""" } +
            "</select>" + (if (ajuda.isEmpty()) "" else """<small id="$i-dica">$ajuda</small>""") + "</div>"
    }

    private fun csrf(s: Sessao) = """<input type="hidden" name="csrf" value="${s.csrf}">"""

    private const val USUARIO = """autocomplete="username" autocapitalize="none" required"""
    private const val NOVA = """autocomplete="new-password" minlength="8" required"""

    fun entrar(usuario: String = "", erro: String = "") = pagina("Entrar", """<div class="estreito vidro"><h1>Entrar</h1>${alerta(erro)}<form method="post" action="/entrar">
${campo("Usuário", "usuario", usuario, extra = USUARIO)}
${campo("Senha", "senha", tipo = "password", extra = """autocomplete="current-password" required""")}
<button class="principal">Entrar</button></form></div>""")

    fun criar(local: Boolean, usuario: String = "", erro: String = "") = if (!local) pagina("Primeiro acesso", """<div class="estreito vidro"><h1>Primeiro acesso</h1>
<p>O usuário e a senha são criados no próprio celular que grava as câmeras.</p>
<p>Nele, abra o app StorageCam e depois volte aqui para entrar.</p></div>""")
    else pagina("Criar acesso", """<div class="estreito vidro"><h1>Criar acesso</h1>
<p>Este usuário e senha abrem o painel em qualquer aparelho do seu Wi-Fi.</p>${alerta(erro)}
<form method="post" action="/criar">
${campo("Usuário", "usuario", usuario, extra = USUARIO)}
${campo("Senha", "senha", tipo = "password", ajuda = "Pelo menos 8 caracteres. Use uma senha que não seja de outra conta.", extra = NOVA)}
${campo("Repita a senha", "confirma", tipo = "password", extra = """autocomplete="new-password" required""")}
<button class="principal">Criar acesso</button></form></div>""")

    fun inicio(s: Sessao, noApp: Boolean) = pagina("Início", """<div id="situacao" class="vidro">${situacao(s, noApp)}</div>
<p id="offline" class="aviso erro" role="alert" hidden>Sem contato com o celular. Os dados acima podem estar desatualizados.</p>""", s, "/")

    fun situacao(s: Sessao, noApp: Boolean): String {
        val cams = Dados.cameras()
        if (cams.isEmpty()) return """<h1>Nenhuma câmera ainda</h1><p>Cadastre a primeira câmera para começar a gravar.</p>
<p><a class="botao principal" href="/config#nova">Adicionar câmera</a></p>"""
        val estados = cams.map { it to Motor.estado(it.nome) }
        val linhas = estados.joinToString("") { (c, x) ->
            """<li><a href="/ao-vivo/${c.nome}" aria-label="Assistir ${c.nome} ao vivo. ${x.second}">${if (x.first == "ok") lente else lente.replaceFirst("lente", "lente apagada")}<span>""" +
                """<strong>${c.nome}</strong><span class="detalhe"><span class="estado ${x.first}">${x.second}</span> <small>${c.ip}</small></span></span></a></li>"""
        }
        val mudou = cams.mapNotNull { c -> Motor.mudancas[c.nome]?.takeIf { System.currentTimeMillis() - it.second < 86_400_000 }?.let { c.nome to it } }
            .joinToString("") { (n, m) -> """<p class="aviso ok">$n mudou para ${m.first} em ${data(m.second)}. O cadastro já foi atualizado.</p>""" }
        val n = cams.size
        val boas = estados.count { it.second.first == "ok" }
        val ligado = Motor.ligado
        val (titulo, classe) = when {
            !ligado -> "Gravação parada" to "erro"
            boas == n -> (if (n == 1) "Gravando a câmera" else "Gravando as $n câmeras") to "ok"
            estados.any { it.second.second == "Conectando" } -> "Conectando às câmeras" to ""
            boas == 0 -> "Nenhuma câmera gravando" to "erro"
            else -> "Gravando $boas de $n câmeras" to "erro"
        }
        val drive = Drive.conectado
        val falha = if (drive && Drive.recusado) """<p class="aviso erro">O Google pediu para autorizar de novo. Os vídeos estão guardados no celular. <a href="/config#drive">Conectar</a></p>"""
        else if (drive && Drive.falhou) """<p class="aviso erro">O último envio ao Drive falhou. Os vídeos estão guardados no celular e serão enviados de novo. Se continuar, confira a internet e o espaço no Drive.</p>""" else ""
        val ultimo = Dados.conf("ULTIMO_ENVIO").toLong().let { if (it == 0L) "Nenhum ainda" else data(it) }
        val (acao, texto, estilo) = if (ligado) Triple("parar", "Parar gravação", "") else Triple("iniciar", "Iniciar gravação", "principal")
        val endereco = if (noApp && Rede.ipProprio != null) """<p class="dica">Para ver em outro aparelho do Wi-Fi, abra http://${Rede.ipProprio}:${Servidor.PORTA}</p>""" else ""
        return """<h1 class="situacao $classe">$titulo</h1>$falha$mudou
<ul class="lista">$linhas</ul>
<p class="dica">Toque em uma câmera para assistir ao vivo.</p>
<h2>Envio e espaço</h2>
<dl><div><dt>Último envio</dt><dd>$ultimo</dd></div>
<div><dt>Aguardando envio</dt><dd>${Dados.videos(Dados.pronto).size}</dd></div>
<div><dt>Livre no celular</dt><dd>${Dados.gb(Triagem.livre().toDouble())}</dd></div>
<div><dt>Livre no Google Drive</dt><dd>${if (drive) Drive.espaco() else """<a href="/config#drive">Conectar</a>"""}</dd></div></dl>
<form method="post" action="/servico" data-espera="Aguarde">${csrf(s)}<input type="hidden" name="acao" value="$acao">
<button class="$estilo">$texto</button></form>$endereco"""
    }

    private fun data(q: Long) = Dados.hora("dd/MM", q) + " às " + Dados.hora("HH:mm", q)

    /** [f] e [erro]: o que foi digitado e o motivo, quando o salvamento falhou. */
    private fun formCamera(s: Sessao, c: Camera?, f: Map<String, String>?, erro: String): String {
        val uid = if (c != null) "c-${c.nome}-" else "nova-"
        val qual = Cameras.QUALIDADES.mapValuesTo(LinkedHashMap()) { it.value.first }
        if (c != null && Cameras.qualidade(c) == "atual") qual["atual"] = "Manter a atual"
        val sens = LinkedHashMap(Cameras.SENSIBILIDADES)
        val limiar = c?.limiar?.ifEmpty { "0.2" } ?: "0.2"
        fun v(n: String, padrao: String) = f?.get(n) ?: padrao
        val remover = if (c == null) "" else """<form method="post" action="/camera/remover" data-espera="Removendo" data-confirma="Remover a câmera ${c.nome}? Os vídeos já enviados continuam no Drive.">${csrf(s)}<input type="hidden" name="nome" value="${c.nome}"><button class="perigo">Remover câmera</button></form>"""
        return """<form method="post" action="/camera" class="camera" data-espera="Salvando">${csrf(s)}${alerta(erro)}
<input type="hidden" name="original" value="${c?.nome ?: ""}">
${campo("Nome", "nome", v("nome", c?.nome ?: ""), ajuda = if (c != null) "" else "Exemplo: garagem", extra = """autocapitalize="none" maxlength="30" required""", uid = uid)}
${campo("IP da câmera", "ip", v("ip", c?.ip ?: ""), ajuda = if (c != null) "" else "Exemplo: 192.168.0.15", extra = """inputmode="decimal" autocomplete="off" required""", uid = uid)}
${campo("Chave de acesso", "chave", tipo = "password", ajuda = if (c != null) "Já está salva. Preencha só para trocar." else "A que você criou no app Mibo ou a da etiqueta da câmera.", extra = """autocomplete="off"""" + if (c != null) "" else " required", uid = uid)}
${escolha("Qualidade", "qualidade", qual, v("qualidade", c?.let { Cameras.qualidade(it) } ?: "eco"), uid, "HD ocupa mais espaço no Drive.")}
${escolha("Sensibilidade ao movimento", "limiar", sens, v("limiar", limiar), uid, "Alta percebe pessoas mais distantes, mas envia mais vídeos à toa.")}
<div class="acoes"><button class="principal">Salvar câmera</button><button type="button" data-testar>Testar câmera</button></div>
<div class="teste" role="status" hidden></div></form>$remover"""
    }

    private fun drive(s: Sessao, local: Boolean): String {
        val d = Drive.conectado
        val situacao = if (!d) "<p>Falta conectar. Até lá, os vídeos ficam só no celular.</p>"
        else (if (Drive.recusado) """<p class="estado erro">O Google pediu para autorizar de novo</p>""" else """<p class="estado ok">Conectado</p>""") + """<form method="post" action="/drive/pasta" data-espera="Criando a pasta">${csrf(s)}
${campo("Pasta no Drive", "pasta", Dados.conf("PASTA"), ajuda = "O StorageCam cria esta pasta. Se você já tiver uma com o mesmo nome, ele cria outra.", extra = """maxlength="80" required""")}
<div class="acoes"><button class="principal">Salvar pasta</button></div></form>
<form method="post" action="/drive/testar" data-espera="Enviando">${csrf(s)}<button>Testar envio</button></form>"""
        val conectar = if (local) """<p>Escolha a sua conta e toque em Permitir. O StorageCam cria a própria pasta e só vê os arquivos que ele mesmo enviou.</p>
<form method="post" action="/drive/conectar">${csrf(s)}<button class="${if (d) "" else "principal"}">Conectar com o Google</button></form>"""
        else "<p>O login do Google é feito no celular que grava. Nele, abra o app StorageCam, entre em Configurações e toque em Conectar com o Google.</p>"
        return situacao + if (d) "<details${if (Drive.recusado) " open" else ""}><summary>Conectar de novo ou trocar de conta</summary>$conectar</details>" else conectar
    }

    fun aoVivo(s: Sessao, c: Camera) = pagina(c.nome, """<p><a class="voltar" href="/">Início</a></p><h1>${c.nome}</h1>
<div class="vidro tela"><video id="video" data-nome="${c.nome}" controls muted autoplay playsinline></video></div>
<p id="video-aviso" role="status">Conectando à câmera.</p>
<button id="video-de-novo" hidden>Tentar de novo</button>
<p class="dica">O vídeo chega com alguns segundos de atraso.</p>""", s)

    /** A tela de assistir: visões montadas pela pessoa. O desenho e os gestos ficam em visoes.js. */
    fun cameras(s: Sessao): String {
        val cams = Dados.cameras()
        if (cams.isEmpty()) return pagina("Câmeras", """<div class="vidro"><h1>Nenhuma câmera ainda</h1><p>Cadastre a primeira câmera para assistir aqui.</p>
<p><a class="botao principal" href="/config#nova">Adicionar câmera</a></p></div>""", s, "/cameras")
        val dados = org.json.JSONObject().put("csrf", s.csrf).put("visoes", Dados.lerJson("visoes.json"))
            .put("cameras", org.json.JSONArray(cams.map { org.json.JSONObject().put("id", it.num).put("nome", it.nome) }))
        return """<!doctype html><html lang="pt-BR"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><title>Câmeras | StorageCam</title>
<meta name="color-scheme" content="dark"><meta name="theme-color" content="#041c25">
<meta name="apple-mobile-web-app-capable" content="yes"><meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<link rel="preload" href="/figtree.woff2" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="/visoes.css"><link rel="manifest" href="/app.webmanifest"><link rel="icon" href="/icone.svg" type="image/svg+xml">
<script type="application/json" id="dados">${dados.toString().replace("<", "\\u003c")}</script><script src="/visoes.js" defer></script></head>
<body><main class="app" id="app"><div class="barra" id="barra"></div><div class="quadro" id="quadro"><div class="mesa" id="mesa"></div></div><div class="pe" id="pe"></div>
<div class="foco" id="foco" role="dialog" aria-modal="true" aria-label="Câmera em tela cheia" hidden></div><div class="veu" id="veu" hidden></div>
<div class="aviso" id="aviso" role="status" hidden></div></main></body></html>"""
    }

    fun config(s: Sessao, local: Boolean, f: Map<String, String>? = null, erro: String = ""): String {
        val alvo = f?.let { it["original"] ?: "" }
        val cams = Dados.cameras()
        val itens = cams.joinToString("") { c ->
            val meu = alvo == c.nome
            """<details id="camera-${c.nome}"${if (meu) " open" else ""}><summary>$lente<span><strong>${c.nome}</strong><small>${c.ip}</small></span></summary>${formCamera(s, c, if (meu) f else null, if (meu) erro else "")}</details>"""
        }.let { if (it.isEmpty()) "" else """<div class="vidro grupo">$it</div>""" }
        val horas = Dados.conf("HORAS_LOCAL")
        val dias = Dados.conf("DIAS_NUVEM")
        return pagina("Configurações", """<h1>Configurações</h1>
<section id="cameras"><h2>Câmeras</h2>$itens
<div class="procurar"><button type="button" id="procurar">Procurar câmeras na rede</button><div id="achadas" role="status" hidden></div></div>
<details class="vidro" id="nova"${if (alvo == "" || cams.isEmpty()) " open" else ""}><summary><strong>Adicionar câmera</strong></summary>${formCamera(s, null, if (alvo == "") f else null, if (alvo == "") erro else "")}</details></section>
<section id="drive"><h2>Google Drive</h2><div class="vidro">${drive(s, local)}</div></section>
<section id="gravacao"><h2>Gravação</h2><div class="vidro"><form method="post" action="/gravacao" data-espera="Salvando" data-dias="$dias">${csrf(s)}
${escolha("Guardar os vídeos no celular", "horas", HORAS, horas, ajuda = "Se faltar espaço, os mais antigos são apagados antes.")}
${escolha("Apagar vídeos do Drive", "dias", DIAS, dias, ajuda = "Os vídeos são apagados em definitivo, sem passar pela lixeira.")}
<div class="acoes"><button class="principal">Salvar gravação</button></div></form></div></section>
<section id="conta"><h2>Conta</h2><div class="vidro"><form method="post" action="/senha" data-espera="Salvando">${csrf(s)}
${campo("Usuário", "usuario", Conta.usuario, extra = USUARIO)}
${campo("Senha atual", "atual", tipo = "password", extra = """autocomplete="current-password" required""")}
${campo("Nova senha", "senha", tipo = "password", ajuda = "Pelo menos 8 caracteres.", extra = NOVA)}
${campo("Repita a nova senha", "confirma", tipo = "password", extra = """autocomplete="new-password" required""")}
<div class="acoes"><button class="principal">Trocar senha</button></div></form>
<form method="post" action="/sair">${csrf(s)}<button>Sair</button></form></div></section>""", s, "/config")
    }
}
