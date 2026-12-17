# Implementação standalone — 06/12/2026

Status: implementação experimental real; os critérios de aceitação ainda não estão completos. Não é uma entrega declarada pronta para uso diário. Consulte RESULTADOS_TESTES.md.

## Fontes e licenças

A UI principal é exatamente a base Kotlin/Compose extraída de `originais/opencode-android-dev.zip`, com integração no módulo app. O ZIP não informa o commit original; não se inventou um SHA. O hash do ZIP identifica o snapshot. Os módulos e Gradle wrapper foram preservados. A branch local é `standalone/arm64`; nada foi enviado a repositórios externos nem publicado.

Motor oficial: tag v2.4.4, commit `5b84793faccfc258d866080ae3d9bdc3586c6ae9`. Bun oficial 1.4.4, assets Android ARM64 e Linux host verificados contra os digests da release. O launcher Android chama a função oficial `ServerProcess.run` com `mode: stdio`, hostname 127.0.0.1 e porta 0. Implementações do agente, sessões, ferramentas, modelos e autenticação de provedores não foram reescritas. `standalone/engine/` contém os adaptadores de plataforma e o build completo; `patches/` registra diffs. O núcleo não foi atualizado para outra versão.

A comparação com o ELF Linux informado pelo usuário não foi feita; não se afirma identidade com aquele hash. Esse ELF GNU/Linux não é usado no app.

Bun Android usa JavaScriptCore e SQLite Bionic, não Node Linux, glibc nem rootfs. O ELF final tem interpretador `/system/bin/linker64`. O bundle contém os módulos de provedores por meio do mesmo gerador de runtime modules do build oficial. A UI web não é incluída, pois a interface é Compose. O bundle é construído sem bytecode cruzado e sem minificação: o build minificado apresentou SIGSEGV sob QEMU; manteve-se a variante sem minificação que passou no teste. `--smol` e o uso das CAs do sistema estão habilitados. Isso não comprova redução de RAM no telefone.

Referência Yhoanes: commit em SOURCES.lock.json, ELF Bionic confirmado estaticamente, mas arquitetura baseada em targetSdk 28 e binários sem receita completa do motor. Licença própria BY-NC/atribuição não foi adotada. Nenhum código, binário ou imagem desse repositório foi copiado para o APK. Seu oc-box/bootstrap não é dependência.

Infinite: upstream GPL-3.0-or-later, commit registrado. A cópia local tem 1695 linhas; upstream tem 1672; são diferentes. Nenhum trecho foi incorporado ao aplicativo. Rede direta, proxy escolhido pelo usuário e recuperação do processo foram implementados independentemente. O instalador Termux só foi inspecionado estaticamente: stub de 1040 bytes e ELFs aarch64/x86_64 nos offsets 1040/2032818. Não foi executado. A adaptação WARP opcional usa wgcf/wireproxy próprios e recuperação baseada no evento estruturado `provider.free-limit`; o instalador original não é executado.

## Serviço e execução

`LocalEngineClient` é uma dependência com proprietário privado, mutex e um único processo de engine. O serviço foreground não cria outro processo Android/ART. `serve --stdio` conserva o pipe stdin como lease: EOF encerra o motor. A senha aleatória de 256 bits não vai em argv, é retirada do ambiente das ferramentas pelo código oficial e não aparece nos logs. Readiness tem prazo de 60 s, valida URL loopback, exige 401 sem credencial, 200 autenticado e versão 2.4.4. O PID vem do /api/info. stdout/stderr são drenados sem persistir conteúdo. Stop fecha o lease, envia SIGTERM e tem fallback SIGKILL. Há backoff de 3 s para falha de startup; não há ciclo de reinício infinito nem reenvio de comandos.

Os executáveis são `.so` PIE dentro de `jniLibs/arm64-v8a`, extraídos pelo instalador Android para nativeLibraryDir. Não se executa código extraído para filesDir nem se reduz targetSdk para contornar W^X. O APK assinado é a unidade atômica de atualização; hashes SHA-256 internos são conferidos antes do lançamento. Os symlinks privados git/rg apontam para arquivos instalados pelo Package Manager. O target continua 37 e minSdk 33. O usuário pode parar o serviço pela notificação. START_NOT_STICKY evita ressuscitar trabalho sem uma nova abertura. Force-stop do Android exige nova abertura.

A UI conecta automaticamente ao endpoint local na primeira abertura. Porta e senha antigas não são restauradas como lease válido. Servidores remotos continuam opcionais. A retomada verifica se o endpoint local mudou. Há um segundo atalho “Ferramentas locais” no mesmo APK e uma ação na notificação, preservando o layout original de conversas.

## Ambiente de ferramentas

C/NDK implementa PTY real com sessão, controlling terminal, stdin/out/err, janela TIOCSWINSZ, sinais e waitpid. O adaptador Bun implementa o contrato Pty do motor. A mesma API oficial /api/pty atende o terminal Compose. A entrada é limitada a 1 MiB; leitura por tick e buffer de exibição são limitados. Ctrl-C usa o PTY. Fechar a tela remove seu PTY. Persistência através de restart do engine fica desabilitada explicitamente (`persistentPty: false`).

O visualizador atual é um terminal de comandos com saída textual, não um emulador VT completo: vim/top e aplicações de tela cheia ainda não são suportados. Essa limitação é exibida na tela.

