# Motor local da versão 1.3.0

A pasta de bibliotecas do app inclui o executável ARM64 completo. Para compilar o APK com esse motor pronto, basta usar `standalone/scripts/build-local.sh` na raiz do projeto com o Gradle já instalado.

## Origem

O arquivo `base-2.5.1.zip` contém o JavaScript distribuído, dois workers e os recursos embutidos no motor da versão 0.9.8 fornecida com o projeto. O SHA-256 do executável de origem é `844e5646bd43b0d4f1a858fe91b85e13fdf8768034b44bc8604a31a4e4cdc5c7`. A base distribuída já incorpora dependências e adaptações anteriores. O código TypeScript original de todas as dependências externas não está incluído.

O script `relink.py` confere o SHA-256 desse ZIP, exige que os pontos de integração ocorram na quantidade prevista e conecta os adaptadores de escopo de chat, projetos, busca, WARP e controle de ferramentas. O script também integra a opção de esforço no catálogo OpenRouter. O Bun recompila o JavaScript com os recursos e o executável Bionic. Seis bibliotecas auxiliares ARM64 vieram da versão anterior. O oitavo componente é o [Codex](../../docs/CODEX-130.md). O manifesto em `app/src/main/assets/standalone/runtime-arm64-v8a.properties` registra os oito hashes.

## Reconstrução opcional do motor

Em Linux x86-64, extraia o arquivo `package/bin/bun` de cada pacote npm abaixo e salve os dois executáveis com os nomes indicados na mesma pasta. Marque os arquivos como executáveis. O script valida ambos antes de usá-los.

| Pacote npm | Nome local |
| --- | --- |
| @oven/bun-linux-x64@1.4.4 | bun-x64 |
| @oven/bun-linux-aarch64-android@1.4.4 | bun-arm |

Na raiz do projeto, execute o comando com o caminho da pasta dos executáveis.

```bash
bash standalone/local-engine/rebuild.sh /caminho/dos/binarios
```

O script substitui o motor local e atualiza o manifesto. Para conferir uma segunda compilação sem substituir o motor incluído, defina `OC_ENGINE_OUTPUT` como o caminho absoluto de um arquivo de saída em uma pasta separada. Compare os dois com `sha256sum`.

Para testar o motor em Linux, use uma pasta temporária com os binários em `downloads110/`. Execute `python3 /caminho/do/projeto/standalone/local-engine/relink.py` nessa pasta. Copie `build.ts` deste diretório para `engine110/`, entre em `engine110/` e rode o exemplo abaixo.

```bash
../downloads110/bun-x64 build.ts --host
mkdir -p host
ln -sf ../oc-host host/libopencode.so
gcc -shared -fPIC -O2 "$PROJECT/standalone/native/pty.c" -o host/libocpty.so -lutil
python3 "$PROJECT/standalone/tests/host-tools.py" --native-dir "$PWD/host" project_managed
```

Defina `PROJECT` com o caminho absoluto da raiz do projeto. O teste usa um servidor de modelo simulado na interface de loopback.

## Orquestrador no Android

Os [agentes do OpenCode](https://opencode.ai/docs/agents/) incluem Build e Plan como principais e General e Explore como auxiliares. O motor oferece a ferramenta `subagent`, sessões filhas em segundo plano, notificações de resultado, políticas de permissão e seleção de modelos. O catálogo de [extensões](https://opencode.ai/docs/ecosystem/) lista perfis e fluxos adicionais como oh-my-opencode e @openspoon/subtask2. O app fornece seu próprio perfil Orquestrador e usa as sessões nativas sem instalar essas extensões.

O modelo principal decide se delega. O perfil permite delegar apenas aos especialistas integrados disponíveis. Se já houver um perfil personalizado com o mesmo nome de um especialista, ele fica fora da lista de delegação do Orquestrador. Os auxiliares têm até seis passos e ferramentas de leitura. O principal dispõe de até 28 passos por execução e fica responsável por editar, executar testes e confrontar os resultados. Os limites de passos reduzem chamadas repetidas. Não representam uma cota monetária, nem garantem que um modelo conclua a tarefa.

Em Agentes, especifique o modelo por especialista no formato `provedor/modelo` com variante opcional `#variante`. Um campo vazio herda a escolha da sessão. A configuração local fica em `home/.config/opencode/android-models.json`. Antes de especificar outro provedor, confirme que ele pode receber dados do projeto e que os custos são aceitáveis.

### Instruções personalizadas

Em **Agentes → Prompts de sistema integrados**, abra o Orquestrador ou um especialista. O prompt padrão fica visível e separado do complemento editável. Cada complemento é gravado como Markdown em `home/.config/opencode/android-system-prompts/<agente>.md`, até 32 KiB; limpar o complemento e salvar remove as instruções adicionais daquele agente (os especialistas ainda seguem as instruções compartilhadas pelo Orquestrador). O nome lógico do Orquestrador permanece estável mesmo que o nome no motor receba um sufixo. As permissões e cotas não mudam com esses textos. Cada especialista integrado recebe seu próprio prompt-base, o complemento do Orquestrador e seu complemento específico; a função padrão de coordenação não é duplicada. O complemento compartilhado não altera as permissões. Perfis personalizados não entram automaticamente na lista de delegação.

Na mesma tela, abra o `AGENTS.md` global ou o do projeto atual. Os dois arquivos ficam separados dos complementos por agente. Os textos são disponibilizados ao modelo nas próximas requisições; não inclua credenciais. Atualizações compatíveis do APK preservam esses arquivos privados, mas desinstalar o app ou limpar seus dados os remove. O ZIP de conversas não é backup desses arquivos.

### Compilação e validação

No Linux x86-64, depois de restaurar as oito bibliotecas originais e antes de montar o APK, execute `bash standalone/local-engine/stage-mobile.sh`. O script verifica os executáveis Bun pelos hashes fixados, reconstrói o motor ARM64 e atualiza o manifesto do diretório de compilação. Use um checkout descartável para essa etapa. O manifesto original versionado identifica as bibliotecas do ZIP de restauração. A compilação do motor é necessária para aplicar as cotas de admissão.

A ferramenta de delegação verifica o perfil de memória imediatamente antes de criar uma sessão. O limite de trabalhos ativos é zero em situação crítica, um em economia e dois nos demais perfis. A redução de cota impede novos trabalhos, preservando os filhos já ativos. As admissões são serializadas. As execuções dos filhos podem se sobrepor. O limite se aplica ao caminho da ferramenta `subagent`, sem interferir na criação manual de conversas.

Execute `bash standalone/local-engine/stage-mobile.sh --host-test` para compilar o motor Linux e usar a configuração produzida pelas classes Kotlin do app. O teste usa respostas determinísticas em loopback. Verifica conflitos de nomes, cotas, dois modelos com leituras reais, herança dos complementos e dos AGENTS.md global e do projeto em cada requisição filha, entrega dos relatórios ao pai, cancelamento de um filho ativo e rejeição de um comando proibido pela política do pai. A interface Android, o consumo em aparelho físico e a estratégia de um provedor comercial exigem testes separados.
