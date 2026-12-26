#!/usr/bin/env python3
"""Painel do StorageCam: página local para acompanhar e configurar a gravação.

Só usa a biblioteca padrão do Python. Quem grava e envia é o storagecam.sh; aqui
apenas se leem e escrevem os mesmos arquivos de configuração.
"""
import base64, contextlib, fcntl, hashlib, hmac, html, ipaddress, json, os, re, secrets, shlex, shutil, signal, socket
import subprocess, sys, tempfile, threading, time, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, unquote, urlencode, urlsplit

RAIZ = os.environ.get("STORAGECAM_DIR") or os.path.expanduser("~/.storagecam")
SCRIPT = os.environ.get("STORAGECAM_SH") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "storagecam.sh")
PORTA = int(os.environ.get("STORAGECAM_PORTA") or 8080)
CONTA = os.path.join(RAIZ, "painel.json")
CAMERAS = os.path.join(RAIZ, "cameras.txt")
CONF = os.path.join(RAIZ, "storagecam.conf")
GOOGLE_APP = os.path.join(os.path.dirname(os.path.abspath(__file__)), "google_app.json")      # registro do StorageCam
AO_VIVO = os.path.join(RAIZ, "aovivo")
GOOGLE_LOGIN = "https://accounts.google.com/o/oauth2/v2/auth"
GOOGLE_TOKEN = "https://oauth2.googleapis.com/token"

SESSAO_DURA = 7 * 86400
MAX_ERROS, BLOQUEIO = 5, 300
ITERACOES = 300_000
QUALIDADES = {"hd": ("HD", "/cam/realmonitor?channel=1&subtype=0"),
              "eco": ("Econômica", "/cam/realmonitor?channel=1&subtype=1"),
              "ic": ("Única (linha iC)", "/live/mpeg4")}
SENSIBILIDADES = {"0.1": "Alta", "0.2": "Normal", "1": "Baixa"}
HORAS = {"6": "6 horas", "12": "12 horas", "24": "24 horas", "48": "2 dias", "72": "3 dias"}
DIAS = {"0": "Nunca", "7": "Depois de 7 dias", "15": "Depois de 15 dias", "30": "Depois de 30 dias"}

e = html.escape
trava = threading.RLock()          # configuração e serviço: uma mudança por vez
trava_teste = threading.Lock()     # um teste de câmera por vez
trava_login = threading.Lock()     # uma senha por vez, para o limite de erros valer
sessoes, erros_login, pedidos_google = {}, {}, {}
drive_cache = {"em": 0, "dados": None, "espaco_em": 0, "espaco": None, "lendo": False}


class Aviso(Exception):
    """Erro com texto pronto para mostrar à pessoa."""


# ------------------------------------------------------------------ arquivos

def ler(caminho, padrao=""):
    try:
        with open(caminho, encoding="utf-8") as f:
            return f.read()
    except OSError:
        return padrao


def gravar(caminho, texto):
    fd, tmp = tempfile.mkstemp(dir=RAIZ)       # mkstemp já cria com permissão 600
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(texto)
    os.replace(tmp, caminho)


def ler_conf():
    conf = {"DESTINO": "nuvem:StorageCam", "HORAS_LOCAL": "24", "DIAS_NUVEM": "0", "LIMIAR": "0.2"}
    for linha in ler(CONF).splitlines():
        m = re.match(r"([A-Z_]+)=(.*)", linha)
        if m:
            try:
                conf[m[1]] = "".join(shlex.split(m[2]))
            except ValueError:
                pass
    return conf


def gravar_conf(**novos):
    # O arquivo é lido pelo bash: todo valor passa por shlex.quote.
    linhas = ler(CONF).splitlines()
    for chave, valor in novos.items():
        nova = f"{chave}={shlex.quote(valor)}"
        for i, linha in enumerate(linhas):
            if linha.startswith(chave + "="):
                linhas[i] = nova
                break
        else:
            linhas.append(nova)
    gravar(CONF, "\n".join(linhas) + "\n")


def ler_cameras():
    lista = []
    for linha in ler(CAMERAS).splitlines():
        p = linha.split("\t")
        if len(p) < 2 or not p[1]:
            continue
        u = urlsplit(p[1])
        caminho = u.path + ("?" + u.query if u.query else "")
        ip = (u.hostname or "") + (f":{u.port}" if u.port and u.port != 554 else "")
        qualidade = next((k for k, v in QUALIDADES.items() if v[1] == caminho), "atual")
        lista.append({"nome": p[0], "ip": ip, "chave": unquote(u.password or ""), "caminho": caminho,
                      "qualidade": qualidade, "limiar": p[2] if len(p) > 2 else "",
                      "id": p[3] if len(p) > 3 else ""})
    return lista


def gravar_cameras(lista):
    gravar(CAMERAS, "".join(f"{c['nome']}\t{url_camera(c['ip'], c['chave'], c['caminho'])}\t{c['limiar']}\t{c['id']}\n"
                            for c in lista))


@contextlib.contextmanager
def cadastro():
    """Trava entre processos: o painel e o script podem mexer no cadastro ao mesmo tempo."""
    with open(os.path.join(RAIZ, "cameras.lock"), "w") as f:
        fcntl.flock(f, fcntl.LOCK_EX)
        yield


def url_camera(ip, chave, caminho):
    return f"rtsp://admin:{quote(chave, safe='')}@{ip if ':' in ip else ip + ':554'}{caminho}"


# ------------------------------------------------------------------- serviço

def rodando():
    pid = ler(os.path.join(RAIZ, "storagecam.pid")).strip()
    if not pid.isdigit():
        return False
    r = subprocess.run(["ps", "-p", pid, "-o", "args="], capture_output=True, text=True)
    return bool(re.search(r"storagecam.* rodar\s*$", r.stdout))


def servico(comando):
    r = subprocess.run(["bash", SCRIPT, comando], stdin=subprocess.DEVNULL, capture_output=True,
                       text=True, timeout=60, start_new_session=True)
    if r.returncode:
        raise Aviso("Não consegui " + ("iniciar" if comando == "iniciar" else "parar") +
                    " a gravação. Tente de novo em alguns segundos.")


def reaplicar():
    """Reinicia a gravação, se estiver ligada, para valer a nova configuração."""
    if rodando():
        servico("parar")
        if ler_cameras():
            servico("iniciar")
        return True
    return False


def contar(pasta):
    return sum(f.endswith(".mp4") for _, _, fs in os.walk(os.path.join(RAIZ, pasta)) for f in fs)


def gb(n):
    return f"{n / 1e9:.1f}".replace(".", ",") + " GB"


# ------------------------------------------------------------------- câmeras

def validar_ip(texto):
    m = re.fullmatch(r"(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?", texto.strip())
    try:
        ip = ipaddress.IPv4Address(m[1])
    except (TypeError, ValueError):
        raise Aviso("Digite um IP como 192.168.0.15.")
    if not ip.is_private or (m[2] and not 0 < int(m[2]) < 65536):
        raise Aviso("Use o IP da câmera na sua rede, como 192.168.0.15.")
    return str(ip) + (f":{int(m[2])}" if m[2] else "")


def identificar(ip, espera=2.5):
    """Código próprio da câmera, que ela informa sem pedir senha. "" se não é câmera; None se não responde."""
    host, _, porta = ip.partition(":")
    try:
        with socket.create_connection((host, int(porta or 554)), espera) as c:
            c.settimeout(4)
            c.sendall(f"DESCRIBE rtsp://{ip}/cam/realmonitor?channel=1&subtype=0 RTSP/1.0\r\n"
                      "CSeq: 1\r\nAccept: application/sdp\r\n\r\n".encode())
            m = re.search(r'realm="Login to (\w{6,64})"', c.recv(4096).decode("latin-1"))
            return m[1] if m else ""
    except (OSError, ValueError):
        return None


def varrer(perto=()):
    """Procura câmeras na rede do celular e na rede dos IPs em "perto". Devolve {código: ip}."""
    alvos = [a for a in os.environ.get("STORAGECAM_ALVOS", "").split(",") if a]      # só para testes
    if not alvos:
        bases = {c.partition(":")[0] for c in perto}
        with contextlib.suppress(OSError), socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))      # não envia nada: só revela o IP deste aparelho
            bases.add(s.getsockname()[0])
        redes = {ipaddress.ip_network(b + "/24", strict=False) for b in bases if ipaddress.ip_address(b).is_private}
        alvos = [str(h) for n in redes if not n.is_loopback for h in n.hosts()]
    with ThreadPoolExecutor(128) as ex:
        return {codigo: ip for ip, codigo in zip(alvos, ex.map(identificar, alvos)) if codigo}


def macs():
    """MAC por IP, só como informação. O Android pode negar; aí fica vazio."""
    try:
        r = subprocess.run(["ip", "neigh"], capture_output=True, text=True, timeout=5)
        return dict(re.findall(r"^(\S+) .*lladdr (\S+)", r.stdout, re.M))
    except (OSError, subprocess.TimeoutExpired):
        return {}


def trocar_ip(nome, codigo, ip):
    with cadastro():
        lista = ler_cameras()
        for c in lista:
            if c["nome"] == nome and c["id"] in ("", codigo) and (c["ip"] != ip or not c["id"]):
                mudou = c["ip"] != ip
                c.update(ip=ip, id=codigo)
                gravar_cameras(lista)
                if mudou:
                    gravar(os.path.join(RAIZ, "estado", nome + ".mudou"), f"{ip}\t{int(time.time())}")
                return mudou
    return False


def localizar(nome, buscar):
    """Chamado pelo script antes de gravar. Confere se o IP ainda é desta câmera e, se não for,
    procura o código dela na rede. Devolve 0 (pode conectar), 3 (mudou de IP) ou 4 (é outro aparelho)."""
    c = next((c for c in ler_cameras() if c["nome"] == nome), None)
    if not c:
        return 0
    atual = identificar(c["ip"])
    if not c["id"]:
        if atual and all(o["id"] != atual for o in ler_cameras()):
            trocar_ip(nome, atual, c["ip"])
        return 0
    if atual == c["id"]:
        return 0
    if atual is not None or buscar:
        ip = varrer([c["ip"]]).get(c["id"])
        if ip and trocar_ip(nome, c["id"], ip):
            return 3
    return 0 if atual is None else 4


def procurar():
    cams = ler_cameras()
    achadas, mac = varrer([c["ip"] for c in cams]), macs()
    por_id, por_ip = {c["id"]: c for c in cams if c["id"]}, {c["ip"]: c for c in cams if not c["id"]}
    lista = []
    for codigo, ip in sorted(achadas.items(), key=lambda x: [int(n) for n in re.findall(r"\d+", x[1])]):
        c = por_id.get(codigo) or por_ip.get(ip)
        if c:
            trocar_ip(c["nome"], codigo, ip)
        lista.append({"ip": ip, "mac": mac.get(ip, ""), "nome": c["nome"] if c else ""})
    return lista


def dados_camera(f):
    """Lê ip e chave do formulário. Chave em branco mantém a que já está salva."""
    ip, chave = validar_ip(f.get("ip", "")), f.get("chave", "")
    salva = next((c for c in ler_cameras() if c["nome"] == f.get("original")), None)
    if f.get("original") and not salva:
        raise Aviso("Esta câmera não existe mais. Recarregue a página.")
    if not chave and salva:
        # A chave guardada só pode ir para o IP a que ela já pertence.
        if salva["ip"] != ip:
            raise Aviso("Digite a chave de acesso de novo, porque o IP mudou.")
        chave = salva["chave"]
    if not chave:
        raise Aviso("Digite a chave de acesso da câmera.")
    if len(chave) > 64 or not chave.isprintable():
        raise Aviso("A chave de acesso tem caracteres inválidos.")
    return ip, chave, salva


def salvar_camera(f):
    nome = f.get("nome", "").strip().lower().replace(" ", "-")
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,29}", nome):
        raise Aviso("No nome, use só letras sem acento, números e hífen.")
    ip, chave, salva = dados_camera(f)
    q, limiar = f.get("qualidade"), f.get("limiar", "")
    if q == "atual" and salva:
        caminho = salva["caminho"]
    elif q in QUALIDADES:
        caminho = QUALIDADES[q][1]
    else:
        raise Aviso("Escolha a qualidade.")
    if limiar not in SENSIBILIDADES and not (salva and limiar == salva["limiar"]):
        raise Aviso("Escolha a sensibilidade.")
    codigo = identificar(ip) or (salva["id"] if salva and salva["ip"] == ip else "")
    with cadastro():
        lista = ler_cameras()
        outras = [c for c in lista if c["nome"] != f.get("original")]
        if any(c["nome"] == nome for c in outras):
            raise Aviso(f"Já existe uma câmera chamada {nome}.")
        dona = next((c["nome"] for c in outras if codigo and c["id"] == codigo), None)
        if dona:
            raise Aviso(f"Esta câmera já está cadastrada como {dona}.")
        nova = {"nome": nome, "ip": ip, "chave": chave, "caminho": caminho, "limiar": limiar, "id": codigo}
        if salva:
            lista = [nova if c["nome"] == salva["nome"] else c for c in lista]
        else:
            lista.append(nova)
        gravar_cameras(lista)
    return nome


