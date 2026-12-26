#!/usr/bin/env bash
# StorageCam: grava câmeras Intelbras Mibo pela rede local e envia para a nuvem.
# Roda no Termux (Android). Depende só de ffmpeg e rclone.
set -u
umask 077

RAIZ="${STORAGECAM_DIR:-$HOME/.storagecam}"
CONF="$RAIZ/storagecam.conf"
CAMERAS="$RAIZ/cameras.txt"     # uma câmera por linha: nome<TAB>url[<TAB>limiar<TAB>código da câmera]
GRAVANDO="$RAIZ/gravando"       # trechos ainda abertos pelo ffmpeg
TRIAGEM="$RAIZ/triagem"         # trechos fechados, aguardando análise de movimento
GUARDA="$RAIZ/guarda"           # sem movimento: ficam só no celular por um tempo
PRONTO="$RAIZ/pronto"           # com movimento: aguardando envio
ESTADO="$RAIZ/estado"
LOG="$RAIZ/storagecam.log"
PIDF="$RAIZ/storagecam.pid"
TAB=$(printf '\t')
PAINEL="$(dirname "$0")/painel.py"
[ -f "$PAINEL" ] || PAINEL="${PREFIX:-}/share/storagecam/painel.py"
DETECTOR="$(dirname "$PAINEL")/detector.py"

mkdir -p "$GRAVANDO" "$TRIAGEM" "$GUARDA" "$PRONTO" "$ESTADO"
[ -f "$CONF" ] || cat > "$CONF" <<'EOF'
# Pasta na nuvem ("nuvem" é o nome da conexão criada em: storagecam nuvem)
DESTINO="nuvem:StorageCam"
# Duração de cada arquivo, em segundos. Menor = perde menos se levarem o celular.
SEGMENTO=60
# Movimento: % da imagem que precisa mudar para o trecho ir para a nuvem.
# Menor = mais sensível. Ajuste por câmera: storagecam sensibilidade NOME VALOR
LIMIAR=0.2
# Barulho alto também envia o trecho: alta, normal, baixa (sensibilidade) ou nao
BARULHO=normal
# Trechos sem movimento ficam no celular por estas horas e depois são apagados
HORAS_LOCAL=24
# Apaga da nuvem, em definitivo, o que tiver mais dias que isto (0 = nunca apaga)
DIAS_NUVEM=0
# Abaixo deste espaço livre (MB) no celular, apaga os trechos mais antigos:
# primeiro os sem movimento e, só se não bastar, os que aguardam envio.
LIVRE_MIN_MB=3000
EOF
# Valores padrão, para o caso de faltar alguma linha no arquivo.
DESTINO="nuvem:StorageCam" SEGMENTO=60 LIMIAR=0.2 BARULHO=normal HORAS_LOCAL=24 DIAS_NUVEM=0 LIVRE_MIN_MB=3000
# shellcheck disable=SC1090
. "$CONF"
touch "$CAMERAS"

log()  { echo "$(date '+%F %T') $*" >> "$LOG"; }
erro() { echo "ERRO: $*" >&2; exit 1; }

# ---------------------------------------------------------------- gravação