Shell: /system/bin/sh e utilitários Bionic do Android. Git 2.52.0 foi compilado do fonte para Bionic, sem pthread cancellation, gettext, Perl/Python, CURL e OpenSSL. init/status local estão testados; transporte Git HTTPS/SSH não está incluído neste build. ripgrep 15.1.0 foi compilado em Rust para aarch64-linux-android, sem PCRE2. HOME/PATH/XDG/TMPDIR/GIT_* são explícitos. Não há pacotes Termux relocados.

Python, Node, compiladores, toolchains e instalador de componentes opcionais ainda não foram implementados no app. Não há download/execução de pacotes não verificados.

## Arquivos, rede e ADB

Workspaces ficam em noBackupFilesDir/standalone/projects. O projeto padrão é `default`; importações SAF recebem UUID próprio, sem sobrescrever. O importador rejeita nomes perigosos, ciclos, escape de raiz, profundidade >=32, >10000 entradas e >256 MiB. A validação canônica rejeita traversal/symlinks que saem da raiz nos caminhos gerenciados pelo app. A UI oficial permite selecionar o diretório importado. Não há isolamento de UID por chat: engine e ferramentas compartilham o UID do app, podendo acessar outras raízes do próprio app. A verificação em Kotlin não é sandbox de subprocessos; contenção por chat/consentimento externo completos permanecem pendentes. Configuração executável de projeto fica desabilitada por padrão.

Proxy HTTP(S) com porta explícita é opcional e fica em SharedKey.keychain. URL em branco seleciona conexão direta. Loopback usa NO_PROXY e os clientes internos explicitamente Proxy.NO_PROXY. O app também oferece WARP local opcional por wgcf/wireproxy em loopback, sem VpnService do sistema e sem tunelar outros apps. Com a recuperação automática ligada, o observador local lê somente `session.execution.failed` com tipo estruturado `provider.free-limit`, troca para outro endpoint/rota /64 verificada, aguarda `retryAfterMs` e revalida a sessão para enviar `Continue.` uma única vez; não trata HTTP 429 genérico, rate-limit, contexto ou modelo. O usuário pode desativar WARP ou a opção. Alterar proxy reinicia o processo e pode interromper tarefas, com texto explícito antes do botão. Políticas de retry/autenticação/quota dos provedores permanecem oficiais; não foram relaxadas.

ADB Wi-Fi é separado do executor do agente. O usuário ativa Depuração sem fio no Android, fornece a porta de pairing/código e depois a porta TLS de conexão. A implementação usa libadb (opção Apache-2.0), uma ponte JNI própria para o SPAKE2 de AOSP BoringSSL (fonte oficial Android 13), Conscrypt e Bouncy Castle. Não usa APIs ocultas ou root. A chave privada persistida é cifrada pelo Android Keystore através do keychain da UI. O certificado do peer é capturado durante pairing autenticado por SPAKE2 e fixado para reconexões; troca de certificado exige novo pairing. A descoberta NSD filtra endereços pertencentes ao próprio aparelho. Comandos ADB só partem de um botão de autorização explícita, nunca do agente. Os ports SPAKE2 investigados foram descartados: o Java falhou no teste entre dois participantes e tinha logs de material criptográfico; o C usava rand(). A ponte entregue delega ao algoritmo oficial, sem modificá-lo. O teste nativo compara as chaves dos dois participantes e confirma silêncio de stdout; BoringSSL usa RAND_bytes. Isso não é uma alegação de auditoria completa do aplicativo. Pairing, mudança de porta, revogação e compatibilidade da pinagem com adbd real exigem hardware e ainda não passaram.

## Memória e estabilidade

Um motor compartilhado por todos os chats; nenhuma VM/rootfs; sem wake lock; sem varredura nativa de arquivos, fff, Iroh ou MCP instalado por padrão. stdout/stderr não são acumulados. Saída visível do terminal limita 64 KiB/500 linhas, em LazyColumn. O painel consulta PSS via ActivityManager e RSS/threads em /proc para UI e engine, somente a pedido. PID/permissões de /proc podem restringir medições conforme a versão Android. Não há benchmark comparativo com o aparelho do usuário. Não há percentuais de economia calculados por tamanho do APK.

Faltam contenção robusta por chat, emulador VT completo, Git de rede, gerenciador de componentes, migração de chats com rollback, validação ARM64 em Android completo, ensaios reais de ADB/proxy/provedor e benchmark no Moto G34. São requisitos abertos, não funções simuladas.

Na versão 0.2, persistenceID do motor gerenciado em loopback é estável entre portas e senhas. A regressão é coberta por teste; servidores remotos conservam a regra original. Caches legados da versão 0.1 e o ciclo completo de retomada/kill ainda exigem validação no aparelho. O banco privado do motor permanece no mesmo caminho.

## Configurações locais 0.2

A área própria está ligada à raiz das configurações oficiais por uma CompositionLocal opcional, sem dependência ascendente. Armazenamento especial/SAF, DocumentsProvider, editor com backup e conflito, seleção de projeto, AGENTS/global JSON, exportação oficial de conversas e executores manuais ADB/root estão descritos em CONFIGURACOES_LOCAIS.md. O AGENTS de cada localização usa a descoberta oficial, independente de permitir configuração/plugins do projeto. O app acrescenta instruções geradas para distinguir acesso negado de ausência de arquivos.
