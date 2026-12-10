# CuePoint — app Android

App de curadoria no celular: lê a faixa do SoundCloud pela sessão de mídia, mostra a notificação
com ✓ / ✗ / Categorias, guarda a biblioteca no Room e sincroniza com o PC pela rede local.

## Módulos

| Módulo  | Conteúdo                                                                                         |
| ------- | ------------------------------------------------------------------------------------------------ |
| `:core` | Kotlin/JVM puro: ids, HLC, mesclagem, protocolo, assinatura e backup. Testado com `spec/vectors` |
| `:app`  | Android: Room, Compose, leitura da sessão de mídia, notificação, sincronização e backup          |

## Requisitos

- Android Studio (o build usa o JBR dele: o `java` do sistema não serve para o AGP).
- Android SDK com a plataforma 35 (`android/local.properties` com `sdk.dir`, fora do git).
- Celular com Android 8.0 ou mais novo (minSdk 26).

## Build e testes

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
android\gradlew.bat -p android test assembleDebug     # testes (:core e :app) + APK de debug
android\gradlew.bat -p android assembleRelease        # APK de release assinado
```

Da raiz também dá para usar `npm run android -- <tarefas>` e `npm run android:check`.

Saídas:

- debug: `android/app/build/outputs/apk/debug/app-debug.apk`
- release: `android/app/build/outputs/apk/release/app-release.apk`

## Assinatura do release

A chave fica **fora do git** (`.gitignore`): `android/cuepoint-release.keystore` e
`android/keystore.properties`:

```properties
storeFile=cuepoint-release.keystore
storePassword=…
keyAlias=cuepoint
keyPassword=…
```

Sem o `keystore.properties`, o `assembleRelease` gera um APK sem assinatura. **Guarde uma cópia
da chave e da senha em lugar seguro**: atualizações do app precisam ser assinadas com a mesma
chave. Uma chave perdida obriga a desinstalar o app, e isso apaga os dados do celular.

Conferir a assinatura:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\35.0.1\apksigner.bat" verify --print-certs android\app\build\outputs\apk\release\app-release.apk
```

## Instalação manual

```powershell
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

O debug é outro pacote (`com.elfo170.cuepoint.debug`, nome **CuePoint (debug)**) e **convive com
o release** instalado: dá para testar sem mexer no app de uso diário. O debug tem dados,
identidade e permissões próprios: começa vazio, não fica pareado com o PC e precisa das mesmas
liberações abaixo. Se os dois tiverem acesso às notificações, os dois leem o SoundCloud e mostram
notificação.

```powershell
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Depois de instalar, abra o app e libere o **acesso às notificações** e a permissão de
**notificações**. No HyperOS/MIUI, libere também o **início automático** e tire o app da
**economia de bateria**. O próprio app mostra um cartão com esses ajustes.

## Backup

**Configurações → Backup e restauração.**

- **Formato:** `cuepoint-backup` v1, o mesmo do Chrome. Um JSON com todas as tabelas, o log de
  operações e o SHA-256 do conteúdo canônico. Backup do PC restaura no celular e vice-versa.
- **Pasta:** escolhida pelo usuário no seletor do sistema (ex.: `Downloads/CuePoint`). Sem pasta,
  os arquivos ficam no armazenamento do app (`Android/data/com.elfo170.cuepoint/files/backups`;
  no debug, `com.elfo170.cuepoint.debug`), e essa pasta é apagada na desinstalação.
- **Automático:** diário e a cada 100 alterações, só quando houve mudança. Pode ser desligado.
- **Restauração:** confere checksum, formato e referências antes de mexer em qualquer coisa,
  faz um backup de segurança (`…-antes-de-restaurar.json`) e substitui a biblioteca numa única
  transação. O celular **mantém o próprio id, as chaves e os pareamentos** e adota o usuário do
  backup.
- Backups antigos nunca são apagados.

## Link das faixas curtidas no celular

A sessão de mídia do app do SoundCloud entrega o número da faixa (`soundcloud_urn`), mas não o
link. Por isso, ao decidir pela notificação ou pela tela Curadoria (✓ ou ✗) uma faixa que só tem
o URN, o app busca o link e grava em
`soundcloud_url` (issue #11).

- **Como:** a página pública do player embutido,
  `https://w.soundcloud.com/player/?url=https%3A%2F%2Fapi.soundcloud.com%2Ftracks%2F<id>`, traz o
  link da faixa em `<link rel="canonical">`. Sem `client_id`, sem OAuth e sem chave nova
  (`media/TrackLinkResolver.kt`).
- **A decisão nunca espera pela rede.** A faixa entra numa fila local (`meta` `links.pending`, fora
  da sincronização e do backup) antes da primeira tentativa.
- **Sem internet, 429 ou erro do servidor:** nova tentativa ao abrir o app e na sincronização
  periódica (a cada 15 min, com rede), com espera crescente: 1 min, 5 min, 30 min, 2 h, 6 h e 24 h.
  São no máximo 8 tentativas. As 7 esperas somam ~2,4 dias, mais o tempo até a próxima abertura
  do app ou rodada da sincronização. Depois disso, a faixa só ganha mais uma rodada se for decidida
  de novo.
- **404 (faixa apagada ou privada):** marcada e não tentada de novo, nem com uma nova decisão.
- **A fila se limpa:** entradas encerradas (404 ou tentativas esgotadas) saem depois de 30 dias.
  Entradas de faixas que ganharam link, foram apagadas ou perderam o URN saem na hora.
- **Nunca sobrescreve** um link que já existe (do Chrome, de um compartilhamento ou que chegou pela
  sincronização durante a busca).
- **Grava só `soundcloud_url`** (operação `resolve`, como a resolução de conflitos), sem o
  `deleted_at` implícito. Assim, uma faixa apagada no PC antes da sincronização continua apagada.
- **A decisão pela notificação não espera a rede:** o lock da fila nunca fica preso durante o pedido
  HTTP.
- **Faixas antigas** sem link não entram na fila sozinhas. Só entram se voltarem a tocar e forem
  decididas pela notificação ou pela tela Curadoria (mudar a decisão pela Biblioteca não busca o
  link).

## Diagnóstico (adb, só leitura)

```powershell
adb logcat -s CuePointSync CuePointMedia CuePointBackup
```

- `CuePointSync`: descoberta e sincronização.
- `CuePointMedia`: leitura do SoundCloud e notificação de curadoria: conexão do serviço de
  leitura, sessão escolhida e encerrada, metadados lidos, notificação dispensada, reativada ao
  abrir o app e suprimida enquanto dispensada.

Os dois apps (release e debug) usam as mesmas tags. Para separar, use `-v uid` e compare com o
`uid` de cada pacote (`adb shell dumpsys package <pacote> | findstr uid`).
- `CuePointBackup`: falhas do backup automático.