def testar_camera(ip, chave, salvo=None):
    host, _, porta = ip.partition(":")
    try:
        socket.create_connection((host, int(porta or 554)), 5).close()
    except OSError:
        raise Aviso("Não encontrei a câmera neste IP. Confira se ela está ligada e se o IP está certo.")
    medidas, foto = [], None
    with tempfile.TemporaryDirectory(dir=RAIZ) as pasta:
        video, imagem = os.path.join(pasta, "t.mp4"), os.path.join(pasta, "t.jpg")
        opcoes = [QUALIDADES["hd"], QUALIDADES["eco"], QUALIDADES["ic"]]
        if salvo and salvo not in [c for _, c in opcoes]:
            opcoes.insert(0, ("Atual", salvo))
        for rotulo, caminho in opcoes:
            if medidas and caminho == QUALIDADES["ic"][1]:
                break      # só interessa quando as outras não existem
            if os.path.exists(video):
                os.remove(video)
            base = ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error"]
            try:
                r = subprocess.run(base + ["-rtsp_transport", "tcp", "-timeout", "8000000", "-i",
                                   url_camera(ip, chave, caminho), "-t", "6", "-map", "0:v:0", "-c", "copy", video],
                                   stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=30)
            except subprocess.TimeoutExpired:
                continue
            if "401 Unauthorized" in r.stderr:      # não insiste: a câmera bloqueia após várias recusas
                raise Aviso("A câmera recusou a chave de acesso. Confira a chave antes de testar de novo.")
            if not os.path.exists(video) or not os.path.getsize(video):
                continue
            info = subprocess.run(["ffmpeg", "-hide_banner", "-i", video], stdin=subprocess.DEVNULL,
                                  capture_output=True, text=True).stderr
            m = re.search(r"Video:.*?(\d{3,4}x\d{3,4})", info)
            medidas.append({"qualidade": rotulo, "resolucao": m[1] if m else "?",
                            "gb": gb(os.path.getsize(video) / 6 * 86400)})
            if not foto:
                subprocess.run(base + ["-i", video, "-frames:v", "1", "-vf", "scale=640:-2", "-q:v", "5", imagem],
                               stdin=subprocess.DEVNULL, capture_output=True)
                if os.path.exists(imagem):
                    with open(imagem, "rb") as f:
                        foto = "data:image/jpeg;base64," + base64.b64encode(f.read()).decode()
    if not medidas:
        raise Aviso("A câmera respondeu, mas não enviou vídeo. Reinicie a câmera e teste de novo.")
    return {"foto": foto, "medidas": medidas}


# ------------------------------------------------------------------- ao vivo

class AoVivo:
    """Um ffmpeg por câmera assistida, sem recompressão. Para sozinho quando ninguém pede o vídeo."""
    LIMITE, OCIOSO = 2, 15

    def __init__(self):
        self.trava, self.ativos = threading.RLock(), {}

    def limpar_sobras(self):
        # Se o painel morreu de repente, o ffmpeg dele pode ter ficado para trás.
        with contextlib.suppress(OSError):
            for arq in os.listdir(AO_VIVO):
                pid = ler(os.path.join(AO_VIVO, arq, "pid")).strip()
                if pid.isdigit() and AO_VIVO in subprocess.run(["ps", "-p", pid, "-o", "args="], capture_output=True, text=True).stdout:
                    with contextlib.suppress(OSError):
                        os.kill(int(pid), signal.SIGKILL)
        shutil.rmtree(AO_VIVO, ignore_errors=True)

    def iniciar(self, c):
        with self.trava:
            a = self.ativos.get(c["nome"])
            if a and a["proc"].poll() is None:
                a["visto"] = time.time()
                return
            self.parar(c["nome"])
            if len(self.ativos) >= self.LIMITE:
                raise Aviso("Já há duas câmeras sendo assistidas. Feche uma delas e tente de novo.")
            pasta = os.path.join(AO_VIVO, c["nome"])
            os.makedirs(pasta, exist_ok=True)
            caminho = QUALIDADES["eco"][1] if c["caminho"].startswith("/cam/realmonitor") else c["caminho"]
            with open(os.path.join(pasta, "erro.log"), "w") as log:
                proc = subprocess.Popen(
                    ["ffmpeg", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp", "-timeout", "10000000",
                     "-i", url_camera(c["ip"], c["chave"], caminho), "-t", "3600", "-map", "0:v:0", "-map", "0:a:0?",
                     "-c:v", "copy", "-c:a", "aac", "-b:a", "32k", "-ac", "1", "-f", "hls", "-hls_time", "1",
                     "-hls_list_size", "8", "-hls_delete_threshold", "4",
                     "-hls_flags", "delete_segments+independent_segments+omit_endlist", "-hls_segment_type", "fmp4",
                     "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", os.path.join(pasta, "s%d.m4s"),
                     os.path.join(pasta, "lista.m3u8")], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=log)
            gravar(os.path.join(pasta, "pid"), str(proc.pid))
            self.ativos[c["nome"]] = {"proc": proc, "visto": time.time(), "pasta": pasta}

    def parar(self, nome):
        with self.trava:
            a = self.ativos.pop(nome, None)
            if not a:
                return
            a["proc"].terminate()
            try:
                a["proc"].wait(3)
            except subprocess.TimeoutExpired:
                a["proc"].kill()
                a["proc"].wait()
            shutil.rmtree(a["pasta"], ignore_errors=True)

    def estado(self, nome):
        with self.trava:
            a = self.ativos.get(nome)
            if not a:
                return {"erro": "A transmissão parou."}
            a["visto"] = time.time()
            if a["proc"].poll() is not None:
                recusou = "401 Unauthorized" in ler(os.path.join(a["pasta"], "erro.log"))
                self.parar(nome)
                return {"erro": "A câmera recusou a chave de acesso." if recusou else
                        "A câmera não enviou o vídeo. Confira se ela está ligada."}
            if not os.path.exists(os.path.join(a["pasta"], "lista.m3u8")):
                return {"pronto": False}
            with open(os.path.join(a["pasta"], "init.mp4"), "rb") as f:
                ini = f.read()
            i = ini.find(b"avcC")
            codecs = ("avc1." + ini[i + 5:i + 8].hex() + (",mp4a.40.2" if b"mp4a" in ini else "")) if i > 0 else ""
            return {"pronto": True, "codecs": codecs}

    def arquivo(self, nome, arq):
        with self.trava:
            a = self.ativos.get(nome)
            if not a or not re.fullmatch(r"lista\.m3u8|init\.mp4|s\d+\.m4s", arq):
                return None
            a["visto"] = time.time()
        try:
            with open(os.path.join(a["pasta"], arq), "rb") as f:
                return f.read()
        except OSError:
            return None

    def vigiar(self):
        while True:
            time.sleep(3)
            with self.trava:
                for nome in [n for n, a in self.ativos.items() if time.time() - a["visto"] > self.OCIOSO]:
                    self.parar(nome)

    def encerrar(self):
        for nome in list(self.ativos):
            self.parar(nome)


ao_vivo = AoVivo()


# -------------------------------------------------------------- Google Drive

def rclone(*args, t=60, entrada=None):
    return subprocess.run(["rclone", *args], input=entrada or "", capture_output=True, text=True, timeout=t)


def nuvem():
    """Conexão "nuvem" do rclone, ou None. Guardada por 30s para a tela abrir rápido."""
    if time.time() - drive_cache["em"] > 30:
        try:
            dados = json.loads(rclone("config", "dump", t=20).stdout or "{}").get("nuvem")
        except (ValueError, OSError, subprocess.TimeoutExpired):
            dados = None
        if dados and dados.get("type") == "drive" and not dados.get("token"):
            dados = None
        drive_cache.update(em=time.time(), dados=dados)
    return drive_cache["dados"]


def espaco_drive():
    """Espaço livre, buscado em segundo plano para nunca segurar a tela."""
    def buscar():
        try:
            livre = json.loads(rclone("about", "nuvem:", "--json", t=40).stdout or "{}").get("free")
        except (ValueError, OSError, subprocess.TimeoutExpired):
            livre = None
        drive_cache.update(espaco=livre, espaco_em=time.time(), lendo=False)
    if time.time() - drive_cache["espaco_em"] > 600 and not drive_cache["lendo"]:
        drive_cache["lendo"] = True
        threading.Thread(target=buscar, daemon=True).start()
    return drive_cache["espaco"]


def esquecer_drive():
    drive_cache.update(em=0, espaco_em=0, espaco=None)


def pasta_atual():
    return ler_conf()["DESTINO"].partition(":")[2]


def salvar_pasta(nome):
    nome = nome.strip().strip("/")
    if len(nome) > 80 or not re.fullmatch(r"\w[\w ().+-]*(/\w[\w ().+-]*)*", nome) or re.search(r" (/|$)", nome):
        raise Aviso("No nome da pasta, use letras, números, espaço, ponto, hífen e parênteses.")
    if not nuvem():
        raise Aviso("Conecte o Google Drive antes de escolher a pasta.")
    if rclone("mkdir", "nuvem:" + nome).returncode:
        raise Aviso("Não consegui criar a pasta no Google Drive. Confira a internet e a conexão com o Google.")
    gravar_conf(DESTINO="nuvem:" + nome)


def testar_envio():
    if not nuvem():
        raise Aviso("Conecte o Google Drive antes de testar.")
    alvo = ler_conf()["DESTINO"] + "/teste-storagecam.txt"
    if rclone("rcat", alvo, entrada="Teste do StorageCam\n").returncode:
        raise Aviso("O envio falhou. Confira a internet ou conecte o Google Drive de novo.")
    rclone("deletefile", alvo)


def ler_google():
    """Registro do StorageCam no Google, que vem junto com o app."""
    try:
        g = json.loads(ler(GOOGLE_APP) or "{}")
    except ValueError:
        g = {}
    return g.get("client_id", ""), g.get("client_secret", "")


def comecar_google():
    cid, seg = ler_google()
    if not cid or not seg:
        raise Aviso("Esta instalação está incompleta: falta o registro do Google. Atualize o StorageCam.")
    estado, verificador = secrets.token_urlsafe(32), secrets.token_urlsafe(48)
    volta = f"http://127.0.0.1:{PORTA}/"
    for k in [k for k, v in pedidos_google.items() if v["ate"] < time.time()]:
        pedidos_google.pop(k, None)
    pedidos_google[estado] = {"id": cid, "segredo": seg, "ver": verificador, "volta": volta, "ate": time.time() + 900}
    desafio = base64.urlsafe_b64encode(hashlib.sha256(verificador.encode()).digest()).rstrip(b"=").decode()
    # drive.file: só dá acesso aos arquivos criados pelo próprio StorageCam.
    return GOOGLE_LOGIN + "?" + urlencode({
        "client_id": cid, "redirect_uri": volta, "response_type": "code", "state": estado,
        "scope": "https://www.googleapis.com/auth/drive.file", "access_type": "offline", "prompt": "consent",
        "code_challenge": desafio, "code_challenge_method": "S256"})


def terminar_google(q):
    p = pedidos_google.pop(q.get("state", ""), None)
    if not p or p["ate"] < time.time():
        raise Aviso("Este pedido de autorização venceu. Comece de novo em Configurações.")
    if "code" not in q:
        raise Aviso("A autorização foi cancelada no Google.")
    corpo = urlencode({"code": q["code"], "client_id": p["id"], "client_secret": p["segredo"],
                       "redirect_uri": p["volta"], "grant_type": "authorization_code",
                       "code_verifier": p["ver"]}).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(GOOGLE_TOKEN, corpo), timeout=30) as r:
            t = json.load(r)
    except (OSError, ValueError):
        raise Aviso("O Google não aceitou a autorização. Tente conectar de novo.")
    if not t.get("refresh_token"):
        raise Aviso("O Google não liberou o acesso permanente. Tente conectar de novo.")
    vence = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + int(t.get("expires_in", 3600)) - 60))
    token = json.dumps({"access_token": t["access_token"], "token_type": "Bearer",
                        "refresh_token": t["refresh_token"], "expiry": vence})
    with trava:
        r = rclone("config", "create", "nuvem", "drive", "scope=drive.file", "client_id=" + p["id"],
                   "client_secret=" + p["segredo"], "token=" + token, "--non-interactive")
        esquecer_drive()
        if r.returncode:
            raise Aviso("Não consegui salvar a conexão com o Google Drive.")
        # Daqui em diante já está conectado: o que falhar vira ressalva, não erro.
        try:
            salvar_pasta(pasta_atual() or "StorageCam")
        except (Aviso, subprocess.TimeoutExpired):
            return ("Conectado, mas sem a pasta", "O Google autorizou, mas não consegui criar a pasta. Confira a "
                    "internet e se há espaço no Drive e salve a pasta em Configurações.")
        try:
            reaplicar()
        except (Aviso, subprocess.TimeoutExpired):
            return ("Google Drive conectado", "Falta só reiniciar a gravação: pare e inicie de novo na tela Início.")
    return "Google Drive conectado", "Os vídeos com movimento já podem ser enviados."


