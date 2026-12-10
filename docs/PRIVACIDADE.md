# Política de privacidade do CuePoint

Última atualização: 10/12/2026.

O CuePoint é um programa de curadoria musical que roda nos seus aparelhos (extensão do Chrome,
serviço do PC no Windows e app Android). Não existe servidor do CuePoint: nenhum dado seu vai para
o autor do programa.

## O que fica nos seus aparelhos

- **Biblioteca:** pesquisas, decisões, categorias, playlists e os dados das faixas (título, artista,
  link e identificador do SoundCloud, capa). Fica no navegador (IndexedDB), no serviço do PC e no
  app, e só é trocada entre os **seus** aparelhos pareados, pela rede local, com conexão cifrada.
- **Backups:** arquivos JSON que você gera, na pasta que escolher.
- **Exportação para o SoundCloud** (opcional, exige Artist Pro): o código e a senha do app que
  **você** registrou no SoundCloud e os tokens de acesso ficam no serviço do PC, cifrados com a sua
  conta do Windows. Não entram na sincronização. Se você usar **Enviar para o celular**, o código e
  a senha do app vão uma única vez para o seu celular pareado, pela conexão cifrada do pareamento.
  No celular, eles e os tokens de acesso do próprio celular ficam cifrados pelo Android (Keystore),
  fora do backup.

## O que é enviado ao SoundCloud

Os pedidos abaixo só acontecem depois de um clique (ou toque) seu; sem clique, eles não são feitos.

Quando você usa a exportação:

- o nome, a descrição e as faixas (identificadores) da playlist que você exporta ou atualiza;
- os pedidos de login, renovação de acesso e desconexão;
- os links de faixas sem identificador, para o SoundCloud dizer qual é a faixa.

No app Android, para descobrir o link de uma faixa que só tem o identificador:

- **o identificador da faixa**, numa leitura da página pública do player do SoundCloud
  (`w.soundcloud.com/player`). Isso acontece só quando você decide a faixa (✓ ou ✗, pela
  notificação ou pela tela Curadoria) ou toca em **Buscar links** (tela Músicas). Não vai login,
  token nem dado da sua conta. Sem esse toque, o identificador não é enviado.

O CuePoint guarda do SoundCloud apenas o identificador da playlist exportada, para poder
atualizá-la depois, e o link das faixas buscado como acima. O nome da sua conta é mostrado na tela
e não é gravado.

## O que é enviado ao Soundiiz

Só quando você usa **SoundCloud via Soundiiz**, na extensão ou no app Android, e
só depois de um clique (ou toque) seu:

- o nome e a descrição da playlist;
- o título e o artista de cada música, na ordem da playlist.

Não vão identificadores nem links do SoundCloud, tokens, nem dados de outras playlists. O Soundiiz
devolve um link de importação temporário (24 horas), que o CuePoint abre e não guarda. O que
acontece na página do Soundiiz segue a política de privacidade do próprio Soundiiz
(https://soundiiz.com).

## Leitura no celular

O app Android lê a sessão de mídia do app do SoundCloud (título, artista e identificador da faixa
que está tocando), pelo acesso às notificações que você autoriza. Nada disso sai do aparelho, a não
ser para os seus aparelhos pareados e, por clique seu, o identificador da faixa para buscar o link
(veja *O que é enviado ao SoundCloud*).

## Seus controles

- **Desconectar** (Configurações → Exportar para o SoundCloud, na extensão ou no app Android)
  revoga o acesso daquele aparelho no SoundCloud e apaga os tokens na hora. **Remover
  credenciais** apaga também o código e a senha do app daquele aparelho.
- Você também pode revogar o acesso em soundcloud.com, nas configurações de apps conectados.
- Desinstalar a extensão, o serviço do PC ou o app apaga os dados locais de cada um
  (`%LOCALAPPDATA%\CuePoint` guarda os do serviço do PC).

## Contato

Dúvidas e pedidos: abra uma issue em https://github.com/elfo170/cuepoint/issues.