# Move trechos fechados de gravando/ para triagem/.
# Com "todos", move também o último (use só quando o ffmpeg não está rodando).
arquivar() {
  local nome=$1 modo=${2:-} f ultimo=""
  for f in "$GRAVANDO/$nome"/*.mp4; do [ -e "$f" ] && ultimo=$f; done
  for f in "$GRAVANDO/$nome"/*.mp4; do
    [ -e "$f" ] || continue
    [ "$f" = "$ultimo" ] && [ "$modo" != todos ] && continue
    [ -s "$f" ] || { rm -f "$f"; continue; }
    mkdir -p "$TRIAGEM/$nome" && mv "$f" "$TRIAGEM/$nome/"
  done
}

# Pede para o ffmpeg fechar o arquivo; se não obedecer em 5s, força.
encerrar() {
  local i=0
  kill "$1" 2>/dev/null || return 0
  while kill -0 "$1" 2>/dev/null && [ $i -lt 10 ]; do sleep 0.5; i=$((i + 1)); done
  kill -9 "$1" 2>/dev/null
}

# Dentro das tarefas, $$ é o processo principal: sem ele, elas também param.
principal_vivo() { kill -0 $$ 2>/dev/null; }

dormir() {  # espera N segundos, mas desiste se o processo principal sumir
  local fim=$(($(date +%s) + $1))
  while principal_vivo && [ "$(date +%s)" -lt "$fim" ]; do sleep 5 & wait $!; done
}

# Mantém uma câmera gravando para sempre: reconecta quando cai ou trava.
gravar() {
  local nome=$1 url=$2 pid="" f estado anterior parado espera=5 inicio
  local sem_video busca=0 buscas=0 onde
  trap '[ -n "$pid" ] && encerrar "$pid"; rm -f "$ESTADO/$nome.ok"; arquivar "$nome" todos; exit 0' TERM INT
  mkdir -p "$GRAVANDO/$nome"
  rm -f "$ESTADO/$nome.ok" "$ESTADO/$nome.erro"
  # Se o Android matou só esta tarefa, o ffmpeg antigo pode ter sobrado.
  f=$(cat "$ESTADO/$nome.ffmpeg" 2>/dev/null)
  [ -n "$f" ] && ps -p "$f" -o args= 2>/dev/null | grep -qF "$GRAVANDO/$nome/" && encerrar "$f"
  sem_video=$(date +%s)
  while principal_vivo; do
    arquivar "$nome" todos
    # Confere se o IP ainda é desta câmera. Após 45s sem vídeo, procura na rede:
    # 3 buscas seguidas e depois uma a cada 5 minutos.
    onde=""
    if [ $(($(date +%s) - sem_video)) -ge 45 ] && [ "$(date +%s)" -ge "$busca" ]; then
      onde=buscar; buscas=$((buscas + 1))
      busca=$(($(date +%s) + (buscas < 3 ? 30 : 300)))
    fi
    if [ -f "$PAINEL" ] && command -v python3 >/dev/null; then
      STORAGECAM_DIR="$RAIZ" python3 "$PAINEL" localizar "$nome" $onde 2>/dev/null
      case $? in
        3) log "[$nome] mudou de IP, cadastro atualizado" ;;
        4) log "[$nome] o IP agora é de outro aparelho, procurando de novo em 1 minuto"
           dormir 60; continue ;;
      esac
    fi
    f=$(awk -F'\t' -v n="$nome" '$1 == n {print $2; exit}' "$CAMERAS")
    [ -n "$f" ] && url=$f
    log "[$nome] conectando"
    inicio=$(date +%s)
    # Vídeo é copiado sem recompressão (quase sem CPU). O mp4 é fragmentado
    # para continuar abrindo mesmo se for cortado no meio.
    # Sem -nostdin de propósito: com ele o ffmpeg 7 ignora o pedido de parar.
    ffmpeg -hide_banner -loglevel error \
      -rtsp_transport tcp -timeout 15000000 -i "$url" \
      -map 0:v:0 -map '0:a:0?' -c:v copy -c:a aac -b:a 32k \
      -f segment -segment_time "$SEGMENTO" -segment_atclocktime 1 \
      -reset_timestamps 1 -strftime 1 -segment_format mp4 \
      -segment_format_options movflags=+frag_keyframe+empty_moov+default_base_moof:flush_packets=1 \
      "$GRAVANDO/$nome/${nome}_%Y-%m-%d_%H-%M-%S.mp4" \
      </dev/null 2>"$RAIZ/ffmpeg-$nome.log" &
    pid=$!
    echo "$pid" > "$ESTADO/$nome.ffmpeg"
    anterior=""; parado=0
    while kill -0 "$pid" 2>/dev/null; do
      sleep 5 & wait $!
      principal_vivo || { encerrar "$pid"; break; }
      arquivar "$nome"
      estado=""
      for f in "$GRAVANDO/$nome"/*.mp4; do
        [ -e "$f" ] && estado="$f $(wc -c < "$f")"
      done
      if [ "$estado" = "$anterior" ]; then parado=$((parado + 5)); else parado=0; fi
      anterior=$estado
      # Sinal lido pelo "status": existe só enquanto chega vídeo de verdade.
      if [ -n "$estado" ] && [ "$parado" -lt 15 ]; then touch "$ESTADO/$nome.ok"; rm -f "$ESTADO/$nome.erro"
        sem_video=$(date +%s); buscas=0; busca=0; espera=5
      else rm -f "$ESTADO/$nome.ok"; fi
      if [ "$parado" -ge 60 ]; then
        log "[$nome] sem vídeo novo há 60s, reiniciando"
        kill -9 "$pid" 2>/dev/null
        break
      fi
    done
    wait "$pid" 2>/dev/null
    pid=""
    rm -f "$ESTADO/$nome.ok"
    # Nunca registra a URL: ela contém a chave de acesso.
    log "[$nome] caiu: $(tail -n 1 "$RAIZ/ffmpeg-$nome.log" | sed 's#rtsp://[^ ]*#(câmera)#g')"
    if grep -q '401 Unauthorized' "$RAIZ/ffmpeg-$nome.log"; then
      # Insistir com a chave errada faz a câmera bloquear o acesso.
      echo chave > "$ESTADO/$nome.erro"; espera=300
    elif [ $(($(date +%s) - inicio)) -gt 60 ]; then espera=5
    elif [ "$espera" -lt 20 ]; then espera=$((espera * 2))
    else espera=30; fi
    dormir "$espera"
  done
  arquivar "$nome" todos
}

# --------------------------------------------------------------- movimento

# Imprime MOTIVO<TAB>MOVIMENTO<TAB>SOM. O motivo é movimento, barulho ou nada.
# O detector aprende o que é normal em cada câmera; as contas estão em detector.py.
analisar() {  # analisar CAMERA ARQUIVO LIMIAR
  STORAGECAM_DIR="$RAIZ" python3 "$DETECTOR" "$1" "$2" "$3" "$BARULHO" 2>/dev/null
}

limiar_de() {
  awk -F'\t' -v n="$1" -v p="$LIMIAR" '$1 == n {print ($3 != "" ? $3 : p); exit}' "$CAMERAS"
}

mover() {  # mover ARQUIVO PASTA CAMERA -> PASTA/CAMERA/AAAA-MM-DD/
  local dia=${1%_*}; dia=${dia##*_}
  mkdir -p "$2/$3/$dia" && mv "$1" "$2/$3/$dia/"
}

# Com movimento ou barulho, envia o trecho, o anterior e o seguinte. O resto fica na guarda.
triar() {
  local pasta nome f v motivo ant teve
  for pasta in "$TRIAGEM"/*/; do
    [ -d "$pasta" ] || continue
    nome=$(basename "$pasta")
    for f in "$pasta"*.mp4; do
      [ -e "$f" ] || continue
      teve=0; ant=""
      [ -f "$ESTADO/$nome.triagem" ] && IFS="$TAB" read -r teve ant < "$ESTADO/$nome.triagem"
      # Na dúvida, envia: falha na análise conta como movimento.
      v=$(analisar "$nome" "$f" "$(limiar_de "$nome")") && [ -n "$v" ] || v="falhou$TAB-$TAB-"
      motivo=${v%%"$TAB"*}
      if [ "$motivo" != nada ]; then
        [ -n "$ant" ] && [ -e "$ant" ] && mover "$ant" "$PRONTO" "$nome"
        mover "$f" "$PRONTO" "$nome" || continue
        teve=1; ant=""
      elif [ "$teve" = 1 ]; then
        mover "$f" "$PRONTO" "$nome" || continue
        teve=0; ant=""
      else
        mover "$f" "$GUARDA" "$nome" || continue
        ant=${f##*/}; ant=${ant%_*}; ant="$GUARDA/$nome/${ant##*_}/${f##*/}"
      fi
      printf '%s\t%s\n' "$teve" "$ant" > "$ESTADO/$nome.triagem"
      printf '%s\t%s\n' "${f##*/}" "$v" >> "$ESTADO/$nome.medidas"
    done
    if [ -f "$ESTADO/$nome.medidas" ] && [ "$(wc -l < "$ESTADO/$nome.medidas")" -gt 3000 ]; then
      tail -n 1500 "$ESTADO/$nome.medidas" > "$ESTADO/$nome.tmp" && mv "$ESTADO/$nome.tmp" "$ESTADO/$nome.medidas"
    fi
  done
}

limpar_guarda() {
  find "$GUARDA" -name '*.mp4' -mmin +$((HORAS_LOCAL * 60)) -delete
  find "$GUARDA" -mindepth 1 -type d -empty -delete
}

# ------------------------------------------------------------------- envio

contar()    { find "$1" -name '*.mp4' | wc -l | tr -d ' '; }
pendentes() { contar "$PRONTO"; }

chamar_rclone() {  # em segundo plano, para o "parar" não esperar um envio longo
  rclone "$@" --log-file "$RAIZ/rclone.log" --log-level ERROR &
  envio=$!
  wait "$envio"
}

enviar() {
  [ "$(pendentes)" -gt 0 ] || return 0
  # "move" só apaga do celular depois de conferir o arquivo na nuvem.
  if chamar_rclone move "$PRONTO" "$DESTINO" --include '*.mp4' --no-traverse \
      --transfers 2 --retries 1 --timeout 60s --contimeout 20s --delete-empty-src-dirs
  then
    date '+%F %T' > "$RAIZ/ultimo-envio"
    rm -f "$ESTADO/envio.erro"
  else
    touch "$ESTADO/envio.erro"     # o painel avisa enquanto este arquivo existir
    log "envio falhou ($(pendentes) na fila), tento de novo em 1 minuto"
    dormir 50
  fi
}

limpar_nuvem() {
  [ "$DIAS_NUVEM" -gt 0 ] || return 0
  # Só toca em arquivos com o formato criado aqui. Sem lixeira, porque a
  # lixeira do Google Drive continua ocupando a cota.
  chamar_rclone delete "$DESTINO" --min-age "${DIAS_NUVEM}d" --rmdirs \
    --include '/*/[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]/*.mp4' \
    --drive-use-trash=false || log "limpeza da nuvem falhou"
}

livre_mb() { df -Pk "$RAIZ" | awk 'NR==2 {print int($4 / 1024)}'; }

liberar_espaco() {
  local f base
  for base in "$GUARDA" "$PRONTO"; do
    while [ "$(livre_mb)" -lt "$LIVRE_MIN_MB" ] && [ "$(contar "$base")" -gt 0 ]; do
      log "pouco espaço no celular, apagando os trechos mais antigos de $(basename "$base")"
      # O nome termina em AAAA-MM-DD_HH-MM-SS.mp4 (23 letras): ordena por ele.
      find "$base" -name '*.mp4' | awk '{print substr($0, length($0) - 22) "\t" $0}' \
        | sort | head -n 20 | cut -f2- | while IFS= read -r f; do rm -f "$f"; done
    done
  done
}

# ----------------------------------------------------------------- serviço

e_gravacao() { ps -p "$1" -o args= 2>/dev/null | grep -q 'storagecam.* rodar *$'; }

rodando() {
  local p
  [ -f "$PIDF" ] && p=$(cat "$PIDF") && [ -n "$p" ] && e_gravacao "$p"
}

tarefa_espaco()  { while principal_vivo; do liberar_espaco; limpar_guarda; dormir 30; done; }
tarefa_triagem() {
  # Ao parar, deixa terminar a análise em andamento: assim nada fica solto.
  trap 'exit 0' TERM INT
  while principal_vivo; do triar; dormir 5; done
}
tarefa_envio() {
  local ultima=0 envio=""
  trap '[ -n "$envio" ] && kill "$envio" 2>/dev/null; exit 0' TERM INT
  while principal_vivo; do
    enviar
    if [ $(($(date +%s) - ultima)) -ge 3600 ]; then
      limpar_nuvem
      ultima=$(date +%s)
      if [ "$(wc -c < "$LOG")" -gt 1000000 ]; then
        tail -n 2000 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"
      fi
    fi
    dormir 10
  done
}

rodar() {
  local nome url _ i p tipos=() nomes=() urls=() pids=()
  rodando && erro "já está rodando"
  [ -s "$CAMERAS" ] || erro "nenhuma câmera cadastrada. Use: storagecam camera"
  # Tarefas que sobraram de uma execução morta pelo Android gravariam em dobro.
  if [ -f "$RAIZ/tarefas.pid" ]; then
    for p in $(cat "$RAIZ/tarefas.pid"); do e_gravacao "$p" && kill "$p" 2>/dev/null; done
    for i in 1 2 3 4 5 6; do
      for p in $(cat "$RAIZ/tarefas.pid"); do e_gravacao "$p" && { sleep 1; break; }; done
    done
  fi
  echo $$ > "$PIDF"
  command -v termux-wake-lock >/dev/null && termux-wake-lock
  while IFS="$TAB" read -r nome url _; do
    [ -n "$url" ] || continue
    tipos+=(gravar); nomes+=("$nome"); urls+=("$url")
  done < "$CAMERAS"
  for p in tarefa_espaco tarefa_triagem tarefa_envio; do tipos+=("$p"); nomes+=(""); urls+=(""); done
  trap 'trap - TERM INT; kill "${pids[@]}" 2>/dev/null; wait "${pids[@]}" 2>/dev/null; rm -f "$PIDF" "$RAIZ/tarefas.pid"; log "parado"; exit 0' TERM INT
  log "iniciado"
  # Liga cada tarefa e religa a que morrer (o Android pode matar uma só).
  while :; do
    for i in "${!tipos[@]}"; do
      [ -n "${pids[i]:-}" ] && kill -0 "${pids[i]}" 2>/dev/null && continue
      [ -n "${pids[i]:-}" ] && log "tarefa ${tipos[i]} ${nomes[i]} morreu, religando"
      "${tipos[i]}" "${nomes[i]}" "${urls[i]}" &
      pids[i]=$!
      echo "${pids[@]}" > "$RAIZ/tarefas.pid"
    done
    sleep 5 & wait $!
  done
}

iniciar() {
  rodando && { echo "Já está rodando."; return; }
  [ -s "$CAMERAS" ] || erro "nenhuma câmera cadastrada. Use: storagecam camera"
  nohup bash "$0" rodar >/dev/null 2>>"$LOG" &
  sleep 2
  rodando && echo "Gravando. Acompanhe com: storagecam status" || erro "não iniciou, veja $LOG"
}

parar() {
  local p i=0
  rodando || { echo "Não está rodando."; return; }
  p=$(cat "$PIDF"); kill "$p"
  while kill -0 "$p" 2>/dev/null && [ $i -lt 20 ]; do sleep 1; i=$((i + 1)); done
  kill -0 "$p" 2>/dev/null && erro "ainda encerrando, tente de novo"
  painel_rodando || { command -v termux-wake-unlock >/dev/null && termux-wake-unlock; }
  echo "Parado."
}

status() {
  local nome url _
  rodando && echo "Serviço: rodando" || echo "Serviço: PARADO"
  while IFS="$TAB" read -r nome url _; do
    [ -n "$url" ] || continue
    if rodando && [ -e "$ESTADO/$nome.ok" ]; then echo "  $nome: gravando"
    else echo "  $nome: SEM VÍDEO"; fi
  done < "$CAMERAS"
  echo "Aguardando análise: $(contar "$TRIAGEM")"
  echo "Com movimento, na fila de envio: $(pendentes)"
  echo "Sem movimento, só no celular: $(contar "$GUARDA")"
  echo "Último envio: $(cat "$RAIZ/ultimo-envio" 2>/dev/null || echo nunca)"
  echo "Livre no celular: $(livre_mb) MB"
  echo "Últimos eventos:"; tail -n 5 "$LOG" 2>/dev/null | sed 's/^/  /'
}

# ------------------------------------------------------------ configuração

codificar() {  # protege caracteres especiais da chave dentro da URL
  local LC_ALL=C s=$1 i c     # LC_ALL=C percorre byte a byte, para acentos
  for ((i = 0; i < ${#s}; i++)); do
    c=${s:i:1}
    case $c in [a-zA-Z0-9._~-]) printf %s "$c" ;; *) printf '%%%02X' $(($(printf '%d' "'$c") & 255)) ;; esac
  done
}

# Baixa 8s de vídeo e devolve "resolução<TAB>GB por dia"; falha se não abrir.
medir() {
  local t="$RAIZ/teste.mp4" bytes res
  rm -f "$t"
  ffmpeg -nostdin -y -hide_banner -loglevel error -rtsp_transport tcp \
    -timeout 8000000 -i "$1" -t 8 -map 0:v:0 -map '0:a:0?' -c:v copy \
    -c:a aac -b:a 32k "$t" 2>"$RAIZ/teste.log" </dev/null
  [ -s "$t" ] || return 1
  bytes=$(wc -c < "$t")
  res=$(ffmpeg -nostdin -hide_banner -i "$t" 2>&1 | grep -m1 'Video:' | grep -oE '[0-9]{3,4}x[0-9]{3,4}' | head -n 1)
  rm -f "$t"
  printf '%s\t%s\n' "${res:-?}" "$(LC_ALL=C awk -v b="$bytes" 'BEGIN {printf "%.1f", b / 8 * 86400 / 1e9}')"
}

camera() {
  local nome ip chave base caminho r n=0 urls=() op
  read -rp "Nome da câmera (ex: garagem): " nome
  nome=$(printf %s "$nome" | tr 'A-Z ' 'a-z-' | tr -cd 'a-z0-9-')
  [ -n "$nome" ] || erro "use letras sem acento ou números no nome"
  read -rp "IP da câmera (ex: 192.168.0.25): " ip
  read -rsp "Chave de acesso (a que você criou no app Mibo ou a da etiqueta; não aparece ao digitar): " chave; echo
  base="rtsp://admin:$(codificar "$chave")@$ip"
  case $ip in *:*) ;; *) base="$base:554" ;; esac
  echo "Testando, leva até 1 minuto..."
  # Linha iM/Dahua usa realmonitor (0 = HD, 1 = econômica); a iC3 usa /live.
  for caminho in '/cam/realmonitor?channel=1&subtype=0' \
                 '/cam/realmonitor?channel=1&subtype=1' /live/mpeg4 /live/h264; do
    [ "$n" -gt 0 ] && case $caminho in /live*) continue ;; esac
    if r=$(medir "$base$caminho"); then
      n=$((n + 1)); urls[n]="$base$caminho"
      echo "  $n) ${r%%"$TAB"*}, cerca de ${r##*"$TAB"} GB por dia gravando direto"
    fi
  done
  if [ "$n" -eq 0 ]; then
    if grep -q '401 Unauthorized' "$RAIZ/teste.log"; then erro "a câmera respondeu, mas recusou a chave de acesso"; fi
    erro "não consegui abrir o vídeo. Confira o IP e se o celular está no mesmo Wi-Fi"
  fi
  op=1
  if [ "$n" -gt 1 ]; then read -rp "Qual qualidade gravar? [1]: " op; op=${op:-1}; fi
  case $op in *[!0-9]*) erro "opção inválida" ;; esac
  [ -n "${urls[op]:-}" ] || erro "opção inválida"
  { grep -v "^$nome$TAB" "$CAMERAS"; printf '%s\t%s\n' "$nome" "${urls[op]}"; } > "$CAMERAS.tmp"
  mv "$CAMERAS.tmp" "$CAMERAS"
  echo "Câmera \"$nome\" salva."
  rodando && echo "Para valer: storagecam parar && storagecam iniciar"
  return 0
}

