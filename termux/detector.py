"""Diz se um trecho gravado tem movimento ou barulho alto.

Uso: python3 detector.py CAMERA ARQUIVO LIMIAR BARULHO
Imprime: MOTIVO<TAB>MOVIMENTO<TAB>SOM   (motivo: movimento, barulho ou nada)

A imagem vira uma grade de 16x9 quadradinhos. Para cada um, o detector aprende
quanto ele costuma mudar (planta no vento, relógio, chuvisco) e só conta o que
passa disso. Com o som é igual: compara com o volume normal daquele lugar.
"""
import json
import os
import subprocess
import sys

RAIZ = os.environ.get("STORAGECAM_DIR") or os.path.expanduser("~/.storagecam")
CELULAS = 16 * 9
HISTORICO = 60          # trechos lembrados (cerca de 1 hora)
MINIMO = 10             # antes disso ainda não dá para saber o que é normal
COMUM = 0.30            # o que se repete em 70% dos trechos é normal do lugar
FOLGA = 0.05            # parte do quadradinho que pode mudar sem contar
VARIA = 2.2             # quanto o que é normal pode variar para mais
CEGOS = CELULAS // 3    # no máximo um terço da imagem pode ser ignorado por completo
# Barulho: volume mínimo (dB, 0 é o máximo) e quanto acima do normal do lugar.
SEMPRE_ALTO = -12       # acima disto é barulho mesmo com a TV ligada
BARULHOS = {"alta": (-48, 14), "normal": (-40, 20), "baixa": (-30, 26)}


def ffmpeg(*args):
    return subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", *args],
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=120).stdout


def mudancas(arquivo):
    """Uma lista por par de quadros: a parte de cada quadradinho que mudou, de 0 a 1."""
    grade = ("scale=160:90:flags=area,format=gray,tblend=all_mode=difference,"
             "lut=c0='if(gt(val,20),255,0)',scale=16:9:flags=area,format=gray")
    # Só quadros-chave, para pesar pouco. Trecho curto demais: um quadro por segundo.
    for antes, filtro in ((["-skip_frame", "nokey"], grade), ([], "fps=1," + grade)):
        b = ffmpeg(*antes, "-i", arquivo, "-an", "-vf", filtro, "-fps_mode", "passthrough", "-f", "rawvideo", "-")
        pares = [[x / 255 for x in b[i:i + CELULAS]] for i in range(0, len(b) - CELULAS + 1, CELULAS)]
        if pares:
            return pares
    return []


def volumes(arquivo):
    """Volume de cada meio segundo, em dB. Vazio se a câmera não manda som."""
    b = ffmpeg("-i", arquivo, "-vn", "-af", "aresample=16000,highpass=f=120,asetnsamples=n=8000,astats=metadata=1:reset=1,"
               "ametadata=print:key=lavfi.astats.Overall.RMS_level:file=-", "-f", "null", "-")
    db = []
    for linha in b.decode(errors="replace").splitlines():
        if "RMS_level=" in linha:
            try:
                db.append(max(-90.0, float(linha.split("=", 1)[1])))
            except ValueError:
                db.append(-90.0)
    return db[1:] if len(db) > 2 else db       # o primeiro pedaço traz o estalo do início


def comum(valores, parte):
    return sorted(valores)[int(len(valores) * parte)]


def analisar(camera, arquivo, limiar, barulho):
    pares = mudancas(arquivo)
    if not pares:
        raise ValueError("sem imagem para comparar")
    nota = os.path.join(RAIZ, "estado", camera + ".normal")
    try:
        with open(nota) as f:
            normal = json.load(f)
        if any(len(m) != CELULAS for m in normal["mapa"]):
            raise ValueError
    except (OSError, ValueError, KeyError, TypeError):
        normal = {"mapa": [], "som": []}

    if len(normal["mapa"]) >= MINIMO:
        corte = [VARIA * comum(c, COMUM) + FOLGA for c in zip(*normal["mapa"])]
        # Uma TV ligada pode ser ignorada. A imagem quase toda, não.
        if sum(c >= 1 for c in corte) > CEGOS:
            corte = [min(0.9, c) for c in corte]
    else:
        corte = [FOLGA] * CELULAS
    mov = max(sum(v for v, c in zip(p, corte) if v > c) for p in pares) * 100 / CELULAS

    db = volumes(arquivo) if barulho in BARULHOS else []
    alto = False
    if db:
        minimo, acima = BARULHOS[barulho]
        base = comum(normal["som"], 0.5) if len(normal["som"]) >= MINIMO else comum(db, 0.5)
        alto = max(db) >= min(SEMPRE_ALTO, max(minimo, base + acima))
        normal["som"] = (normal["som"] + [round(comum(db, 0.5), 1)])[-HISTORICO:]

    normal["mapa"] = (normal["mapa"] + [[round(max(c), 2) for c in zip(*pares)]])[-HISTORICO:]
    with open(nota + ".tmp", "w") as f:
        json.dump(normal, f)
    os.replace(nota + ".tmp", nota)
    motivo = "movimento" if mov >= limiar else "barulho" if alto else "nada"
    return motivo, f"{mov:.2f}", f"{max(db):.0f}" if db else "-"


if __name__ == "__main__":
    print(*analisar(sys.argv[1], sys.argv[2], float(sys.argv[3]), sys.argv[4]), sep="\t")
