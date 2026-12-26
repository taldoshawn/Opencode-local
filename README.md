# OpenCode Local

**Programe no Android com um terminal e um agente de IA.** Abra uma pasta, escolha o modelo e acompanhe as alterações no chat.

## Próxima versão · Android 10+ ARM64

O fluxo [beta3](.github/workflows/beta3.yml) gera por padrão um APK Android10plus para o pacote shared.v200b3. Quem já usa compat10.v200b3 precisa do artefato Android10compat (execução manual com legacy ativado) para atualizar sem trocar os dados de aplicativo. Confira o identificador antes de instalar. Não desinstale para migrar sem backup. A validação em Android 10–17 está pendente. O motor local exige ARM64.

No seletor de agentes, escolha orquestrador para coordenar análises com especialistas de leitura. O agente principal implementa e testa. A delegação depende do suporte do modelo às ferramentas. Se o nome já estiver ocupado, o agente integrado recebe sufixo numérico.

As instruções adicionais editáveis do Orquestrador são compartilhadas automaticamente com seus especialistas integrados, além do prompt próprio de cada função e dos arquivos AGENTS.md global e do projeto ativo. O prompt-base de coordenação não é replicado: especialistas continuam somente leitura, com suas permissões e cotas originais. Agentes personalizados têm suas próprias instruções e não são incluídos automaticamente na delegação do Orquestrador.

Em **Shizuku e root**, autorize apenas o método que deseja usar. O ADB fica nas opções avançadas.

## Versão anterior · OpenCode Local 2.0 beta 2

### Qual arquivo baixar?

Confira a versão em **Configurações → Sobre o telefone → Versão do Android**. Escolha apenas um APK para seu celular ARM64.

| Versão do Android | Download sem login |
| --- | --- |
| **Android 10, 11 ou 12** | [Baixar APK de compatibilidade](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Android-10-11-12-ARM64.apk) |
| **Android 13 ou superior** | [Baixar APK para Android 13+](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Android-13-ou-superior-ARM64.apk) |
| Para guardar ou compartilhar as duas edições | [Baixar o ZIP com os dois APKs e instruções](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Ambas-as-versoes-ARM64.zip) |

No Android 13, prefira o APK **13 ou superior**. Se baixar o ZIP, extraia antes de instalar. O nome exibido no aparelho é **OpenCode Local** nas duas edições.

Os APKs têm a mesma assinatura da compilação original da beta 2. Quem já instalou essa beta não precisa reinstalar. As edições têm dados separados. Preserve os chats e projetos antes de remover uma instalação antiga.

[Guia da beta 2](docs/releases/2.0.0-beta.2.md) · [Recursos da série 2.0](docs/BETA-2.md) · [Conferir SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/SHA256SUMS.txt)

- O aviso de root abre a página ADB e root. O app verifica o UID do acesso local ao voltar para a tela. Autorize somente se quiser permitir que o agente execute comandos de administrador.
- A pesquisa começa ligada. O navegador integrado pode usar o DuckDuckGo sem chave de API.
- O WARP pede aceite para cadastrar um perfil na primeira configuração.