nuvem() {
  local op id segredo
  echo "1) Google Drive   2) OneDrive, Dropbox ou iCloud (o iCloud pede novo login a cada 30 dias)"
  read -rp "Qual nuvem? [1]: " op
  if [ "${op:-1}" = 1 ]; then
    # O ID compartilhado do rclone está sendo desativado pelo projeto em 2026.
    echo "Você precisa de um ID de cliente Google próprio (gratuito, veja o README)."
    read -rp "ID do cliente: " id
    read -rp "Chave secreta do cliente: " segredo
    [ -n "$id" ] && [ -n "$segredo" ] || erro "informe o ID e a chave secreta"
    echo "Abra no navegador deste celular o link que vai aparecer e autorize."
    # drive.file: o StorageCam só enxerga os arquivos que ele mesmo criou.
    rclone config create nuvem drive scope=drive.file client_id="$id" client_secret="$segredo" >/dev/null \
      || erro "a autorização não foi concluída"
  else
    echo "Escolha \"n\" (new remote) e dê o nome: nuvem"
    rclone config
  fi
  echo "storagecam" | rclone rcat "$DESTINO/teste.txt" && rclone deletefile "$DESTINO/teste.txt" \
    && echo "Nuvem funcionando." || erro "não consegui gravar na nuvem"
}

