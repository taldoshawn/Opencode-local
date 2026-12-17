# Medidas privadas da reconstrução

## Motor em Linux x86_64

O teste de controle iniciou o servidor 2.5.1 isolado, registrou o MCP de teste, carregou um agente de exemplo e consultou o catálogo. Com o JIT do JavaScriptCore habilitado o PSS do processo foi 268814 KiB. Desabilitando o JIT, foi 196023 KiB. Diferença observada de 72791 KiB, cerca de 27%. Uma segunda comparação registrou 253452 e 185247 KiB. Esses valores não incluem a interface Android nem permitem inferir uso em ARM64. A troca pode aumentar a latência.

## Perfil de baixo consumo do motor (Linux x86_64)

No aplicativo, a opção de baixo consumo vem ativada por padrão (`low-memory=true`). Quando ativa, ela inicia o motor local com `BUN_JSC_forceRAMSize=134217728` bytes (128 MiB) e mantém o JIT do Bun ligado para a FFI do terminal. A variável substitui o tamanho de RAM reportado ao JavaScriptCore; a sonda abaixo mediu menor crescimento do heap, mas não foi demonstrado que seja um limite rígido do heap vivo nem que evite falta de memória em conversas longas. Desativar a opção remove a variável e preserva o comportamento anterior do motor.

A sondagem determinística em `standalone/tests/engine-memory.py`, executada em GitHub Actions pelo workflow `.github/workflows/engine-memory.yml` (Linux x86_64), iniciou o motor 2.5.1 com `--smol` e um provedor local por loopback, executou 13 chamadas `code_intel` em arquivos sintéticos TypeScript, Java, Kotlin, Python e Rust e aguardou a resposta final. Cada configuração foi repetida três vezes; todas as execuções concluíram as 13 ferramentas e receberam a resposta final. Valores em KiB de PSS do processo do motor:

| Configuração | PSS inicial (média) | Pico (média) | PSS após a resposta (média) | Tempo total (média) |
| --- | ---: | ---: | ---: | ---: |
| Sem a variável | 143449 | 533641 | 486695 | 40,00 s |
| `BUN_JSC_forceRAMSize=134217728` | 140665 | 400537 | 386995 | 42,21 s |

Na média das três repetições, o pico de PSS caiu 129,99 MiB (24,9%) e o PSS após a resposta caiu 97,36 MiB (20,5%). Todas as execuções da variante de 128 MiB ficaram abaixo de todas as execuções sem a variável tanto no pico quanto no PSS após a resposta. O tempo total aumentou 2,21 s (5,5%) nesta fixture. O PSS inicial teve variação pequena.

A fixture usa Linux x86_64, arquivos sintéticos e o compilador TypeScript do `code_intel`; não mede a interface Android, ARM64/Bionic nem o pico de uma conversa real. A sondagem não cobre conversas longas, saída grande de ferramentas, terminal, falta de memória ou fallback automático, e aplicar ou remover a variável exige reiniciar o motor. O tempo inclui a inicialização do motor e a consulta à API.

Caches de mídia do aplicativo também liberam memória: os pôsteres de vídeo/áudio (`MediaPosterClient`, até 48 itens, quadro de 360×360 ARGB_8888) e os mapas de localização (`SharedLocationSnapshots`, orçamento de 8 MiB) descartam suas entradas quando `MemoryWarningCenter` recebe `onTrimMemory` a partir de `TRIM_MEMORY_RUNNING_LOW` — condição que também inclui `TRIM_MEMORY_UI_HIDDEN`, limpando os caches ao ocultar a interface — ou `onLowMemory`. Pôsteres podem ser relidos do cache em disco e mapas rerenderizados ao voltar ao app.

## Streaming de subagentes em segundo plano (interface)