[Compilação e assinatura](https://github.com/taldoshawn/Opencode-local/actions/runs/51413269274) · [17 testes de integração e unidade](https://github.com/taldoshawn/Opencode-local/actions/runs/51413269313)

## Versão estável 1.4.0

| Android do celular | Download para ARM64 |
| --- | --- |
| **10, 11 ou 12** | [**Baixar Android 10+** · Compatibilidade](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk) |
| **13 ou superior** | [**Baixar Android 13+** · Original](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk) |

As duas edições são da versão **1.4.0** (código interno 104), para sistemas ARM64. Confira a versão em **Configurações → Sobre o telefone → Versão do Android**.

**Atualização nesta versão** · A 1.4.0 usa uma chave de assinatura nova, gerada exclusivamente para esta versão. Por isso nenhum dos APKs 1.4.0 atualiza por cima dos APKs 1.3.0, incluindo o Android 13+. Exporte seus projetos, desinstale a versão antiga e instale a 1.4.0. A desinstalação apaga os dados privados do aplicativo antigo.

[Todos os arquivos e versões](https://github.com/taldoshawn/Opencode-local/releases) · [Guia de compatibilidade](docs/ANDROID-10.md) · [English](README.en.md)

## Instalação

1. Confira se o celular usa Android 10 ou superior e sistema ARM64. Baixe o **.apk** da linha correspondente acima.
2. Abra o APK pelo gerenciador de arquivos. Se o Android pedir, autorize a instalação por esse aplicativo. Você pode revogar a permissão depois.
3. Abra **Projetos → Novo projeto** e escolha uma pasta de teste. Configure o provedor e o modelo. Comece com **Plan** para planejar, **Build** para editar ou **Jailbreak** para usar o agente integrado com as instruções anexadas.
4. Na primeira abertura, o aplicativo explica o acesso a todos os arquivos e oferece o botão para abrir as configurações do Android. Em Android 11+, conceda somente se quiser ler e editar arquivos fora da pasta privada. O Android 10 usa a pasta privada e a importação pelo seletor de documentos.

**Atualização** · A edição 13+ usa `ai.opencode.standalone.shared`. A edição 10+ usa `ai.opencode.standalone.compat10`. Elas aparecem separadamente no celular e não compartilham dados automaticamente. Faça backup dos projetos antes de trocar de edição. Para atualizar por cima, a assinatura precisa ser compatível.

**Privacidade** · O aplicativo permite acessar caminhos fora da pasta da conversa dentro das permissões concedidas. Revise comandos e arquivos antes de aprovar ações. O motor funciona no aparelho, mas o provedor pode receber código e mensagens e cobrar pelas consultas. O APK não inclui créditos de IA.

## O que você pode fazer

| Recurso | Como usar |
| --- | --- |
| Projetos | Guarde instruções, memória e rotinas por projeto. |
| Editor | Recupere rascunhos de até seis abas por conversa. Use Salvar para gravar no arquivo. |
| Busca | Coloque expressões entre aspas duplas para procurar uma frase. |
| Chat | Acompanhe a resposta enquanto o provedor envia o texto. |
| Jailbreak | Agente integrado, ao lado de Build, Plan e Codex, que recebe automaticamente o prompt anexado desta versão. Não precisa de arquivo manual em `.config/opencode`. |
| Acesso a arquivos | Aviso na abertura com os riscos e atalho para Configurações do Android. Em Android 10, importe pelo seletor de documentos. |
| Root e ADB | Aviso de root detectado com botão para abrir o gerenciador, além de **Configurações locais → Motor e rede → Abrir configurações do gerenciador de root**. Rotas autorizadas de ADB e root executam comandos sem o antigo limite de diagnóstico. |
| Codex experimental | Em **Configurações → Motor e rede**, use **Testar Codex neste aparelho**. Se falhar, continue com Build. |

<details>
<summary>Ver a interface das edições anteriores (Lab 0.9.8 e 0.9.7)</summary>

<img src="docs/media/chat-098.png" width="280" alt="Chat na versão Lab 0.9.8"> <img src="docs/media/chat-097.png" width="280" alt="Chat na versão Lab 0.9.7">

</details>

## Downloads e verificação

| Arquivo da [versão 1.4.0](https://github.com/taldoshawn/Opencode-local/releases/tag/v1.4.0) | Uso |
| --- | --- |
| [APK Android 10+](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk) · [SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk.sha256) | Edição de compatibilidade, API 29 |
| [APK Android 13+](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk) · [SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk.sha256) | Edição original, API 33 |
| [SHA256SUMS](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/SHA256SUMS) | Conferir os dois APKs com `sha256sum -c SHA256SUMS` |
| [Certificado 1.4.0](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-certificado.txt) | SHA-256 e certificado público da chave nova |
| [Notas, guia e pendências](https://github.com/taldoshawn/Opencode-local/releases/tag/v1.4.0) | Documentação anexada à versão |
| [Fontes com runtime ARM64](https://github.com/taldoshawn/Opencode-local/releases/download/v1.3.0-pastas/OpenCode-1.3.0-Pastas-source.zip) | Pacote original 13+ com as oito bibliotecas usadas na compilação |

O ZIP automático do GitHub contém o código do Git. Para repor os componentes nativos em um clone, siga o [guia de compilação](docs/BUILD.md).

## Documentação

- [Uso, configuração e testes](GUIA.md) · [Configurações locais e root](docs/CONFIGURACOES_LOCAIS.md) · [Limitações conhecidas](PENDENCIAS.md)
- [Histórico](CHANGELOG.md) · [Próximas etapas](ROADMAP.md) · [Arquitetura](ARCHITECTURE.md)
- [Publicar](docs/RELEASING.md) · [Contribuir](CONTRIBUTING.md) · [Comunicar um problema](https://github.com/taldoshawn/Opencode-local/issues/new/choose) · [Segurança](SECURITY.md)

Projeto independente baseado no [OpenCode](https://github.com/anomalyco/opencode). Consulte a [licença MIT](LICENSE) e os [avisos dos componentes distribuídos](app/src/main/assets/licenses/STANDALONE-NOTICE.txt).
