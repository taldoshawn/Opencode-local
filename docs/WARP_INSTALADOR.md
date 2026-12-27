# WARP do instalar-termux — versão 0.4

## O que foi aproveitado

O anexo `instalar-termux` tem SHA-256 `6fdd58aa1a868f8ff574d1ac5d6b081582d25625715dbe913002b7f3961978e2`. Foi preservado e decodificado estaticamente: o ELF ARM64 guarda 92.620 bytes de shell com XOR 0x5a. O shell decodificado tem SHA-256 `94df65906910fbcb2f9aad93ca9310fe60dddcfadb7c669da4da5f86014a2cfe`. Não foi executado. O `opencode-infinite.sh` reenviado tem SHA-256 `891378b476fb70ebbb37b168feb02f94d5d7bb685210fc5d237a0984978b672d`, idêntico ao original.

O instalador cria um `warp-cli` próprio, substituindo o cliente oficial Linux por **wgcf 2.3.1 + wireproxy 1.1.3**, com switchboard Node, endpoints alternados e histórico de redes /64. Essa adaptação foi a base desta versão. A explicação anterior baseada apenas em `warp-cli`/`warp-svc` estava incompleta: o instalador já tinha seu substituto em espaço de usuário.

O APK contém os dois utilitários recompilados para Android/Bionic API 33, ARM64, com segmentos LOAD alinhados a 16 KiB. O proxy estável e a supervisão foram portados para Kotlin, evitando o processo Node do switchboard, Bash, Debian e PRoot. O motor oficial OpenCode 2.4.4 continua compilado nativamente para Android. Não é execução literal do instalador inteiro, nem instalação de seu ambiente Linux. Os agentes/prompts embutidos no instalador, senhas padrão e configurações privadas não foram aplicados ao usuário.

## Configuração atual

Use a seção **WARP** das configurações locais para conectar ou importar um perfil. A importação aceita dados WireGuard e rejeita comandos e listeners adicionais. A conexão valida a rota por HTTPS em `www.cloudflare.com/cdn-cgi/trace`.

O WARP atua na saída de rede do motor. A página WARP tem a opção de recuperação automática, ligada por padrão: ao confirmar cota gratuita ou HTTP 429 em um modelo DeepSeek gratuito, o app rotaciona imediatamente para outro IP público ainda não usado, valida a nova rota com uma sessão descartável e envia `Continue.` no chat afetado. As conexões antigas são encerradas para migrar à rota nova, inclusive na troca manual. A recuperação escuta apenas os eventos estruturados `session.step.started`, `session.retry.scheduled` e `session.execution.failed` do motor 2.5.1; para falha terminal, confirma `outcome=failed` e `time.idle >= event.created` no snapshot da sessão. Há intervalo mínimo de 3 segundos entre rotações, até 15 rotações por tentativa, até 3 novas tentativas com 3 minutos de intervalo e orçamento de 60 rotações por 30 minutos; 3 sondas seguidas com limite encerram a tentativa (reagendada após o intervalo), eventos são deduplicados e uma sonda ou rotação que falhe encerra a tentativa e agenda a próxima. Enquanto a sonda responder limite, o app continua rotacionando e sondando, e só envia `Continue.` quando a sonda responde `pong`. Esgotadas as 3 retentativas sem rota válida, a recuperação é marcada como falha. O evento `session.retry.scheduled` de um modelo gratuito também dispara rotação e sonda, sem enviar `Continue.`; nova falha terminal depois de uma retomada já feita rotaciona de novo. Erros de contexto, compactação, modelo e conteúdo são ignorados; modelos pagos não disparam a recuperação.

## Privacidade, processos e memória

Perfis e conta ficam em `noBackupFilesDir/standalone/warp-wg`, diretório 0700 e arquivos 0600. Não são enviados a este chat nem incluídos no APK/fontes. O UID do próprio aplicativo e ferramentas executadas com ele continuam compartilhando acesso: não há isolamento por chat. Logs de cadastro não são exibidos nem armazenados; a saída do utilitário é descartada. O proxy local exige credencial aleatória do processo; APIs do motor continuam com sua autenticação independente e TLS externo permanece validado.

Os subprocessos são encerrados ao parar o motor. Os utilitários Android também verificam se o processo pai ainda existe, evitando órfãos permanentes após crash. A adaptação Android usa UID/SELinux do aplicativo em vez das regras Landlock de caminhos Linux. Não ganha root e não cria dispositivo TUN do sistema.

GOMAXPROCS é 2 e GOMEMLIMIT é 48 MiB por utilitário, um alvo flexível do runtime Go, não limite rígido de RAM. Um segundo túnel durante a troca aumenta temporariamente o consumo. A variante otimizada continua habilitando R8 e remoção de recursos. Não existe medição que comprove redução dos 450 MB observados no telefone; use a página Memória para separar UI, motor e outros processos do UID.

## Fontes e reconstrução

`standalone/installer-warp/PROVENANCE.json`, `GO-MODULES.json`, patches Android e três trechos de referência registram a origem. O script `standalone/scripts/extract-installer-reference.py` verifica os hashes e extrai dados, sem executar o instalador. `standalone/scripts/build-warp.sh` reconstrói os dois utilitários das revisões fixadas, com Go 1.26.4 e NDK 27.2.12479018. As 44 dependências Go efetivamente ligadas têm avisos/licenças incorporados em `core/src/main/assets/licenses/standalone-warp.txt`. As fontes originais dos dois utilitários acompanham os downloads.

A versão mantém as demais configurações locais de armazenamento, AGENTS.md, arquivos/projetos, exportação de conversas e ADB/root. As lacunas anteriores fora desta integração continuam documentadas; não há afirmação de paridade integral com todos os pacotes, agentes e modos desktop/Tor do ambiente Termux original.

## Validação histórica da versão 0.4

Nove testes novos de JVM passaram: classificação de erros, rejeição de configuração executável/listeners, IPv6 /64 canônico, troca do proxy mantendo conexão existente, recuperação única após eventos repetidos, exclusão de outro provedor, cancelamento por novo turno, orçamento de rotações e ausência de reenvio após resposta incerta. A suíte debug somou 202 testes com zero falhas. A variante optimized passou nos 19 testes locais. O APK final contém 13 ELF ARM64 com LOAD >=16 KiB, sete hashes de runtime conferidos, assinatura idêntica à 0.3 e versionCode 4.

A sonda de APIs Android passou no Android 13 x86_64, UID normal 10128: executou wgcf --help, validou configuração do wireproxy, abriu seu listener sem root, verificou HTTP 407 para cliente não autenticado e abriu/capturou a página WARP do APK otimizado. A fixture preserva os dois DEX e recursos de interface da entrega, substituindo somente a arquitetura dos executáveis e o manifesto de hashes. A captura real acompanha o relatório.

O AndroidJUnitRunner da variante minificada não chegou aos testes porque o R8 removeu fachadas compartilhadas (Trace e LazyKt). A sonda independente de Kotlin/AndroidX evitou esse problema do executor. Os testes JUnit instrumentados anteriores não foram apresentados como aprovados nesta versão.

Não houve cadastro Cloudflare no ambiente de testes, handshake WARP com perfil real, exaustão de cota Zen/DeepSeek, validação física ARM64/Android 17/Magisk ou comprovação de economia de RAM. Esses pontos precisam de teste no aparelho do usuário.
