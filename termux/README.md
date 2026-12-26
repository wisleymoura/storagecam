# StorageCam no Termux

Grava câmeras Intelbras Mibo pela rede local, num celular Android, e envia para a
nuvem os trechos com movimento. Se levarem a câmera, o vídeo já está fora dela.

São três arquivos: `storagecam.sh`, que grava com `ffmpeg` e envia com `rclone`; `detector.py`,
que percebe movimento e barulho alto; e `painel.py`, a
página de configuração protegida por usuário e senha.

## Como funciona

1. O celular recebe o vídeo das câmeras o tempo todo, em arquivos de 1 minuto.
2. Cada arquivo é analisado. Com movimento ou barulho alto, vai para a nuvem junto com o minuto
   anterior e o seguinte.
3. Sem movimento, fica só no celular por até 24 horas e depois é apagado.
4. Sem internet, os vídeos esperam no celular e são enviados quando ela voltar.

O cartão de memória das câmeras continua gravando normalmente.

## 1. Preparar as câmeras

Não precisa mexer no roteador nem descobrir o IP de cada uma: o StorageCam procura as câmeras na rede e,
se alguma mudar de IP, a encontra de novo sozinho.

Tenha em mãos só a chave de acesso de cada câmera, criada no cadastro do app Mibo ou impressa na etiqueta.
Ela é digitada uma vez, ao adicionar a câmera.

## 2. Preparar o celular

1. Instale o [Termux](https://f-droid.org/packages/com.termux/) e o
   [Termux:Boot](https://f-droid.org/packages/com.termux.boot/) pelo F-Droid. Não misture
   com a versão da Play Store. Abra o Termux:Boot uma vez.
2. Nas configurações do Android, deixe a bateria do Termux e do Termux:Boot como
   **sem restrições**.
3. Ative as Opções do desenvolvedor (toque 7 vezes em "Número da versão") e ligue
   **Desativar restrições de processos filhos**. Sem isso o Android pode matar a gravação.
4. Conecte o celular na rede de 5 GHz e deixe-o na tomada, em local ventilado e escondido.

## 3. Instalar

Copie `storagecam.sh`, `detector.py` e `painel.py` para a mesma pasta do celular e, no Termux:

```sh
bash storagecam.sh instalar
storagecam painel
```

No Chrome do próprio celular, abra **http://127.0.0.1:8080** e crie o usuário e a senha. No
menu do Chrome, use **Adicionar à tela inicial** para abrir como um app.

Nos outros aparelhos do Wi-Fi, abra `http://IP-DO-CELULAR:8080`. Se o endereço do celular mudar, é só
usar o novo. A conexão não é criptografada: use uma senha exclusiva e nunca abra essa porta para a
internet.

Esqueceu a senha? Rode `storagecam senha` no Termux e crie outra no painel.

## 4. Conectar o Google Drive

No navegador do **próprio celular**, abra Configurações > Google Drive no painel, toque em
**Conectar com o Google**, escolha a conta e toque em **Permitir**. O StorageCam cria a pasta e só
enxerga os arquivos que ele mesmo enviou.

O botão usa um registro no Google que não vem neste repositório. Para ter o seu, gratuito: no
[Google Cloud](https://console.cloud.google.com/), crie um projeto, ative a **Google Drive API** e crie um
ID do cliente OAuth do tipo **App para computador**. Antes de instalar, salve os dois códigos em
`google_app.json`, ao lado do `painel.py`: `{"client_id": "...", "client_secret": "..."}`.

OneDrive e Dropbox também funcionam, mas só pelo Termux: `storagecam nuvem`, opção 2. O iCloud exige novo login a cada 30 dias.

## 5. Cadastrar as câmeras e começar

1. Em Configurações > Câmeras, toque em **Procurar câmeras na rede**, escolha uma, preencha
   nome e chave de acesso e toque em **Testar câmera**.
   Aparece uma foto do momento e o espaço que cada qualidade ocuparia.
2. Salve e repita para as outras câmeras.
3. Em Início, toque em **Iniciar gravação**. Tocar em uma câmera mostra o vídeo ao vivo.

Se o IP de uma câmera mudar, o StorageCam a procura na rede e atualiza o cadastro sozinho.

## Ajustes

| Quero | Como |
|---|---|
| Ver as medidas de movimento | `storagecam sensibilidade garagem` |
| Mais ou menos sensível | `storagecam sensibilidade garagem 0.4` (menor = mais sensível) |
| Apagar da nuvem após X dias | `DIAS_NUVEM=7` em `~/.storagecam/storagecam.conf` |
| Buscar um período no cartão | `storagecam cartao garagem 2026-12-25 02:30 10` (experimental) |

A sensibilidade, o prazo no Drive e as horas no celular também estão no painel. Depois de editar o `storagecam.conf` à mão, rode `storagecam parar` e `storagecam iniciar`.

`DIAS_NUVEM` vem desligado (`0`), porque a exclusão no Google Drive é definitiva. Enquanto
estiver assim, a nuvem enche até você apagar os vídeos.

## Limites

- Sem energia, câmeras e roteador param. Um nobreak pequeno resolve quedas curtas.
- Se levarem também o celular, perde-se o que ainda não foi enviado: em geral, o último minuto
  ou dois.
- O detector aprende o que é normal em cada parte da imagem, com base na última hora. Nos primeiros
  10 minutos ele envia mais do que o necessário. Um canto que muda o tempo todo, como uma TV ligada,
  deixa de contar: nele, só o resto da imagem é vigiado.
- Barulho alto: ajuste `BARULHO` no `storagecam.conf` (`alta`, `normal`, `baixa` ou `nao`).
- Chuva, árvores, faróis e a troca para visão noturna contam como movimento.
- As chaves das câmeras e o acesso à nuvem ficam em `~/.storagecam` e na configuração do
  rclone, legíveis por quem tiver o celular desbloqueado. Use bloqueio de tela.