# Página de configuração, aberta no navegador de qualquer aparelho do Wi-Fi.
painel_rodando() {
  local p
  [ -f "$RAIZ/painel.pid" ] && p=$(cat "$RAIZ/painel.pid") && [ -n "$p" ] \
    && ps -p "$p" -o args= 2>/dev/null | grep -q 'painel-rodar'
}

porta_aberta() { (exec 3<>"/dev/tcp/127.0.0.1/${STORAGECAM_PORTA:-8080}") 2>/dev/null; }

painel-rodar() {
  local filho=""
  echo $$ > "$RAIZ/painel.pid"
  trap '[ -n "$filho" ] && kill "$filho" 2>/dev/null; rm -f "$RAIZ/painel.pid"; exit 0' TERM INT
  while :; do
    STORAGECAM_DIR="$RAIZ" STORAGECAM_SH="$0" python3 "$PAINEL" &
    filho=$!
    wait "$filho"
    log "painel fechou, abrindo de novo"
    sleep 5 & wait $!
  done
}

painel() {
  if [ "${1:-}" = parar ]; then
    painel_rodando && kill "$(cat "$RAIZ/painel.pid")"
    echo "Painel parado."; return
  fi
  [ -f "$PAINEL" ] || erro "não encontrei o arquivo painel.py"
  if ! painel_rodando; then
    porta_aberta && erro "outro programa já usa a porta ${STORAGECAM_PORTA:-8080}"
    command -v termux-wake-lock >/dev/null && termux-wake-lock
    nohup bash "$0" painel-rodar >/dev/null 2>>"$RAIZ/painel.log" </dev/null &
    for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do porta_aberta && break; sleep 1; done
    porta_aberta || erro "o painel não abriu, veja $RAIZ/painel.log"
  fi
  echo "Painel aberto em http://127.0.0.1:${STORAGECAM_PORTA:-8080} neste celular."
  echo "Nos outros aparelhos do Wi-Fi, troque 127.0.0.1 pelo IP deste celular."
}