O `EventBatcher` retém os deltas transitórios de streaming (`session.text.delta`, `session.reasoning.delta`, `session.tool.input.delta`) de sessões sem foco: a sessão aberta e os subagentes empilhados na janela. Eventos de início, fim e ciclo de ferramenta sem delta (`TextStarted`, `ReasoningStarted`, `TextEnded`, `ReasoningEnded`, `ToolInputStarted`, `StepEnded` etc.) continuam passando, para que o passo da atividade ao vivo possa acompanhar uma execução em segundo plano. Para sessões sem foco, o texto e o raciocínio mantêm um acumulador limitado por parte (prefixo em UTF-8 até 128 KiB; até 32 partes fora de foco); sob pressão do buffer, acumuladores sem prefixo confiável (partes cujo início esta conexão não viu) são descartados. Ao ganhar foco, o próximo delta leva o texto acumulado (`accumulatedText`) quando o prefixo está completo; se foi descartado, o `TextEnded` autoritativo continua sendo entregue. O `AgentActivityLedger` continua vendo todos os eventos por meio de `EventBatcherHooks.record`, antes do filtro. No Home, `JobUpdated` também deixou de recriar todos os snapshots quando apenas um muda.

Há duas ressalvas conhecidas: `ToolInputDelta` não tem prefixo acumulado pelo batcher, então abrir uma sessão no meio da entrada de uma ferramenta pode mostrar o sufixo e o nome genérico até `ToolInputEnded`/`ToolCalled` trazerem o valor autoritativo; e a atividade ao vivo experimental continua recebendo os eventos de início, mas não os deltas, de uma sessão em segundo plano.

Isso reduz o trabalho do store/Compose e a memória de acumuladores quando há um subagente ativo fora da tela, sem desligar subagentes. Não há medição em aparelho Android do ganho de latência ou PSS com essa mudança; a validação é feita por testes unitários no CI, e não comprova paridade com Claude Code nem um teto de RAM.

## Emulador Android 13 x86_64

Ambiente sem KVM, 2 GiB, build debug instrumentado. Leitura com run-as do próprio aplicativo e /proc por PID em smaps_rollup. Uma amostra durante a segunda inicialização mediu 124681 KiB no app e 141350 KiB no motor. A maior soma observada na sequência de inicialização do teste de agente personalizado foi de 127570 + 164763 KiB, ou 285,48 MiB. Esse teste inicialmente expirou no endpoint de plugins. Após corrigir a espera, o agente real carregou com instruções longas e literais preservados.

Não há linha de base Android comparável da versão 0.6 neste ambiente. Essa medição não é o pico de uma conversa real. Não havia WebView nem outros processos auxiliares do produto nessa amostra. Falta medir em ARM64 com o mesmo histórico em repouso, streaming, rolagem, vinte cartões e ferramentas. Medir processos isolados, GPU atribuível e filhos uma vez cada. Não somar RSS como se fosse PSS. A meta agregada de 300 MB segue sem comprovação.

## Comandos

Os três processos locais de teste em paralelo completaram em 32,023 s no host com os códigos de saída 1, 2 e 3. Um processo de espera longa foi cancelado separadamente. No Android, um comando do shell normal terminou após 33 s com saída e código 7 esperados. O teste de acordo de chaves SPAKE2 no Android passou. Falta uma sessão de ADB Wi-Fi com concessão real de UID 0 para testar a duração nessa rota.

## Monitor em primeiro plano

O monitor opcional coleta uma leitura a cada 10 segundos enquanto o aplicativo está visível. Mantém as 60 últimas amostras na memória do processo e pausa em segundo plano. O pico considera somente leituras com PSS do motor e de todos os processos observados. Processos invisíveis ao Android por restrições de acesso ainda podem ficar fora da soma. O monitor não inicializa o motor nem impõe limites de memória.


Na 0.7.2 debug instrumentada em Android 13 x86_64, após selecionar os 11 modelos sem enviar prompts, três leituras completas de app e motor registraram 291815, 292659 e 291523 KiB de PSS agregado. O maior valor foi 285,80 MiB. Na maior amostra, UI teve 126754 KiB e motor 165905 KiB. Não havia conversa em streaming nem navegador ativo. Inclui instrumentação e não estabelece um teto de consumo em conversas, compilação ou ARM64. Não existe baseline comparável da 0.6 para calcular redução percentual.

O cancelamento do shell normal usa uma sessão separada quando setsid está disponível. Um teste no Android verificou o encerramento de um sleep filho pelo cancelamento da central. Um comando de 33 s continuou funcionando. Comandos concluídos normalmente não têm seus processos de fundo redirecionados encerrados por esse mecanismo. As rotas su/ADB mantêm suas regras próprias.
