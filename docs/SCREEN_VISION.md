# Visão de tela

A implementação usa o motor OpenCode existente. O botão de olho da conversa abre a configuração para aquela sessão. Também há acesso em Configurações locais → Arquivos → Visão de tela. A sessão autorizada fica no processo do aplicativo, e a janela flutuante envia mensagens para o mesmo identificador usando OpenCodeClient.

## Leitura e consentimento

O usuário escolhe uma conversa e um modo. A acessibilidade exige ativação nas configurações do Android. A captura exige o diálogo MediaProjection e um serviço em primeiro plano. O diálogo do Android permite escolher um aplicativo nas versões que oferecem essa opção. Cada nova projeção exige novo consentimento. A parada elimina a imagem, o histórico temporário e as autorizações da sessão. A captura não é retomada automaticamente após encerramento do processo.

O modo automático usa a hierarquia de acessibilidade e aplica OCR quando há pouco texto acessível. Os demais modos permitem captura única, acompanhamento contínuo, recorte, somente texto e análise detalhada. O modo somente texto bloqueia o envio de imagens. OCR usa o modelo latino incluído do ML Kit e estima a indentação a partir da posição das linhas. Textos em outros alfabetos precisam de outro modelo OCR.

Os campos editáveis, de senha e marcados como sensíveis são excluídos da árvore. Quando a árvore informa campos sensíveis, a captura não é publicada para o agente. A identificação de conteúdo sensível depende do que o aplicativo observado expõe ao Android. Telas protegidas e aplicativos que omitem dados podem produzir leituras incompletas. O resultado sempre informa essa incerteza. As imagens exigem autorização de envio independente e suporte de imagem confirmado no catálogo do modelo.

## Integração com o harness

As ferramentas MCP `screen_read`, `screen_image` e `screen_highlight` usam a ponte local autenticada existente. O adaptador do motor substitui `session_id` pelo identificador real da invocação, inclusive na rota de MCP Apps. Assim o modelo não pode apontar a ferramenta para outra sessão autorizada. As permissões de ferramenta do motor continuam sendo aplicadas.

A leitura inclui revisão, idade, aplicativo, posições, relações de parentesco, diferenças da árvore, OCR e linhas que podem indicar erros ou progresso. Essas linhas são classificadas por padrões de texto, sem diagnóstico garantido. O conteúdo observado é marcado como dado externo não confiável. O destaque exige o identificador e a revisão de um elemento recente. A interpretação multimodal acontece no modelo selecionado quando ele solicita a imagem autorizada.

## Recursos e janela

O ImageReader descarta quadros antigos. O processamento começa em até dois quadros por segundo e reduz para um a cada três segundos após quadros idênticos. A comparação é feita sobre os pixels, antes do OCR. Imagens repetidas não são reenviadas ao modelo. A resolução é limitada a 1600 pixels no maior eixo e a 2400 pixels no modo detalhado. O recorte é expresso em coordenadas normalizadas.

A janela oferece 180 × 100 dp, 280 × 240 dp, até 70% da largura e altura, e bolha de 56 dp. O controle inferior permite redimensionar. Posição, tamanho e modo são lembrados localmente. A transparência é ajustável. O histórico opcional conserva até quatro leituras com miniaturas na memória. A camada de captura não grava imagens em disco. Quando o usuário autoriza enviar imagens ao modelo e a ferramenta as entrega, elas passam a integrar os resultados persistentes da conversa no OpenCode e ficam sujeitas à retenção do provedor. O apagamento da memória de captura não apaga esse histórico de conversa. Sobreposições podem ocultar trechos na captura da tela inteira. A captura de um aplicativo específico pode reduzir esse efeito.

## Validação e limites

Passaram cinco testes Kotlin cobrindo autorização por sessão, revogação, diferenças da hierarquia, comparação de pixels idênticos e alterados, filtro de região, autorização independente de imagem e validade do destaque. Passaram 18 testes Bun, incluindo a substituição de argumentos de sessão e as regressões existentes do harness. O motor Android ARM64 foi recompilado com essa vinculação de sessão.

O ambiente não tem aparelho conectado. O emulador HarnessBridge recusou a inicialização por espaço disponível, inclusive após reduzir a partição solicitada e liberar caches de compilação. Permanecem pendentes leitura real de aplicativos, reconhecimento OCR no dispositivo, tela protegida, recorte com rotação, teclado e toque na janela, respostas por streaming na janela flutuante, inferência com imagens reais, revogação pelo sistema e medições agregadas de memória, CPU e bateria. A compilação e os testes internos não comprovam esses resultados.

A alternância de tamanho da janela e o recorte usam APIs reais, mas dependem de validação em aparelho. O histórico opcional guarda miniaturas e leituras durante a autorização, sem persistência em disco. A notificação de leitura depende da permissão de notificações. A projeção também possui o indicador e os controles do Android.