# Esqueceu a senha: apaga o acesso, e o painel pede para criar outro.
senha() {
  rm -f "$RAIZ/painel.json"
  echo "Acesso apagado. Abra o painel neste celular para criar outro usuário e senha."
}

sensibilidade() {
  local nome=${1:-} valor=${2:-}
  grep -q "^$nome$TAB" "$CAMERAS" && [ -n "$nome" ] || erro "uso: storagecam sensibilidade NOME [VALOR]"
  if [ -n "$valor" ]; then
    case $valor in *[!0-9.]*|.|*.*.*) erro "use um número, ex: 0.2" ;; esac
    awk -F'\t' -v OFS='\t' -v n="$nome" -v v="$valor" '$1 == n {$3 = v} {print}' "$CAMERAS" > "$CAMERAS.tmp" \
      && mv "$CAMERAS.tmp" "$CAMERAS"
  fi
  echo "$nome: envia quando pelo menos $(limiar_de "$nome")% da imagem muda além do normal."
  echo "Últimas medidas (arquivo, motivo, movimento em %, som em dB):"
  tail -n 15 "$ESTADO/$nome.medidas" 2>/dev/null | sed 's/^/  /'
}

# Experimental: pede à câmera um período gravado no cartão, pela rede.
cartao() {
  local nome=${1:-} dia=${2:-} hora=${3:-} min=${4:-10} url base ini fim t saida
  [ -n "$hora" ] || erro 'uso: storagecam cartao NOME 2026-12-25 02:30 [minutos]'
  url=$(grep "^$nome$TAB" "$CAMERAS" | cut -f2)
  case $url in */cam/realmonitor*) ;; *) erro "câmera inexistente ou sem suporte" ;; esac
  base=${url%%/cam/realmonitor*}
  t=$(date -d "$dia $hora" +%s) || erro "data inválida"
  ini=$(date -d "@$t" +%Y_%m_%d_%H_%M_%S); fim=$(date -d "@$((t + min * 60))" +%Y_%m_%d_%H_%M_%S)
  saida="$RAIZ/cartao_${nome}_$ini.mp4"
  echo "Baixando $min min em tempo real..."
  ffmpeg -y -hide_banner -loglevel error -rtsp_transport tcp -timeout 15000000 \
    -i "$base/cam/playback?channel=1&starttime=$ini&endtime=$fim" -t $((min * 60)) \
    -map 0:v:0 -map '0:a:0?' -c:v copy -c:a aac "$saida" </dev/null 2>"$RAIZ/teste.log"
  [ -s "$saida" ] || erro "esta câmera não liberou o cartão pela rede"
  mkdir -p "$PRONTO/$nome/$dia" && mv "$saida" "$PRONTO/$nome/$dia/${nome}_cartao_$(date -d "@$t" +%F_%H-%M-%S).mp4"
  echo "Pronto, entrou na fila de envio."
}