# --------------------------------------------------------------------- conta

def ler_conta():
    try:
        return json.loads(ler(CONTA) or "null")
    except ValueError:
        return None


def resumo(senha, sal):
    return hashlib.pbkdf2_hmac("sha256", senha.encode(), bytes.fromhex(sal), ITERACOES).hex()


def gravar_conta(usuario, senha, confirma):
    usuario = usuario.strip()
    if not re.fullmatch(r"[\w.@-]{1,40}", usuario):
        raise Aviso("No usuário, use letras, números, ponto ou hífen, sem espaços.")
    if len(senha) < 8:
        raise Aviso("A senha precisa ter pelo menos 8 caracteres.")
    if senha != confirma:
        raise Aviso("As duas senhas estão diferentes.")
    sal = secrets.token_hex(16)
    # "id" muda a cada troca de senha e derruba as sessões abertas.
    gravar(CONTA, json.dumps({"id": secrets.token_hex(8), "usuario": usuario, "sal": sal, "hash": resumo(senha, sal)}))


def confere(usuario, senha):
    c = ler_conta()
    if not c:
        return False
    certo = hmac.compare_digest(resumo(senha, c["sal"]), c["hash"])
    return hmac.compare_digest(usuario.strip().encode(), c["usuario"].encode()) and certo


def bloqueado(ip):
    n, desde = erros_login.get(ip, (0, 0))
    return n >= MAX_ERROS and time.time() - desde < BLOQUEIO


def errou(ip):
    n, desde = erros_login.get(ip, (0, 0))
    if time.time() - desde > BLOQUEIO:
        n = 0
    erros_login[ip] = (n + 1, time.time())


def conferir_com_limite(ip, usuario, senha):
    """True ou False para a senha; None quando o aparelho está bloqueado."""
    with trava_login:
        if bloqueado(ip):
            return None
        if confere(usuario, senha):
            erros_login.pop(ip, None)
            return True
        errou(ip)
        return False


# --------------------------------------------------------------------- telas

def pagina(titulo, corpo, sessao=None, aqui=""):
    menu = ""
    if sessao:
        itens = "".join(f'<a href="{h}"{" aria-current=page" if h == aqui else ""}>{icone}{t}</a>'
                        for h, t, icone in (("/", "Início", ICONE_INICIO), ("/config", "Configurações", ICONE_CONFIG)))
        menu = f'<nav aria-label="Principal">{itens}</nav>'
    aviso = ""
    if sessao and sessao.get("aviso"):
        tipo, texto = sessao.pop("aviso")
        aviso = f'<p class="aviso {tipo}" role="{"alert" if tipo == "erro" else "status"}">{e(texto)}</p>'
    return f"""<!doctype html><html lang="pt-BR"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><title>{e(titulo)} | StorageCam</title>
<meta name="csrf" content="{sessao["csrf"] if sessao else ""}"><meta name="color-scheme" content="light dark">
<meta name="theme-color" media="(prefers-color-scheme:light)" content="#f1f7f7"><meta name="theme-color" media="(prefers-color-scheme:dark)" content="#041c25">
<meta name="apple-mobile-web-app-capable" content="yes"><meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<link rel="preload" href="/figtree.woff2" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="/estilo.css"><link rel="manifest" href="/app.webmanifest"><link rel="icon" href="/icone.svg" type="image/svg+xml">
<script src="/app.js" defer></script></head><body>
<header><div class="faixa"><span class="marca">{LOGO}</span></div></header>{menu}
<main class="faixa">{aviso}{"" if sessao else CAPA}{corpo}</main></body></html>"""


def campo(rotulo, nome, valor="", tipo="text", ajuda="", extra="", uid=""):
    i = f"{uid}{nome}"
    dica = f'<small id="{i}-dica">{ajuda}</small>' if ajuda else ""
    desc = f' aria-describedby="{i}-dica"' if ajuda else ""
    return (f'<div class="campo"><label for="{i}">{rotulo}</label>'
            f'<input id="{i}" name="{nome}" type="{tipo}" value="{e(valor)}"{desc} {extra}>{dica}</div>')


def escolha(rotulo, nome, opcoes, atual, uid="", ajuda=""):
    i = f"{uid}{nome}"
    dica = f'<small id="{i}-dica">{ajuda}</small>' if ajuda else ""
    desc = f' aria-describedby="{i}-dica"' if ajuda else ""
    itens = "".join(f'<option value="{e(k)}"{" selected" if k == atual else ""}>{e(v)}</option>'
                    for k, v in opcoes.items())
    return f'<div class="campo"><label for="{i}">{rotulo}</label><select id="{i}" name="{nome}"{desc}>{itens}</select>{dica}</div>'


def csrf(s):
    return f'<input type="hidden" name="csrf" value="{s["csrf"]}">'


def tela_entrar(usuario="", erro=""):
    aviso = f'<p class="aviso erro" role="alert">{e(erro)}</p>' if erro else ""
    return pagina("Entrar", f"""<div class="estreito vidro"><h1>Entrar</h1>{aviso}<form method="post" action="/entrar">
{campo("Usuário", "usuario", usuario, extra='autocomplete="username" autocapitalize="none" required')}
{campo("Senha", "senha", tipo="password", extra='autocomplete="current-password" required')}
<button class="principal">Entrar</button></form></div>""")


def tela_criar(local, usuario="", erro=""):
    if not local:
        return pagina("Primeiro acesso", f"""<div class="estreito vidro"><h1>Primeiro acesso</h1>
<p>O usuário e a senha são criados no próprio celular que grava as câmeras.</p>
<p>Nele, abra o Chrome em <strong>http://127.0.0.1:{PORTA}</strong> e depois volte aqui para entrar.</p></div>""")
    aviso = f'<p class="aviso erro" role="alert">{e(erro)}</p>' if erro else ""
    return pagina("Criar acesso", f"""<div class="estreito vidro"><h1>Criar acesso</h1>
<p>Este usuário e senha abrem o painel em qualquer aparelho do seu Wi-Fi.</p>{aviso}
<form method="post" action="/criar">
{campo("Usuário", "usuario", usuario, extra='autocomplete="username" autocapitalize="none" required')}
{campo("Senha", "senha", tipo="password", ajuda="Pelo menos 8 caracteres. Use uma senha que não seja de outra conta.", extra='autocomplete="new-password" minlength="8" required')}
{campo("Repita a senha", "confirma", tipo="password", extra='autocomplete="new-password" required')}
<button class="principal">Criar acesso</button></form></div>""")


def estado_camera(c, ligado):
    base = os.path.join(RAIZ, "estado", c["nome"])
    if not ligado:
        return "parado", "Parada"
    try:       # o script renova este arquivo a cada 5s; velho quer dizer tarefa morta
        if time.time() - os.path.getmtime(base + ".ok") < 30:
            return "ok", "Gravando"
    except OSError:
        pass
    if ler(base + ".erro").strip() == "chave":
        return "erro", "Chave recusada"
    try:       # logo após iniciar, ainda não dá para dizer que falhou
        if time.time() - os.path.getmtime(os.path.join(RAIZ, "storagecam.pid")) < 30:
            return "parado", "Conectando"
    except OSError:
        pass
    return "erro", "Sem vídeo"


def bloco_situacao(s):
    cams, ligado = ler_cameras(), rodando()
    if not cams:
        return """<h1>Nenhuma câmera ainda</h1><p>Cadastre a primeira câmera para começar a gravar.</p>
<p><a class="botao principal" href="/config#nova">Adicionar câmera</a></p>"""
    linhas, boas, conectando, mudou = "", 0, False, ""
    for c in cams:
        tipo, texto = estado_camera(c, ligado)
        boas += tipo == "ok"
        conectando |= texto == "Conectando"
        linhas += (f'<li><a href="/ao-vivo/{e(c["nome"])}" aria-label="Assistir {e(c["nome"])} ao vivo. {texto}">{LENTE if tipo == "ok" else LENTE.replace("lente", "lente apagada", 1)}<span>'
                   f'<strong>{e(c["nome"])}</strong><span class="detalhe"><span class="estado {tipo}">{texto}</span> '
                   f'<small>{e(c["ip"])}</small></span></span></a></li>')
        ip, _, quando = ler(os.path.join(RAIZ, "estado", c["nome"] + ".mudou")).partition("\t")
        if quando.isdigit() and time.time() - int(quando) < 86400:
            mudou += (f'<p class="aviso ok">{e(c["nome"])} mudou para {e(ip)} em '
                      f'{time.strftime("%d/%m às %H:%M", time.localtime(int(quando)))}. O cadastro já foi atualizado.</p>')
    n = len(cams)
    if not ligado:
        titulo, classe = "Gravação parada", "erro"
    elif boas == n:
        titulo, classe = ("Gravando a câmera" if n == 1 else f"Gravando as {n} câmeras"), "ok"
    elif conectando:
        titulo, classe = "Conectando às câmeras", ""
    elif not boas:
        titulo, classe = "Nenhuma câmera gravando", "erro"
    else:
        titulo, classe = f"Gravando {boas} de {n} câmeras", "erro"
    drive, falha = nuvem(), ""
    if drive and os.path.exists(os.path.join(RAIZ, "estado", "envio.erro")):
        falha = ('<p class="aviso erro">O último envio ao Drive falhou. Os vídeos estão guardados no celular e serão '
                 'enviados de novo. Se continuar, confira a internet e o espaço no Drive.</p>')
    if drive:
        livre = espaco_drive()
        no_drive = gb(livre) if livre is not None else ("Consultando" if drive_cache["lendo"] else "Não informado")
    else:
        no_drive = '<a href="/config#drive">Conectar</a>'
    disco = os.statvfs(RAIZ)
    ultimo = ler(os.path.join(RAIZ, "ultimo-envio")).strip()
    try:
        ultimo = time.strftime("%d/%m às %H:%M", time.strptime(ultimo, "%Y-%m-%d %H:%M:%S"))
    except ValueError:
        ultimo = "Nenhum ainda"
    acao = ("parar", "Parar gravação", "") if ligado else ("iniciar", "Iniciar gravação", "principal")
    return f"""<h1 class="situacao {classe}">{titulo}</h1>{falha}{mudou}
<ul class="lista">{linhas}</ul>
<p class="dica">Toque em uma câmera para assistir ao vivo.</p>
<h2>Envio e espaço</h2>
<dl><div><dt>Último envio</dt><dd>{ultimo}</dd></div>
<div><dt>Aguardando envio</dt><dd>{contar("pronto")}</dd></div>
<div><dt>Livre no celular</dt><dd>{gb(disco.f_bavail * disco.f_frsize)}</dd></div>
<div><dt>Livre no Google Drive</dt><dd>{no_drive}</dd></div></dl>
<form method="post" action="/servico" data-espera="Aguarde">{csrf(s)}<input type="hidden" name="acao" value="{acao[0]}">
<button class="{acao[2]}">{acao[1]}</button></form>"""


