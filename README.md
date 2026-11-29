# cineminha_da_morena

**Cineminha da Morena** permite compartilhar a tela de um Android com uma pessoa pelo navegador. A página funciona sem conta. Cada sessão gera um novo link de convite.

## Como usar

1. Abra [Cineminha da Morena](https://sessao-a-dois.lucianofreiregamepla.chatgpt.site/) no Android e selecione **Baixar para Android**. Abra o APK. Se o Android pedir, permita a instalação pelo aplicativo que abriu o arquivo.
2. No app, toque em **Iniciar transmissão** e autorize o compartilhamento. A permissão de áudio permite capturar a reprodução dos apps compatíveis. Em aparelhos que oferecem a opção de compartilhar um único app, selecione o app do filme.
3. Envie o convite. A outra pessoa abre o link no Chrome, Safari ou Firefox e toca no ícone de som quando a transmissão começar.
4. Abra o filme no Android. Para parar de compartilhar, use **Encerrar transmissão** no app ou o controle de transmissão do Android.

O transmissor requer Android 10 ou superior e um aparelho ARM. O Android pode apresentar imagem preta ou áudio mudo se o app do filme restringir a captura.

## Desenvolvimento

O site está em `dist/`. O app está em `android/`. Para compilar o app, abra a pasta `android/` no Android Studio com JDK 17 ou superior e Android SDK 35. Com Gradle 8.10.2, execute `gradle -p android :app:assembleDebug`.

Para publicar a página em outra origem, ajuste `WATCH_URL` em `Room.java` antes de compilar. Copie o APK assinado para `dist/cineminha-da-morena.apk` e sirva `dist/` via HTTPS.

A sinalização usa PeerJS Cloud. WebRTC envia o vídeo e o som de forma criptografada ao navegador, com TURN quando necessário. A captura usa MediaProjection e AudioPlaybackCapture, e o app gera um convite aleatório para uma única pessoa convidada por sessão.