# Registro do StorageCam no Google, usado pelo botão "Conectar com o Google".
copiar_google() {
  local g; g="$(dirname "$PAINEL")/google_app.json"
  [ -f "$g" ] && install -m 600 "$g" "$PREFIX/share/storagecam/google_app.json"
  return 0
}

# Troca os programas sem mexer em câmeras, senhas e vídeos.
atualizar() {
  local ligado=""
  [ -x "${PREFIX:-}/bin/storagecam" ] || erro "ainda não está instalado. Use: storagecam instalar"
  [ -f "$PAINEL" ] && [ -f "$DETECTOR" ] || erro "deixe o painel.py e o detector.py na mesma pasta do storagecam.sh"
  rodando && { ligado=1; parar; }
  painel parar
  for _ in 1 2 3 4 5 6 7 8 9 10; do porta_aberta || break; sleep 1; done
  install -m 700 "$0" "$PREFIX/bin/storagecam" && cp "$PAINEL" "$DETECTOR" "$PREFIX/share/storagecam/" \
    || erro "não consegui copiar os arquivos"
  copiar_google
  "$PREFIX/bin/storagecam" painel
  [ -n "$ligado" ] && "$PREFIX/bin/storagecam" iniciar
  echo "Atualizado."
}

instalar() {
  [ -n "${PREFIX:-}" ] && command -v pkg >/dev/null || erro "rode dentro do Termux"
  pkg update -y && pkg install -y ffmpeg rclone python termux-api || erro "falha ao instalar pacotes"
  [ "$0" -ef "$PREFIX/bin/storagecam" ] || install -m 700 "$0" "$PREFIX/bin/storagecam"
  [ "$PAINEL" -ef "$PREFIX/share/storagecam/painel.py" ] || {
    mkdir -p "$PREFIX/share/storagecam"
    cp "$PAINEL" "$DETECTOR" "$PREFIX/share/storagecam/" || erro "deixe o painel.py e o detector.py na mesma pasta do storagecam.sh"
    copiar_google
  }
  mkdir -p "$HOME/.termux/boot"
  printf '#!%s/bin/sh\n%s/bin/bash %s/bin/storagecam painel\n%s/bin/bash %s/bin/storagecam iniciar\n' \
    "$PREFIX" "$PREFIX" "$PREFIX" "$PREFIX" "$PREFIX" > "$HOME/.termux/boot/storagecam"
  chmod 700 "$HOME/.termux/boot/storagecam"
  echo "Instalado. Agora rode: storagecam painel"
}

case ${1:-} in
  instalar|atualizar|nuvem|camera|iniciar|parar|status|rodar) "$1" ;;
  senha|painel-rodar) "$1" ;;
  painel|cartao|sensibilidade) c=$1; shift; "$c" "$@" ;;
  *) cat <<'EOF'
StorageCam: grava câmeras Intelbras Mibo e envia o movimento para a nuvem

  storagecam instalar   instala no Termux e liga junto com o celular
  storagecam painel     abre a página de configuração (painel parar: fecha)
  storagecam senha      apaga o usuário e a senha do painel para criar outros
  storagecam nuvem      conecta Google Drive, OneDrive, Dropbox ou iCloud
  storagecam camera     cadastra e testa uma câmera
  storagecam iniciar    começa a gravar
  storagecam parar      para de gravar
  storagecam status     mostra se está tudo funcionando
  storagecam sensibilidade NOME [VALOR]
                        mostra ou ajusta o detector de movimento
  storagecam cartao NOME DATA HORA [MIN]
                        busca um período no cartão da câmera (experimental)
EOF
esac