def form_camera(s, c=None, f=None, erro=""):
    """f e erro: o que foi digitado e o motivo, quando o salvamento falhou."""
    uid = f"c-{c['nome']}-" if c else "nova-"
    qual = {k: v[0] for k, v in QUALIDADES.items()}
    if c and c["qualidade"] == "atual":
        qual["atual"] = "Manter a atual"
    sens, lim = dict(SENSIBILIDADES), (c["limiar"] or ler_conf()["LIMIAR"]) if c else "0.2"
    if lim not in sens:
        sens[lim if c["limiar"] else ""] = f"Personalizada ({lim}%)"
        lim = lim if c["limiar"] else ""
    v = {"nome": c["nome"] if c else "", "ip": c["ip"] if c else "", "qualidade": c["qualidade"] if c else "eco", "limiar": lim}
    v.update({k: f[k] for k in v if f and k in f})
    aviso = f'<p class="aviso erro" role="alert">{e(erro)}</p>' if erro else ""
    remover = (f'<form method="post" action="/camera/remover" data-espera="Removendo" data-confirma="Remover a câmera {e(c["nome"])}? '
               f'Os vídeos já enviados continuam no Drive.">{csrf(s)}<input type="hidden" name="nome" value="{e(c["nome"])}">'
               f'<button class="perigo">Remover câmera</button></form>') if c else ""
    return f"""<form method="post" action="/camera" class="camera" data-espera="Salvando">{csrf(s)}{aviso}
<input type="hidden" name="original" value="{e(c["nome"]) if c else ""}">
{campo("Nome", "nome", v["nome"], ajuda="" if c else "Exemplo: garagem", extra='autocapitalize="none" maxlength="30" required', uid=uid)}
{campo("IP da câmera", "ip", v["ip"], ajuda="" if c else "Exemplo: 192.168.0.15", extra='inputmode="decimal" autocomplete="off" required', uid=uid)}
{campo("Chave de acesso", "chave", tipo="password", ajuda="Já está salva. Preencha só para trocar." if c else "A que você criou no app Mibo ou a da etiqueta da câmera.", extra='autocomplete="off"' + ("" if c else " required"), uid=uid)}
{escolha("Qualidade", "qualidade", qual, v["qualidade"], uid, "HD ocupa mais espaço no Drive.")}
{escolha("Sensibilidade ao movimento", "limiar", sens, v["limiar"], uid, "Alta percebe pessoas mais distantes, mas envia mais vídeos à toa.")}
<div class="acoes"><button class="principal">Salvar câmera</button><button type="button" data-testar>Testar câmera</button></div>
<div class="teste" role="status" hidden></div></form>{remover}"""


def bloco_drive(s, local):
    d = nuvem()
    if not d:
        situacao = '<p>Falta conectar. Até lá, os vídeos ficam só no celular.</p>'
        pasta = ""
    else:
        situacao = '<p class="estado ok">Conectado</p>'
        pasta = f"""<form method="post" action="/drive/pasta" data-espera="Criando a pasta">{csrf(s)}
{campo("Pasta no Drive", "pasta", pasta_atual(), ajuda="O StorageCam cria esta pasta. Se você já tiver uma com o mesmo nome, ele cria outra.", extra='maxlength="80" required')}
<div class="acoes"><button class="principal">Salvar pasta</button></div></form>
<form method="post" action="/drive/testar" data-espera="Enviando">{csrf(s)}<button>Testar envio</button></form>"""
    if local:
        conectar = f"""<p>Escolha a sua conta e toque em Permitir. O StorageCam cria a própria pasta e só vê os arquivos que ele mesmo enviou.</p>
<form method="post" action="/drive/conectar">{csrf(s)}<button class="{"" if d else "principal"}">Conectar com o Google</button></form>"""
    else:
        conectar = (f'<p>O login do Google é feito no celular que grava. Nele, abra <strong>http://127.0.0.1:{PORTA}/config</strong> '
                    'e toque em Conectar com o Google.</p>')
    if d:
        conectar = f"<details><summary>Conectar de novo ou trocar de conta</summary>{conectar}</details>"
    return situacao + pasta + conectar


def tela_ao_vivo(s, c):
    return pagina(c["nome"], f"""<p><a class="voltar" href="/">Início</a></p><h1>{e(c["nome"])}</h1>
<div class="vidro tela"><video id="video" data-nome="{e(c["nome"])}" controls muted autoplay playsinline></video></div>
<p id="video-aviso" role="status">Conectando à câmera.</p>
<button id="video-de-novo" hidden>Tentar de novo</button>
<p class="dica">O vídeo chega com alguns segundos de atraso.</p>""", s)


def tela_config(s, local, f=None, erro=""):
    alvo = f.get("original", "") if f else None
    conf, cams = ler_conf(), ler_cameras()
    itens = "".join(f'<details id="camera-{e(c["nome"])}"{" open" if alvo == c["nome"] else ""}><summary>{LENTE}<span><strong>{e(c["nome"])}</strong><small>{e(c["ip"])}</small></span></summary>'
                    f'{form_camera(s, c, *((f, erro) if alvo == c["nome"] else ()))}</details>' for c in cams)
    itens = itens and f'<div class="vidro grupo">{itens}</div>'
    horas, dias = dict(HORAS), dict(DIAS)
    horas.setdefault(conf["HORAS_LOCAL"], conf["HORAS_LOCAL"] + " horas")
    dias.setdefault(conf["DIAS_NUVEM"], f"Depois de {conf['DIAS_NUVEM']} dias")
    return pagina("Configurações", f"""<h1>Configurações</h1>
<section id="cameras"><h2>Câmeras</h2>{itens}
<div class="procurar"><button type="button" id="procurar">Procurar câmeras na rede</button><div id="achadas" role="status" hidden></div></div>
<details class="vidro" id="nova"{" open" if alvo == "" or not cams else ""}><summary><strong>Adicionar câmera</strong></summary>{form_camera(s, None, *((f, erro) if alvo == "" else ()))}</details></section>
<section id="drive"><h2>Google Drive</h2><div class="vidro">{bloco_drive(s, local)}</div></section>
<section id="gravacao"><h2>Gravação</h2><div class="vidro"><form method="post" action="/gravacao" data-espera="Salvando" data-dias="{e(conf["DIAS_NUVEM"])}">{csrf(s)}
{escolha("Guardar no celular os vídeos sem movimento", "horas", horas, conf["HORAS_LOCAL"], ajuda="Se faltar espaço, os mais antigos são apagados antes.")}
{escolha("Apagar vídeos do Drive", "dias", dias, conf["DIAS_NUVEM"], ajuda="Os vídeos são apagados em definitivo, sem passar pela lixeira.")}
<div class="acoes"><button class="principal">Salvar gravação</button></div></form></div></section>
<section id="conta"><h2>Conta</h2><div class="vidro"><form method="post" action="/senha" data-espera="Salvando">{csrf(s)}
{campo("Usuário", "usuario", ler_conta()["usuario"], extra='autocomplete="username" autocapitalize="none" required')}
{campo("Senha atual", "atual", tipo="password", extra='autocomplete="current-password" required')}
{campo("Nova senha", "senha", tipo="password", ajuda="Pelo menos 8 caracteres.", extra='autocomplete="new-password" minlength="8" required')}
{campo("Repita a nova senha", "confirma", tipo="password", extra='autocomplete="new-password" required')}
<div class="acoes"><button class="principal">Trocar senha</button></div></form>
<form method="post" action="/sair">{csrf(s)}<button>Sair</button></form></div></section>""", s, "/config")


# ------------------------------------------------------------------ servidor

