# StorageCam

Transforma um celular Android antigo no gravador das suas câmeras Intelbras Mibo. Ele recebe o vídeo
pelo Wi-Fi de casa e envia para o seu Google Drive as imagens com movimento ou barulho alto. Se levarem
a câmera, o vídeo já está fora dela.

- **Site:** https://wisleymoura.github.io/storagecam/
- **Baixar o app:** [StorageCam.apk](https://github.com/wisleymoura/storagecam/releases/latest/download/StorageCam.apk),
  para Android 8 ou mais novo

## O que ele faz

- Grava todas as câmeras o tempo todo, inclusive com a tela bloqueada, e volta sozinho se o celular reiniciar.
- Envia para o Google Drive só os minutos com movimento ou barulho alto. O resto fica até 24 horas no celular.
- Mostra as câmeras ao vivo, em telas que você monta, e reproduz as gravações de todas elas ao mesmo tempo.
- Salva na galeria do celular uma cena de até 10 minutos, de uma ou de várias câmeras.
- Abre no navegador de qualquer aparelho do mesmo Wi-Fi, com usuário e senha.
- Encontra a câmera de novo quando o IP dela muda.

## Como instalar

1. No celular que vai gravar, baixe o [StorageCam.apk](https://github.com/wisleymoura/storagecam/releases/latest/download/StorageCam.apk)
   e abra o arquivo. O Android pede para permitir a instalação, porque o app não vem da Play Store.
2. Crie o usuário e a senha do painel.
3. Adicione as câmeras. A chave de acesso é a que foi criada no cadastro do app Mibo.
4. Em Configurações, toque em **Conectar com o Google** e escolha a sua conta.
5. Toque em **Iniciar gravação** e permita que o app funcione sem restrição de bateria.

Deixe o celular na tomada e no Wi-Fi. O painel não é criptografado: use uma senha exclusiva e
nunca abra a porta 8090 para a internet.

## Código

O código do app está em [`app-android`](app-android): Kotlin, sem servidor e com uma única biblioteca de
fora, a do login do Google. Para montar, use o Android SDK 35, o JDK 17 e o Gradle 9.5 ou mais novo:

```
cd app-android
gradle assembleDebug
```

O Google reconhece o app pela assinatura. Se você montar a sua própria versão, a conexão com o Drive só
funciona depois de criar, no Google Cloud, um cliente OAuth do tipo Android com o nome do pacote e a
impressão SHA-1 da sua chave.

Projeto independente, sem vínculo com a Intelbras ou o Google.