class Painel(BaseHTTPRequestHandler):
    server_version, sys_version = "StorageCam", ""
    JSON = ("/camera/testar", "/camera/procurar", "/ao-vivo")
    timeout = 30

    def log_message(self, *_):
        pass

    def responder(self, corpo, tipo="text/html; charset=utf-8", codigo=200, extra=(), cache="no-store"):
        dados = corpo.encode() if isinstance(corpo, str) else corpo
        g = urlsplit(GOOGLE_LOGIN)
        self.send_response(codigo)
        for k, v in (("Content-Type", tipo), ("Content-Length", str(len(dados))), ("Cache-Control", cache),
                     ("X-Content-Type-Options", "nosniff"), ("Referrer-Policy", "same-origin"),
                     ("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; media-src 'self' blob:; frame-ancestors 'none'; "
                      f"base-uri 'none'; form-action 'self' {g.scheme}://{g.netloc}"), *extra):
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(dados)

    def ir(self, destino, extra=()):
        self.send_response(303)
        for k, v in (("Location", destino), ("Content-Length", "0"), ("Cache-Control", "no-store"), *extra):
            self.send_header(k, v)
        self.end_headers()

    @property
    def local(self):
        return self.client_address[0] == "127.0.0.1"

    def host_ok(self):
        # Só aceita IP ou localhost: impede que um site externo se passe pelo painel.
        nome = self.headers.get("Host", "").rsplit(":", 1)[0]
        return nome == "localhost" or bool(re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", nome))

    def sessao(self):
        m = re.search(r"(?:^|; )sc=([\w-]+)", self.headers.get("Cookie", ""))
        s, conta = sessoes.get(m[1]) if m else None, ler_conta()
        if not s or not conta or s["conta"] != conta["id"] or s["ate"] < time.time():
            return None
        return s

    def abrir_sessao(self):
        for k in [k for k, v in sessoes.items() if v["ate"] < time.time()]:
            sessoes.pop(k, None)
        t = secrets.token_urlsafe(32)
        sessoes[t] = {"csrf": secrets.token_urlsafe(24), "conta": ler_conta()["id"], "ate": time.time() + SESSAO_DURA}
        return ("Set-Cookie", f"sc={t}; HttpOnly; SameSite=Strict; Path=/; Max-Age={SESSAO_DURA}")

    def do_GET(self):
        if not self.host_ok():
            return self.responder("Endereço inválido", codigo=400)
        u = urlsplit(self.path)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        fixos = {"/estilo.css": (ESTILO, "text/css; charset=utf-8"), "/app.js": (SCRIPT_JS, "text/javascript; charset=utf-8"),
                 "/icone.svg": (icone(112), "image/svg+xml"), "/icone-app.svg": (icone(0), "image/svg+xml"), "/app.webmanifest": (MANIFESTO, "application/manifest+json")}
        if u.path == "/figtree.woff2":       # nunca muda: fica guardada no navegador, sem piscar a cada tela
            return self.responder(FIGTREE, "font/woff2", cache="public, max-age=31536000, immutable")
        if u.path in fixos:
            return self.responder(*fixos[u.path])
        if u.path == "/" and "state" in q and self.local:
            # Volta do Google: o navegador não manda o cookie, quem autentica é o "state".
            try:
                titulo, texto = terminar_google(q)
            except (Aviso, subprocess.TimeoutExpired) as x:
                titulo = "Google Drive não conectado"
                texto = str(x) if isinstance(x, Aviso) else "O Google Drive demorou para responder. Tente de novo."
            return self.responder(pagina(titulo, f'<div class="estreito vidro"><h1>{titulo}</h1><p>{e(texto)}</p>'
                                         '<p><a class="botao principal" href="/config#drive">Voltar às configurações</a></p></div>'))
        s = self.sessao()
        if u.path != "/situacao" and not ler_conta():
            return self.responder(tela_criar(self.local))
        if u.path == "/situacao":
            return self.responder(bloco_situacao(s)) if s else self.responder("", codigo=401)
        if not s and u.path.startswith("/ao-vivo/"):
            return self.responder("", codigo=401) if u.path.count("/") > 2 else self.ir("/entrar")
        if not s:
            return self.responder(tela_entrar()) if u.path == "/entrar" else self.ir("/entrar")
        if u.path == "/":
            return self.responder(pagina("Início", f'<div id="situacao" class="vidro">{bloco_situacao(s)}</div>'
                                         '<p id="offline" class="aviso erro" role="alert" hidden>Sem contato com o celular. Os dados acima podem estar desatualizados.</p>', s, "/"))
        if u.path == "/config":
            return self.responder(tela_config(s, self.local))
        m = re.fullmatch(r"/ao-vivo/([a-z0-9-]+)(?:/([\w.]+))?", u.path)
        if m and not m[2]:
            c = next((c for c in ler_cameras() if c["nome"] == m[1]), None)
            return self.responder(tela_ao_vivo(s, c)) if c else self.ir("/")
        if m and m[2] == "estado":
            return self.responder(json.dumps(ao_vivo.estado(m[1])), "application/json")
        if m:
            dados = ao_vivo.arquivo(m[1], m[2])
            tipo = "application/vnd.apple.mpegurl" if m[2].endswith("m3u8") else "video/mp4"
            return self.responder(dados, tipo) if dados is not None else self.responder("", codigo=404)
        return self.ir("/")

    def do_POST(self):
        if not self.host_ok():
            return self.responder("Endereço inválido", codigo=400)
        origem = self.headers.get("Origin")
        if origem and urlsplit(origem).netloc != self.headers.get("Host"):
            return self.responder("Origem inválida", codigo=403)
        try:
            tam = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            tam = -1
        if not 0 <= tam <= 20000:
            return self.responder("Pedido inválido", codigo=413)
        corpo = self.rfile.read(tam).decode("utf-8", "replace")
        f = {k: v[0] for k, v in parse_qs(corpo, keep_blank_values=True).items()}
        rota, ip = urlsplit(self.path).path, self.client_address[0]

        if rota == "/criar":
            with trava:
                if ler_conta() or not self.local:
                    return self.ir("/")
                try:
                    gravar_conta(f.get("usuario", ""), f.get("senha", ""), f.get("confirma", ""))
                except Aviso as x:
                    return self.responder(tela_criar(True, f.get("usuario", ""), str(x)), codigo=400)
            return self.ir("/", [self.abrir_sessao()])
        if rota == "/entrar":
            r = conferir_com_limite(ip, f.get("usuario", ""), f.get("senha", ""))
            if r is None:
                return self.responder(tela_entrar(f.get("usuario", ""), "Muitas tentativas. Espere 5 minutos e tente de novo."), codigo=429)
            if not r:
                return self.responder(tela_entrar(f.get("usuario", ""), "Usuário ou senha incorretos."), codigo=401)
            return self.ir("/", [self.abrir_sessao()])

        s = self.sessao()
        if not s:
            return self.responder("{}", "application/json", 401) if rota in self.JSON else self.ir("/entrar")
        if not hmac.compare_digest(f.get("csrf", "").encode(), s["csrf"].encode()):
            return self.responder("Sessão inválida. Volte e recarregue a página.", codigo=403)
        if rota == "/camera/testar":
            return self.testar(f)
        if rota == "/camera/procurar":
            return self.responder(json.dumps({"cameras": procurar()}), "application/json")
        if rota == "/ao-vivo":
            c = next((c for c in ler_cameras() if c["nome"] == f.get("nome")), None)
            try:
                if not c:
                    raise Aviso("Esta câmera não existe mais.")
                ao_vivo.iniciar(c)
                return self.responder("{}", "application/json")
            except Aviso as x:
                return self.responder(json.dumps({"erro": str(x)}), "application/json", 409)
        if rota == "/sair":
            for k in [k for k, v in sessoes.items() if v is s]:
                sessoes.pop(k, None)
            return self.ir("/entrar")
        destino, extra = "/config", []
        try:
            with trava:
                if rota == "/servico":
                    destino = "/"
                    servico("iniciar" if f.get("acao") == "iniciar" else "parar")
                    texto = "Gravação iniciada." if f.get("acao") == "iniciar" else "Gravação parada."
                elif rota == "/camera":
                    destino = "/config#cameras"
                    try:
                        nome = salvar_camera(f)
                    except Aviso as x:
                        if f.get("original") and all(c["nome"] != f["original"] for c in ler_cameras()):
                            raise      # não há mais formulário dela para mostrar o erro
                        return self.responder(tela_config(s, self.local, f, str(x)), codigo=400)
                    texto = f"Câmera {nome} salva." + (" A gravação foi reiniciada." if reaplicar() else "")
                elif rota == "/camera/remover":
                    destino = "/config#cameras"
                    with cadastro():
                        gravar_cameras([c for c in ler_cameras() if c["nome"] != f.get("nome")])
                    ao_vivo.parar(f.get("nome", ""))
                    reaplicar()
                    texto = f"Câmera {f.get('nome', '')} removida."
                elif rota == "/drive/conectar":
                    if not self.local:
                        raise Aviso("Faça a conexão no celular que grava as câmeras.")
                    return self.ir(comecar_google())
                elif rota == "/drive/pasta":
                    destino = "/config#drive"
                    salvar_pasta(f.get("pasta", ""))
                    reaplicar()
                    texto = "Pasta salva. Os próximos vídeos vão para ela."
                elif rota == "/drive/testar":
                    destino = "/config#drive"
                    testar_envio()
                    texto = "O envio para o Google Drive está funcionando."
                elif rota == "/gravacao":
                    destino, conf = "/config#gravacao", ler_conf()
                    h, d = f.get("horas"), f.get("dias")
                    if (h not in HORAS and h != conf["HORAS_LOCAL"]) or (d not in DIAS and d != conf["DIAS_NUVEM"]):
                        raise Aviso("Escolha uma das opções da lista.")
                    gravar_conf(HORAS_LOCAL=h, DIAS_NUVEM=d)
                    reaplicar()
                    texto = "Configuração de gravação salva."
                elif rota == "/senha":
                    destino = "/config#conta"
                    r = conferir_com_limite(ip, ler_conta()["usuario"], f.get("atual", ""))
                    if r is None:
                        raise Aviso("Muitas tentativas. Espere 5 minutos e tente de novo.")
                    if not r:
                        raise Aviso("A senha atual está incorreta.")
                    gravar_conta(f.get("usuario", ""), f.get("senha", ""), f.get("confirma", ""))
                    extra = [self.abrir_sessao()]
                    s = list(sessoes.values())[-1]
                    texto = "Senha trocada. Os outros aparelhos precisam entrar de novo."
                else:
                    return self.ir("/")
            s["aviso"] = ("ok", texto)
        except Aviso as x:
            s["aviso"] = ("erro", str(x))
        except subprocess.TimeoutExpired:
            s["aviso"] = ("erro", "Demorou mais que o esperado. Confira a internet e tente de novo.")
        self.ir(destino, extra)

    def testar(self, f):
        if not trava_teste.acquire(blocking=False):
            return self.responder(json.dumps({"erro": "Já há um teste em andamento. Espere ele terminar."}), "application/json", 409)
        try:
            ip, chave, salva = dados_camera(f)
            r, codigo = testar_camera(ip, chave, salva and salva["caminho"]), 200
        except Aviso as x:
            r, codigo = {"erro": str(x)}, 400
        finally:
            trava_teste.release()
        self.responder(json.dumps(r), "application/json", codigo)


# ------------------------------------------------------------------- estilo

ESTILO = """
/* Identidade do site do StorageCam. Todos os valores visuais ficam aqui. Espaços: múltiplos de 4px.
   O fundo é um degradê parado, então os cartões não precisam de desfoque: ele só existe onde
   algo passa por trás (barra de navegação e cartão de entrada, sobre o símbolo). */
@font-face{font-family:Figtree;src:url(/figtree.woff2) format("woff2");font-weight:300 900;font-display:fallback}
:root{color-scheme:light dark;
--texto:#06303b;--apoio:#35606b;--acao:#0f5263;--ok:#0f6172;--erro:#9c2a17;
--botao:#8fe6da;--botao-texto:#06303b;--botao-borda:rgba(6,48,59,.16);--contorno-botao:rgba(6,48,59,.42);
--fundo:linear-gradient(160deg,#f1f7f7 24%,#cfe9e9 72%,#a9dcdc);--papel:#f1f7f7;
--vidro:rgba(255,255,255,.62);--vidro-barra:rgba(244,251,251,.78);--vidro-solido:#f7fbfb;
--brilho:#fff;--contorno:rgba(15,82,99,.13);--linha:rgba(6,48,59,.15);
--campo:rgba(255,255,255,.86);--campo-borda:#5d838b;--toque:rgba(63,190,184,.26);--erro-fundo:#fde4dc;--ok-fundo:#d3f3ee;
--sombra:0 1px 2px rgba(6,48,59,.06),0 16px 40px rgba(6,48,59,.10);--sombra-barra:0 2px 6px rgba(6,48,59,.10),0 14px 36px rgba(6,48,59,.22);
--s1:#7fe0d2;--s2:#2fa2b0;--s3:#0f6172;--s4:#4db6c4;--s5:#156e82;--s6:#07323e;
--desfoque:blur(26px) saturate(150%);
--e1:4px;--e2:8px;--e3:12px;--e4:16px;--e5:20px;--e6:24px;--e8:32px;--e10:40px;
--t-aba:.8125rem;--t-detalhe:.875rem;--t-pequeno:.9375rem;--t-base:1.0625rem;--t-secao:1.375rem;--t-situacao:1.625rem;--t-titulo:2.125rem;
--r-bloco:32px;--r-grupo:26px;--r-campo:14px;--r-foto:18px;--r-capsula:26px;--alvo:48px;--barra:64px}
@media (prefers-color-scheme:dark){:root{
--texto:#f1f7f7;--apoio:#b5d6d8;--acao:#8fe6da;--ok:#8fe6da;--erro:#ffb9a8;
--botao-borda:transparent;--contorno-botao:rgba(201,255,243,.42);
--fundo:linear-gradient(160deg,#041c25 30%,#0c4757 80%,#0f5263);--papel:#041c25;
--vidro:rgba(5,44,56,.62);--vidro-barra:rgba(5,40,51,.74);--vidro-solido:#062630;
--brilho:rgba(255,255,255,.5);--contorno:rgba(201,255,243,.22);--linha:rgba(201,255,243,.18);
--campo:rgba(2,20,27,.55);--campo-borda:#6f9ba2;--toque:rgba(143,230,218,.18);--erro-fundo:#54271f;--ok-fundo:#0f5263;
--sombra:0 24px 56px rgba(1,14,19,.38);--sombra-barra:0 14px 40px rgba(1,14,19,.6);
--s1:#c9f7e9;--s2:#63cbcb;--s3:#1f8596;--s4:#7fd3da;--s5:#237f92;--s6:#0b4250}}
*{box-sizing:border-box;min-width:0}
html{background:var(--papel);-webkit-text-size-adjust:100%}
body{margin:0;min-height:100vh;color:var(--texto);font:400 var(--t-base)/1.45 Figtree,system-ui,sans-serif;-webkit-font-smoothing:antialiased;-webkit-tap-highlight-color:transparent;overflow-wrap:break-word}
body::before{content:"";position:fixed;inset:0;z-index:-1;background:var(--fundo)}
.faixa{max-width:600px;margin:0 auto;padding:0 calc(var(--e4) + env(safe-area-inset-right)) 0 calc(var(--e4) + env(safe-area-inset-left))}
.vidro,nav{border-radius:var(--r-bloco);background:var(--vidro);box-shadow:inset 0 1.5px 0 var(--brilho),inset 0 0 0 1px var(--contorno),var(--sombra)}
header{padding-top:env(safe-area-inset-top)}
.marca{display:flex;align-items:center;min-height:68px}
/* O desenho tem uma folga à esquerda; a margem alinha o símbolo com os cartões. */
.marca svg{display:block;width:176px;height:auto;margin-left:-5px;fill:currentColor}
.s1{stop-color:var(--s1)}.s2{stop-color:var(--s2)}.s3{stop-color:var(--s3)}.s4{stop-color:var(--s4)}.s5{stop-color:var(--s5)}.s6{stop-color:var(--s6)}
/* Sem sessão: símbolo grande atrás do cartão, como na abertura do site. */
.capa{display:block;width:292px;max-width:86%;height:auto;margin:0 auto -92px -8px}
.capa+.estreito{position:relative;-webkit-backdrop-filter:var(--desfoque);backdrop-filter:var(--desfoque)}
@media (max-height:480px){.capa{display:none}}
nav{position:fixed;z-index:3;left:50%;bottom:calc(var(--e4) + env(safe-area-inset-bottom));transform:translateX(-50%);display:flex;gap:var(--e1);padding:6px;background:var(--vidro-barra);box-shadow:inset 0 1.5px 0 var(--brilho),inset 0 0 0 1px var(--contorno),var(--sombra-barra);-webkit-backdrop-filter:var(--desfoque);backdrop-filter:var(--desfoque)}
nav a{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;min-width:124px;min-height:calc(var(--barra) - 12px);border-radius:var(--r-capsula);color:var(--apoio);font-size:var(--t-aba);line-height:1.2;font-weight:600;text-decoration:none}
nav svg{width:24px;height:24px;fill:none;stroke:currentColor;stroke-width:1.75;stroke-linecap:round;stroke-linejoin:round}
nav a[aria-current]{background:var(--toque);color:var(--texto)}
nav a[aria-current] svg{color:var(--acao)}
/* Com o teclado aberto, a barra cobriria o campo que está sendo preenchido. */
@media (max-width:700px){body:has(input:focus) nav{display:none}}
main.faixa{padding-top:var(--e1);padding-bottom:calc(var(--barra) + var(--e10) + var(--e4) + env(safe-area-inset-bottom))}
.estreito{max-width:420px;margin:0 auto}
h1,h2{font-weight:600;text-wrap:balance}
h1{font-size:var(--t-titulo);line-height:1.08;letter-spacing:-.03em;margin:0 0 var(--e5)}
h2{font-size:var(--t-secao);line-height:1.2;letter-spacing:-.02em;margin:0 0 var(--e3)}
p{margin:0 0 var(--e4);text-wrap:pretty}
a{color:var(--acao);text-underline-offset:.2em;text-decoration-thickness:1px}
small{display:block;font-size:var(--t-pequeno);line-height:1.4;color:var(--apoio)}
section{margin-top:var(--e10);scroll-margin-top:var(--e4)}
h1+section{margin-top:0}
.vidro{padding:var(--e5)}
/* Início: tudo em um cartão só, separado por linhas. */
#situacao{padding-top:var(--e6);margin-bottom:var(--e4)}
#situacao h1{font-size:var(--t-situacao);margin-bottom:var(--e4)}
#situacao h2{padding-top:var(--e5);border-top:1px solid var(--linha)}
#situacao>p:last-child{margin-bottom:0}
.situacao.erro{color:var(--erro)}
.lista,dl{list-style:none;margin:0;padding:0}
dl{margin-bottom:var(--e5)}
.lista li,dl div{display:flex;justify-content:space-between;align-items:center;gap:var(--e4);min-height:var(--alvo);padding:var(--e2) 0;border-top:1px solid var(--linha)}
dl div:first-child{border:0}
.lista strong,summary strong{font-weight:600;overflow-wrap:anywhere}
/* Lente da logo, reaproveitada do cabeçalho com <use>. Apagada quando a câmera não está gravando. */
.lente{flex:none;display:block;width:48px;height:48px}
#sc-reflexo{opacity:var(--reflexo,1)}
.lente.apagada{--reflexo:.25;filter:grayscale(.9);opacity:.6}
/* Linha de câmera: lente, nome em cima, estado e IP embaixo. */
.lista a{display:flex;flex:1;align-items:center;gap:10px;min-height:var(--alvo);color:inherit;text-decoration:none}
.lista a>span{flex:1}
.lista a strong{line-height:1.3}
.detalhe{display:flex;flex-wrap:wrap;column-gap:6px;font-size:var(--t-detalhe);line-height:1.4}
.detalhe small{font-size:inherit;font-variant-numeric:tabular-nums}
.lista a::after,.voltar::before,summary::after{content:"";flex:none;width:9px;height:9px;border:solid var(--apoio);border-width:2px 2px 0 0;transform:rotate(45deg)}
.lista a::after{margin:0 3px 0 -4px}
.lista a:active{opacity:.75}
.dica{font-size:var(--t-detalhe);color:var(--apoio)}
.lista+.dica{margin:var(--e1) 0 var(--e5)}
.voltar{display:inline-flex;align-items:center;gap:var(--e2);min-height:var(--alvo);font-weight:600;text-decoration:none}
.voltar::before{margin-left:3px;border-color:currentColor;transform:rotate(-135deg)}
p:has(>.voltar){margin:0}
.tela{padding:var(--e2);margin-bottom:var(--e4);border-radius:var(--r-grupo)}
video{display:block;width:100%;aspect-ratio:16/9;background:#02141b;border-radius:var(--r-foto)}
#video-de-novo{width:100%;margin-bottom:var(--e4)}
.lista button{flex:none}
.procurar{margin-top:var(--e4)}.procurar>button{width:100%}
#achadas{margin:var(--e3) 0}
dt{color:var(--apoio)}
dd{margin:0;text-align:right;font-weight:600;font-variant-numeric:tabular-nums}
dd a{display:inline-flex;align-items:center;justify-content:flex-end;min-width:var(--alvo);min-height:var(--alvo);margin:calc(-1*var(--e2)) 0}
.estado{font-weight:600;white-space:nowrap}
.estado::before{content:"";display:inline-block;width:9px;height:9px;margin-right:6px;border-radius:50%;background:currentColor}
.estado.ok{color:var(--ok)}.estado.erro{color:var(--erro)}.estado.parado{color:var(--apoio)}
.estado.erro::before{border-radius:2px}
.estado.parado::before{background:none;border:2px solid currentColor}
.campo{margin-bottom:var(--e5)}
label{display:block;font-size:var(--t-pequeno);font-weight:600;margin-bottom:6px}
input,select{width:100%;min-height:52px;padding:var(--e2) 14px;font:inherit;color:inherit;background-color:var(--campo);border:1px solid var(--campo-borda);border-radius:var(--r-campo);-webkit-appearance:none;appearance:none}
select{padding-right:var(--e10);text-overflow:ellipsis;background-image:linear-gradient(45deg,transparent 50%,currentColor 50%),linear-gradient(-45deg,transparent 50%,currentColor 50%);background-position:right 21px center,right 16px center;background-size:5px 5px;background-repeat:no-repeat}
option{color:var(--texto);background:var(--vidro-solido)}
.campo small{margin-top:6px}
button,.botao{display:inline-flex;align-items:center;justify-content:center;min-height:52px;padding:var(--e2) var(--e5);font:inherit;font-weight:600;line-height:1.2;color:var(--texto);background:none;border:0;box-shadow:inset 0 0 0 1.5px var(--contorno-botao);border-radius:var(--r-capsula);cursor:pointer;text-decoration:none;transition:transform .16s ease-out,opacity .16s ease-out}
button:active,.botao:active,nav a:active,summary:active{opacity:.75}
button:active,.botao:active{transform:scale(.98)}
@media (hover:hover){button:hover,.botao:hover{opacity:.88}}
.principal,#situacao>form button{color:var(--botao-texto);background:var(--botao);box-shadow:inset 0 0 0 1px var(--botao-borda)}
.perigo{color:var(--erro);box-shadow:inset 0 0 0 1.5px currentColor}
button:disabled{opacity:.6;cursor:default;transform:none}
:focus-visible{outline:3px solid var(--acao);outline-offset:3px}
summary:focus-visible,.lista a:focus-visible,.voltar:focus-visible{outline-offset:4px;border-radius:var(--r-campo)}
.acoes{display:flex;flex-wrap:wrap;gap:var(--e3)}
.acoes>button{flex:1 1 auto}
.estreito button,.estreito .botao,.vidro form>button,#situacao .botao{width:100%}
form+form{margin-top:var(--e3)}
/* Lista de itens que abrem: um cartão, uma linha por item. */
.grupo{padding:0 var(--e5);border-radius:var(--r-grupo)}
.grupo>details+details{border-top:1px solid var(--linha)}
details{scroll-margin-top:var(--e4)}
details[open]{padding-bottom:var(--e5)}
section>details.vidro{padding:0 var(--e5);margin-top:var(--e4);border-radius:var(--r-grupo)}
section>details.vidro[open]{padding-bottom:var(--e5)}
summary{display:flex;align-items:center;gap:10px;min-height:64px;padding:var(--e2) 0;cursor:pointer;list-style:none}
summary::-webkit-details-marker{display:none}
summary>span{flex:1}
summary strong{line-height:1.3}
summary small{font-size:var(--t-detalhe);font-variant-numeric:tabular-nums}
summary::after{margin:0 var(--e1) 0 auto;transition:transform .2s ease-out}
details[open]>summary::after{transform:rotate(135deg)}
.vidro>details{border-top:1px solid var(--linha)}
.vidro>details:first-child{border:0}
section>.vidro>form+details{margin-top:var(--e5)}
.vidro>:last-child,.vidro>form:last-child>:last-child{margin-bottom:0}
#drive .vidro>details:last-child:not([open]){margin-bottom:-14px}
#drive .vidro>details[open]{padding-bottom:0}
.aviso{padding:14px var(--e4);border-radius:var(--r-foto);font-size:1rem}
.aviso.ok{color:var(--texto);background:var(--ok-fundo)}.aviso.erro{color:var(--erro);background:var(--erro-fundo)}
.teste{margin-top:var(--e4)}.teste p{margin-bottom:var(--e2)}
.teste img{display:block;width:100%;height:auto;border-radius:var(--r-foto);margin-bottom:var(--e3)}
[hidden]{display:none!important}
@supports not ((backdrop-filter:blur(1px)) or (-webkit-backdrop-filter:blur(1px))){nav,.capa+.estreito{background:var(--vidro-solido)}}
@media (prefers-reduced-transparency:reduce){.vidro,nav,.capa+.estreito{background:var(--vidro-solido);-webkit-backdrop-filter:none;backdrop-filter:none}}
@media (prefers-contrast:more){:root{--linha:currentColor;--contorno:currentColor;--contorno-botao:currentColor;--botao-borda:currentColor;--campo-borda:currentColor;--apoio:var(--texto)}.vidro,nav{background:var(--vidro-solido)}}
@media (prefers-reduced-motion:reduce){*{transition:none!important}button:active,.botao:active{transform:none}}
"""

ICONE_INICIO = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 11.5 12 5l8 6.500V19a1 1 0 0 1-1 1h-4v-5.500H9V20H5a1 1 0 0 1-1-1z"/></svg>'
ICONE_CONFIG = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 8h8M18 8h2M4 16h2M12 16h8"/><circle cx="15" cy="8" r="2.500"/><circle cx="9" cy="16" r="2.500"/></svg>'

SCRIPT_JS = """
'use strict';
const csrf = document.querySelector('meta[name=csrf]').content;

// Abre o item apontado pelo endereço (ex.: /config#nova).
const alvo = location.hash.length > 1 && document.getElementById(decodeURIComponent(location.hash.slice(1)));
if (alvo && alvo.tagName === 'DETAILS') { alvo.open = true; alvo.scrollIntoView(); }
// Erro dentro de um formulário: leva a pessoa até ele.
document.querySelector('form.camera .aviso')?.scrollIntoView({ block: 'center' });
// Com aviso na tela, o topo interessa mais que a seção.
if (document.querySelector('main > .aviso:not([hidden])')) addEventListener('load', () => scrollTo(0, 0));

document.addEventListener('submit', (ev) => {
  const f = ev.target;
  if (f.dataset.dias) {
    const antes = Number(f.dataset.dias), novo = Number(f.elements.dias.value);
    if (novo && (!antes || novo < antes) &&
        !confirm(`Os vídeos com mais de ${novo} dias serão apagados do Drive em definitivo. Continuar?`)) {
      ev.preventDefault(); return;
    }
  }
  if (f.dataset.confirma && !confirm(f.dataset.confirma)) { ev.preventDefault(); return; }
  const b = ev.submitter;
  if (b && f.dataset.espera) setTimeout(() => { b.textContent = f.dataset.espera + '…'; b.disabled = true; });
});
// Ao voltar pelo histórico, a página pode vir com o botão ainda travado.
addEventListener('pageshow', (ev) => { if (ev.persisted) location.reload(); });

function linha(texto, classe) {
  const p = document.createElement('p');
  p.textContent = texto;
  if (classe) p.className = classe;
  return p;
}

document.addEventListener('click', async (ev) => {
  const b = ev.target.closest('[data-testar]');
  if (!b) return;
  const f = b.form, saida = f.querySelector('.teste');
  if (!f.elements.ip.reportValidity() || !f.elements.chave.reportValidity()) return;
  b.disabled = true;
  saida.hidden = false;
  saida.replaceChildren(linha('Testando a câmera. Pode levar até 1 minuto.'));
  try {
    const r = await fetch('/camera/testar', { method: 'POST', body: new URLSearchParams(new FormData(f)) });
    if (r.status === 401) { location.href = '/entrar'; return; }
    const d = await r.json();
    if (d.erro) { saida.replaceChildren(linha(d.erro, 'aviso erro')); return; }
    const itens = [];
    if (d.foto) {
      const img = new Image();
      img.src = d.foto;
      img.alt = 'Imagem da câmera feita agora';
      itens.push(img);
    }
    for (const m of d.medidas) itens.push(linha(`${m.qualidade}: ${m.resolucao}, até ${m.gb} por dia se gravasse direto`));
    saida.replaceChildren(...itens);
  } catch {
    saida.replaceChildren(linha('O teste não terminou. Confira sua conexão com o Wi-Fi e tente de novo.', 'aviso erro'));
  } finally { b.disabled = false; }
});

// Procurar câmeras na rede.
const procurar = document.getElementById('procurar');
procurar?.addEventListener('click', async () => {
  const saida = document.getElementById('achadas');
  procurar.disabled = true;
  saida.hidden = false;
  saida.replaceChildren(linha('Procurando. Leva até 15 segundos.'));
  try {
    const r = await fetch('/camera/procurar', { method: 'POST', body: new URLSearchParams({ csrf }) });
    if (r.status === 401) { location.href = '/entrar'; return; }
    const { cameras } = await r.json();
    if (!cameras.length) {
      saida.replaceChildren(linha('Nenhuma câmera encontrada. Confira se elas estão ligadas e no mesmo Wi-Fi.'));
      return;
    }
    const ul = document.createElement('ul');
    ul.className = 'lista';
    for (const c of cameras) {
      const li = document.createElement('li'), texto = document.createElement('span');
      const ip = document.createElement('strong'), sub = document.createElement('small');
      ip.textContent = c.ip;
      sub.textContent = [c.nome ? `Já cadastrada como ${c.nome}` : 'Ainda não cadastrada', c.mac].filter(Boolean).join(', ');
      texto.append(ip, sub);
      li.append(texto);
      if (!c.nome) {
        const b = document.createElement('button');
        b.type = 'button';
        b.textContent = 'Adicionar';
        b.setAttribute('aria-label', `Adicionar a câmera ${c.ip}`);
        b.onclick = () => {
          const nova = document.getElementById('nova'), f = nova.querySelector('form');
          nova.open = true;
          f.elements.ip.value = c.ip;
          nova.scrollIntoView();
          f.elements.nome.focus({ preventScroll: true });
        };
        li.append(b);
      }
      ul.append(li);
    }
    saida.replaceChildren(ul);
  } catch {
    saida.replaceChildren(linha('A busca não terminou. Confira sua conexão com o Wi-Fi e tente de novo.', 'aviso erro'));
  } finally { procurar.disabled = false; }
});

// Ao vivo: junta os pedaços de vídeo que o celular gera. Sem suporte a isso
// (iPhones antigos), o próprio navegador toca a lista.
const video = document.getElementById('video');
if (video) {
  const aviso = document.getElementById('video-aviso'), deNovo = document.getElementById('video-de-novo');
  const base = `/ao-vivo/${video.dataset.nome}/`;
  const pausa = (ms) => new Promise((ok) => setTimeout(ok, ms));
  let vez = 0;

  const pedir = async (caminho) => {
    const r = await fetch(base + caminho);
    if (r.status === 401) { location.href = '/entrar'; throw new Error('sessao'); }
    if (!r.ok) throw new Error(caminho);
    return r;
  };
  const falhou = (texto) => {
    vez++;
    aviso.hidden = false;
    aviso.className = 'aviso erro';
    aviso.textContent = texto;
    deNovo.hidden = false;
  };

  const tocar = async () => {
    const eu = ++vez;
    aviso.hidden = false;
    aviso.className = '';
    aviso.textContent = 'Conectando à câmera.';
    deNovo.hidden = true;
    try {
      const r = await fetch('/ao-vivo', { method: 'POST', body: new URLSearchParams({ csrf, nome: video.dataset.nome }) });
      if (r.status === 401) { location.href = '/entrar'; return; }
      const inicio = await r.json();
      if (inicio.erro) { falhou(inicio.erro); return; }
      let e = {};
      while (!e.pronto) {
        await pausa(700);
        if (eu !== vez) return;
        e = await (await pedir('estado')).json();
        if (e.erro) { falhou(e.erro); return; }
      }
      const MS = window.ManagedMediaSource || window.MediaSource;
      const tipo = `video/mp4; codecs="${e.codecs}"`;
      if (!e.codecs || !MS || !MS.isTypeSupported(tipo)) {
        if (!video.canPlayType('application/vnd.apple.mpegurl')) { falhou('Este navegador não consegue mostrar o vídeo desta câmera.'); return; }
        video.src = base + 'lista.m3u8';
        video.play().catch(() => {});
      } else {
        await juntar(eu, new MS(), tipo);
        return;
      }
      // Pelo navegador: só acompanha se a transmissão continua viva.
      while (eu === vez) {
        await pausa(3000);
        const x = await (await pedir('estado')).json();
        if (eu === vez && x.erro) falhou(x.erro);
      }
    } catch { if (eu === vez) falhou('A transmissão parou. Confira sua conexão com o Wi-Fi.'); }
  };

  const juntar = async (eu, ms, tipo) => {
    video.disableRemotePlayback = true;      // exigido pelo iPhone
    video.src = URL.createObjectURL(ms);
    await new Promise((ok) => ms.addEventListener('sourceopen', ok, { once: true }));
    const sb = ms.addSourceBuffer(tipo);
    const por = (dados) => new Promise((ok, nao) => {
      sb.onupdateend = ok;
      sb.onerror = nao;
      sb.appendBuffer(dados);
    });
    await por(await (await pedir('init.mp4')).arrayBuffer());
    let ultimo = -1, erros = 0;
    while (eu === vez) {
      try {
        const lista = await (await pedir('lista.m3u8')).text();
        let novos = [...lista.matchAll(/s(\\d+)\\.m4s/g)].map((m) => Number(m[1])).filter((n) => n > ultimo);
        if (ultimo < 0) novos = novos.slice(-3);
        for (const n of novos) {
          const dados = await (await pedir(`s${n}.m4s`)).arrayBuffer();
          if (eu !== vez) return;
          await por(dados);
          ultimo = n;
        }
        erros = 0;
      } catch (x) {
        if (eu !== vez) return;
        if (++erros > 4) {
          const e = await (await pedir('estado')).json();
          falhou(e.erro || 'A transmissão parou.');
          return;
        }
      }
      const b = sb.buffered;
      if (b.length) {
        const ini = b.start(b.length - 1), fim = b.end(b.length - 1);
        // Mantém perto do ao vivo, sem mexer em quem pausou de propósito.
        if (video.currentTime < ini || (!video.paused && fim - video.currentTime > 8)) video.currentTime = Math.max(ini, fim - 3);
        if (!aviso.hidden) { aviso.hidden = true; video.play().catch(() => {}); }
        if (video.currentTime - b.start(0) > 30 && !sb.updating) {
          await new Promise((ok) => { sb.onupdateend = ok; sb.remove(0, video.currentTime - 15); });
        }
      }
      await pausa(800);
    }
  };

  deNovo.addEventListener('click', tocar);
  // Fora da tela, para de pedir vídeo; o celular encerra a transmissão sozinho.
  document.addEventListener('visibilitychange', () => { if (document.hidden) { vez++; video.pause(); } else tocar(); });
  tocar();
}

const situacao = document.getElementById('situacao');
if (situacao) {
  const offline = document.getElementById('offline');
  let ultimo = '';
  setInterval(async () => {
    if (document.hidden || situacao.querySelector('button:disabled')) return;
    try {
      const r = await fetch('/situacao');
      if (r.status === 401) { location.href = '/entrar'; return; }
      const t = await r.text();
      // Só troca o conteúdo quando algo mudou, para não tirar o foco do botão.
      if (t !== ultimo && !situacao.querySelector('button:disabled')) {
        const foco = situacao.contains(document.activeElement) ? document.activeElement : null;
        const onde = foco?.tagName === 'A' ? `a[href="${foco.getAttribute('href')}"]` : 'button';
        situacao.innerHTML = t;
        if (foco) situacao.querySelector(onde)?.focus();
      }
      ultimo = t;
      offline.hidden = true;
    } catch { offline.hidden = false; }
  }, 5000);
}
"""

# Identidade: os mesmos desenhos da pasta "StorageCam identidade". O símbolo é guardado uma vez só,
# nas cores de fundo escuro; na logo, as seis cores que mudam com o tema viram classes do ESTILO.
SIMBOLO = """<defs><linearGradient id="sc-b" gradientUnits="userSpaceOnUse" x1="300" y1="216" x2="380" y2="412"><stop offset="0" stop-color="#C9F7E9"/><stop offset="0.5" stop-color="#63CBCB"/><stop offset="1" stop-color="#1F8596"/></linearGradient>
<linearGradient id="sc-br" gradientUnits="userSpaceOnUse" x1="300" y1="200" x2="400" y2="412"><stop offset="0" stop-color="#FFFFFF"/><stop offset="0.4" stop-color="#FFFFFF" stop-opacity="0.15"/><stop offset="1" stop-color="#FFFFFF" stop-opacity="0.55"/></linearGradient>
<linearGradient id="sc-d" gradientUnits="userSpaceOnUse" x1="140" y1="100" x2="290" y2="340"><stop offset="0" stop-color="#7FD3DA"/><stop offset="0.45" stop-color="#237F92"/><stop offset="1" stop-color="#0B4250"/></linearGradient>
<linearGradient id="sc-dr" gradientUnits="userSpaceOnUse" x1="130" y1="110" x2="300" y2="322"><stop offset="0" stop-color="#FFFFFF"/><stop offset="0.42" stop-color="#BFF3EF" stop-opacity="0.22"/><stop offset="1" stop-color="#C9FFF3" stop-opacity="0.85"/></linearGradient>
<linearGradient id="sc-v" gradientUnits="userSpaceOnUse" x1="130" y1="250" x2="260" y2="344"><stop offset="0" stop-color="#6FF0DA" stop-opacity="0.16"/><stop offset="1" stop-color="#8DF7E2" stop-opacity="0.6"/></linearGradient>
<radialGradient id="sc-p" gradientUnits="userSpaceOnUse" cx="200" cy="196" r="86"><stop offset="0" stop-color="#0C4553"/><stop offset="0.7" stop-color="#04202A"/><stop offset="1" stop-color="#02141B"/></radialGradient>
<linearGradient id="sc-pr" gradientUnits="userSpaceOnUse" x1="170" y1="170" x2="262" y2="262"><stop offset="0" stop-color="#02141B" stop-opacity="0.7"/><stop offset="0.5" stop-color="#5FC6CC" stop-opacity="0.3"/><stop offset="1" stop-color="#D8FFF8" stop-opacity="0.95"/></linearGradient>
<linearGradient id="sc-g" gradientUnits="userSpaceOnUse" x1="176" y1="176" x2="216" y2="216"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#CFFBF3" stop-opacity="0.55"/></linearGradient>
<radialGradient id="sc-s" gradientUnits="userSpaceOnUse" cx="224" cy="230" r="168"><stop offset="0" stop-color="#06495A" stop-opacity="0.85"/><stop offset="0.76" stop-color="#06495A" stop-opacity="0.62"/><stop offset="1" stop-color="#0B6072" stop-opacity="0"/></radialGradient>
<clipPath id="sc-cb"><path d="M146 256H275A98 98 0 1 1 354 412H146A78 78 0 0 1 146 256Z"/></clipPath><clipPath id="sc-cd"><circle cx="216" cy="216" r="128"/></clipPath></defs>
<g id="sc-nuvem"><path d="M146 256H275A98 98 0 1 1 354 412H146A78 78 0 0 1 146 256Z" fill="url(#sc-b)"/><g clip-path="url(#sc-cb)"><circle cx="224" cy="230" r="168" fill="url(#sc-s)"/><path d="M146 256H275A98 98 0 1 1 354 412H146A78 78 0 0 1 146 256Z" fill="none" stroke="url(#sc-br)" stroke-width="9"/></g></g>
<g id="sc-lente"><circle cx="216" cy="216" r="128" fill="url(#sc-d)"/><path id="sc-refracao" d="M60 252H372V400H60Z" fill="url(#sc-v)" clip-path="url(#sc-cd)"/><circle cx="216" cy="216" r="123" fill="none" stroke="url(#sc-dr)" stroke-width="10"/><circle cx="216" cy="216" r="66" fill="url(#sc-p)"/><circle cx="216" cy="216" r="63" fill="none" stroke="url(#sc-pr)" stroke-width="6"/><path id="sc-reflexo" d="M178 214A38 38 0 0 1 214 178" fill="none" stroke="url(#sc-g)" stroke-width="14" stroke-linecap="round"/></g>"""
NOME = ("M83.88 3.22Q69.22 3.22 57 -0.25Q44.79 -3.71 35.47 -9.84Q26.14 -15.97 20.13 -23.61Q14.12 -31.25 11.86 -39.75L42.23 -49.14Q45.86 -39.08 56.04 -31.64Q66.21 -24.2 81.24 -23.97Q98.52 -23.85 108.79 -31.12Q119.06 -38.39 119.06 -50.24Q119.06 -60.76 110.44 -67.66Q101.82 -74.56 87.25 -78.27L64.3 -84.13Q51.05 -87.58 40.58 -94.36Q30.11 -101.14 24.08 -111.32Q18.06 -121.51 18.06 -135.29Q18.06 -161.52 35.11 -176.17Q52.17 -190.82 84.03 -190.82Q102.18 -190.82 115.64 -185.27Q129.09 -179.72 137.96 -170.24Q146.82 -160.77 151.12 -148.62L121.02 -139Q117.08 -149.7 107.15 -156.67Q97.23 -163.63 82.5 -163.63Q67.28 -163.63 58.5 -156.4Q49.73 -149.18 49.73 -136.52Q49.73 -126.04 56.65 -120.28Q63.57 -114.53 75.2 -111.58L98.26 -105.87Q123.67 -99.75 137.49 -84.68Q151.31 -69.62 151.31 -51.5Q151.31 -35.45 143.55 -23.12Q135.8 -10.8 120.75 -3.79Q105.7 3.22 83.88 3.22Z"
        "M225.97 3.22Q204.71 3.22 193.57 -7.43Q182.42 -18.08 182.42 -37.76V-108.31H160.18V-134H182.42V-175.81H212.33V-134H248.49V-108.31H212.33V-43.41Q212.33 -34.07 216.77 -29.25Q221.2 -24.43 229.65 -24.43Q232.41 -24.43 235.55 -25.54Q238.69 -26.65 242.86 -29.52L253.7 -6.6Q246.93 -1.85 239.92 0.68Q232.9 3.22 225.97 3.22Z"
        "M330.43 3.22Q310.21 3.22 294.63 -5.76Q279.05 -14.74 270.21 -30.55Q261.37 -46.36 261.37 -67Q261.37 -87.64 270.07 -103.45Q278.77 -119.26 294.35 -128.24Q309.93 -137.22 329.85 -137.22Q350.06 -137.22 365.64 -128.24Q381.22 -119.26 389.93 -103.45Q398.64 -87.64 398.64 -67Q398.64 -46.36 389.94 -30.55Q381.24 -14.74 365.8 -5.76Q350.36 3.22 330.43 3.22ZM330.41 -24.32Q341.55 -24.32 350 -29.78Q358.46 -35.24 363.31 -44.83Q368.16 -54.42 368.16 -67Q368.16 -79.58 363.3 -89.17Q358.44 -98.76 349.76 -104.22Q341.07 -109.68 329.91 -109.68Q318.74 -109.68 310.16 -104.22Q301.57 -98.76 296.71 -89.18Q291.85 -79.6 291.85 -67.03Q291.85 -54.45 296.79 -44.87Q301.72 -35.29 310.45 -29.8Q319.18 -24.32 330.41 -24.32Z"
        "M417.03 0V-134H446.94V-109.72Q455.06 -122.32 467.87 -128.43Q480.67 -134.54 494.38 -134.54V-105.85Q482.24 -105.85 471.39 -102.5Q460.53 -99.16 453.74 -91.62Q446.94 -84.09 446.94 -71.7V0Z"
        "M549.85 3.22Q525.88 3.22 512.62 -7.54Q499.35 -18.3 499.35 -37.79Q499.35 -58.77 513.39 -69.66Q527.42 -80.56 552.73 -80.56H586.63Q584.99 -95.47 578.25 -103.21Q571.52 -110.95 558.49 -110.95Q548.92 -110.95 541.61 -106.9Q534.3 -102.84 529.33 -94.38L502.95 -103.89Q507.23 -112.77 514.43 -120.37Q521.63 -127.98 532.49 -132.6Q543.35 -137.22 558.49 -137.22Q578.17 -137.22 591.21 -129.6Q604.25 -121.98 610.63 -107.79Q617 -93.61 616.81 -73.55L616.23 0H588.43L587.67 -16.46Q582.27 -6.96 572.76 -1.87Q563.25 3.22 549.85 3.22ZM553.77 -22.09Q563.56 -22.09 571.18 -26.45Q578.79 -30.81 583.04 -38.31Q587.29 -45.8 587.29 -55.05V-57.56H562.17Q544.22 -57.56 537.03 -52.57Q529.84 -47.58 529.84 -38.56Q529.84 -30.84 536.15 -26.46Q542.45 -22.09 553.77 -22.09Z"
        "M697.38 57.05Q683.02 57.05 671.74 54.71Q660.46 52.38 652.69 49.07Q644.91 45.75 640.62 42.8L652.16 18.68Q655.84 20.67 662.06 23.49Q668.28 26.3 676.93 28.37Q685.58 30.44 696.35 30.44Q707.86 30.44 716.89 25.85Q725.92 21.26 731.07 11.62Q736.21 1.98 736.21 -13.02V-26.49Q729.28 -15.39 718.13 -9.08Q706.97 -2.77 692.85 -2.77Q674.58 -2.77 660.97 -10.98Q647.36 -19.19 639.82 -34.06Q632.28 -48.93 632.28 -68.68Q632.28 -89.47 639.82 -104.81Q647.36 -120.14 660.97 -128.68Q674.58 -137.22 692.85 -137.22Q706.97 -137.22 718.13 -130.77Q729.28 -124.32 736.21 -112.41V-134H766.12V-13.94Q766.12 8.91 757.53 24.84Q748.93 40.77 733.44 48.91Q717.95 57.05 697.38 57.05ZM701.02 -28.03Q711.23 -28.03 718.9 -33.41Q726.57 -38.78 730.87 -48.11Q735.18 -57.44 735.18 -69.49Q735.18 -81.61 730.81 -90.87Q726.45 -100.12 718.79 -105.36Q711.12 -110.6 700.75 -110.6Q690.04 -110.6 681.86 -105.36Q673.67 -100.12 669.08 -90.87Q664.49 -81.61 664.38 -69.49Q664.49 -57.44 669.16 -48.11Q673.82 -38.78 682.07 -33.41Q690.31 -28.03 701.02 -28.03Z"
        "M851.78 3.22Q832.1 3.22 816.93 -5.76Q801.77 -14.74 793.14 -30.55Q784.5 -46.36 784.5 -67Q784.5 -87.64 793.29 -103.45Q802.08 -119.26 817.45 -128.24Q832.83 -137.22 852.74 -137.22Q870.81 -137.22 885.23 -127.97Q899.64 -118.72 908.05 -101.36Q916.46 -83.99 916.46 -59.75H815.49Q816.83 -42.93 827.96 -33.28Q839.09 -23.62 854.46 -23.62Q866.74 -23.62 874.81 -29.15Q882.88 -34.67 887.32 -43.47L913.78 -32.28Q908.3 -21.4 899.55 -13.38Q890.8 -5.36 878.85 -1.07Q866.9 3.22 851.78 3.22ZM817.29 -82.75H884.06Q883.26 -92.34 878.47 -98.69Q873.69 -105.03 866.69 -108.28Q859.69 -111.53 851.97 -111.53Q844.52 -111.53 836.85 -108.38Q829.19 -105.23 823.77 -98.84Q818.36 -92.46 817.29 -82.75Z"
        "M1019.05 3.22Q991.83 3.22 970.86 -9.25Q949.9 -21.71 937.95 -43.55Q926.01 -65.39 926.01 -93.8Q926.01 -122.21 937.88 -144.05Q949.75 -165.89 970.63 -178.35Q991.52 -190.82 1018.59 -190.82Q1036.94 -190.82 1053.06 -184.3Q1069.18 -177.79 1081.62 -166.15Q1094.07 -154.51 1100.77 -139.26L1072.39 -127.77Q1067.57 -138.14 1059.3 -145.93Q1051.04 -153.72 1040.61 -158.04Q1030.19 -162.37 1018.59 -162.37Q1000.88 -162.37 987.1 -153.58Q973.33 -144.8 965.5 -129.38Q957.68 -113.96 957.68 -93.8Q957.68 -73.6 965.56 -58.04Q973.44 -42.49 987.43 -33.71Q1001.41 -24.93 1019.39 -24.93Q1031.37 -24.93 1041.69 -29.62Q1052 -34.3 1060.09 -42.63Q1068.18 -50.95 1073.12 -61.78L1101.49 -50.28Q1094.76 -34.58 1082.39 -22.42Q1070.02 -10.26 1053.71 -3.52Q1037.4 3.22 1019.05 3.22Z"
        "M1161.43 3.22Q1137.46 3.22 1124.19 -7.54Q1110.93 -18.3 1110.93 -37.79Q1110.93 -58.77 1124.96 -69.66Q1139 -80.56 1164.31 -80.56H1198.21Q1196.56 -95.47 1189.83 -103.21Q1183.1 -110.95 1170.06 -110.95Q1160.5 -110.95 1153.19 -106.9Q1145.88 -102.84 1140.9 -94.38L1114.52 -103.89Q1118.81 -112.77 1126 -120.37Q1133.2 -127.98 1144.06 -132.6Q1154.92 -137.22 1170.06 -137.22Q1189.75 -137.22 1202.79 -129.6Q1215.83 -121.98 1222.2 -107.79Q1228.58 -93.61 1228.39 -73.55L1227.81 0H1200.01L1199.25 -16.46Q1193.85 -6.96 1184.34 -1.87Q1174.83 3.22 1161.43 3.22ZM1165.35 -22.09Q1175.14 -22.09 1182.75 -26.45Q1190.37 -30.81 1194.61 -38.31Q1198.86 -45.8 1198.86 -55.05V-57.56H1173.75Q1155.8 -57.56 1148.61 -52.57Q1141.41 -47.58 1141.41 -38.56Q1141.41 -30.84 1147.72 -26.46Q1154.03 -22.09 1165.35 -22.09Z"
        "M1251.32 0V-134H1279.46L1280.73 -115.97Q1287.01 -126.38 1296.62 -131.8Q1306.23 -137.22 1318.55 -137.22Q1334.71 -137.22 1345.89 -130.04Q1357.07 -122.86 1362.16 -107.97Q1368.13 -122.17 1378.87 -129.69Q1389.61 -137.22 1404.12 -137.22Q1427.24 -137.22 1439.88 -122.32Q1452.51 -107.43 1452.36 -76.65V0H1422.45V-68.61Q1422.45 -84.63 1419.03 -93.33Q1415.6 -102.03 1409.73 -105.55Q1403.86 -109.07 1396.02 -109.19Q1382.02 -109.42 1374.4 -99.21Q1366.79 -89 1366.79 -69.91V0H1336.88V-68.61Q1336.88 -84.63 1333.46 -93.33Q1330.04 -102.03 1324.17 -105.55Q1318.3 -109.07 1310.46 -109.19Q1296.45 -109.42 1288.84 -99.21Q1281.23 -89 1281.23 -69.91V0Z")
CORES_DO_TEMA = {"#C9F7E9": "s1", "#63CBCB": "s2", "#1F8596": "s3", "#7FD3DA": "s4", "#237F92": "s5", "#0B4250": "s6"}
LOGO = ('<svg viewBox="2 22 2034 456" width="176" height="39" role="img" aria-label="StorageCam"><g id="sc-simbolo">'
        + re.sub("|".join(f'stop-color="{c}"' for c in CORES_DO_TEMA), lambda m: f'class="{CORES_DO_TEMA[m[0][12:-1]]}"', SIMBOLO)
        + f'</g><path transform="translate(504 346)" d="{NOME}"/></svg>')
LENTE = '<svg class="lente" viewBox="88 88 256 256" width="48" height="48" aria-hidden="true"><use href="#sc-lente"/></svg>'
CAPA = '<svg class="capa" viewBox="28 48 464 404" width="292" height="254" aria-hidden="true"><use href="#sc-simbolo"/></svg>'


def icone(raio):
    """Ícone do app. Sem raio, ocupa o quadrado todo e serve de "maskable": o Android recorta como quiser,
    e o símbolo cabe no círculo central de segurança."""
    return ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><defs>'
            '<linearGradient id="f" gradientUnits="userSpaceOnUse" x1="80" y1="0" x2="432" y2="512"><stop offset="0" stop-color="#0F5263"/><stop offset="1" stop-color="#031A22"/></linearGradient>'
            '<radialGradient id="l" gradientUnits="userSpaceOnUse" cx="150" cy="110" r="330"><stop offset="0" stop-color="#35C2C8" stop-opacity="0.42"/><stop offset="1" stop-color="#35C2C8" stop-opacity="0"/></radialGradient></defs>'
            f'<rect width="512" height="512" rx="{raio}" fill="url(#f)"/><rect width="512" height="512" rx="{raio}" fill="url(#l)"/>'
            f'<g transform="translate(32.4 41) scale(0.86)">{SIMBOLO}</g></svg>')


MANIFESTO = json.dumps({"id": "/", "name": "StorageCam", "short_name": "StorageCam", "lang": "pt-BR", "start_url": "/", "scope": "/",
                        "display": "standalone", "background_color": "#041c25", "theme_color": "#041c25",
                        "icons": [{"src": "/icone.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "any"},
                                  {"src": "/icone-app.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "maskable"}]})

# Letra Figtree, a mesma do site. Copyright 2022 The Figtree Project Authors
# (https://github.com/erikdkennedy/figtree), licença SIL Open Font License 1.1: https://openfontlicense.org
FIGTREE = base64.b64decode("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")


def main():
    os.umask(0o077)
    if sys.argv[1:2] == ["localizar"]:
        sys.exit(localizar(sys.argv[2], "buscar" in sys.argv[3:]))
    ao_vivo.limpar_sobras()
    threading.Thread(target=ao_vivo.vigiar, daemon=True).start()

    def sair(*_):
        ao_vivo.encerrar()
        os._exit(0)
    signal.signal(signal.SIGTERM, sair)
    ThreadingHTTPServer.daemon_threads = True
    ThreadingHTTPServer(("0.0.0.0", PORTA), Painel).serve_forever()


if __name__ == "__main__":
    main()
