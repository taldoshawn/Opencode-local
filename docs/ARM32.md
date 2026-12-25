# Um APK ARM, dois modos de execução

O canal permanente inclui bibliotecas para `arm64-v8a` e `armeabi-v7a`. O Android seleciona uma ABI para o processo. Um aparelho com CPU de 64 bits e Android de 32 bits segue a rota de 32 bits.

| Processo | Inicialização | Projetos e comandos |
| --- | --- | --- |
| ARM64 | O cliente inicia o motor local verificado quando não há servidor remoto selecionado | No aparelho com motor local, ou no servidor escolhido |
| ARM32 | Pareamento com um servidor OpenCode ou reconexão ao servidor salvo | No servidor, dentro das permissões dele |
| x86_64 | Exclusivo para compilações de teste | Depende do ambiente configurado para o teste |

## Conexão em 32 bits

1. Em um computador confiável, use uma versão do OpenCode compatível com a API do cliente (`/api/info`, `/api/agent` e sessões). Execute `opencode pair` se disponível.
2. Na primeira abertura, leia o QR ou cole o link de pareamento. Também é possível adicionar manualmente o endereço, usuário e senha do servidor. Prefira HTTPS ou uma rede privada protegida. Não exponha um servidor sem autenticação à internet.
3. Selecione o projeto no computador, confira o agente e o modelo e abra uma sessão. O servidor controla as ferramentas disponíveis, o custo do provedor e as autorizações. Configure agentes personalizados, inclusive o Orquestrador, nesse servidor.
4. A próxima abertura restaura o servidor salvo. O aplicativo não transfere automaticamente arquivos privados de uma instalação local para o computador.

Sem servidor acessível, não há execução de tarefas no ARM32. A rota remota dispensa o serviço persistente do motor, o terminal nativo local, WARP integrado, o pacote Linux, o gerenciador de agentes do aparelho e as solicitações iniciais de root e de acesso a todos os arquivos. A câmera é opcional para ler QR.

## Por que o motor exige ARM64

- [Bun 1.4.4 no npm](https://registry.npmjs.org/bun/1.4.4) declara somente Android AArch64 e x64 nas dependências opcionais. O [build local](../standalone/local-engine/README.md) vincula o pacote à versão Bionic AArch64. Não há um executável Android ARMv7 correspondente na distribuição fixada.
- O código usa `bun:sqlite`, `Bun.spawn`, `Bun.serve` e APIs nativas. Trocar o executável por Node.js exigiria portar esses adaptadores e validar todo o motor. [Node 24](https://github.com/nodejs/node/blob/v24.x/BUILDING.md#android) descreve compilação Android experimental, sem suporte oficial. O ARMv7 de Linux com glibc não serve diretamente para Android com Bionic.
- A ponte de [PTY](../standalone/scripts/build-pty.sh) em C poderia ser compilada para ARMv7 com NDK, mas depende também da integração do motor. O [pacote de ferramentas](../standalone/toolbox/pack.py) usa AArch64 ou x86_64. Os oito hashes do [manifesto de runtime](../app/src/main/assets/standalone/runtime-arm64-v8a.properties) cobrem motor, Codex, Git, ripgrep, PTY, pareamento ADB, wgcf e wireproxy somente para ARM64. Copiar esses arquivos para uma pasta de 32 bits não muda a arquitetura ELF.

## Como verificar

No fluxo permanente use `-PstandalonePermanent=true`. Para um APK de desenvolvimento universal use `-PstandaloneUniversal=true`. O argumento `-PstandaloneTestAbi=x86_64` gera uma variante de teste isolada.

```sh
python3 standalone/scripts/verify-apk-runtime.py --universal aplicativo.apk
adb shell getprop ro.product.cpu.abilist
adb shell dumpsys package ai.opencode.standalone.shared.v200b3 | grep primaryCpuAbi
```

O verificador exige Conscrypt e WebRTC nas duas ABIs, lê classe, máquina e segmentos ELF e confere os hashes do motor ARM64. O alinhamento mínimo de segmentos é 16 KiB em ARM64 e 4 KiB em ARM32. A checagem estática não substitui instalar o APK.

Em um sistema ARM32, confirme que a primeira abertura mostra o pareamento e não inicia `LocalEngineService`. Com um servidor de teste autenticado, abra e cancele uma tarefa, edite um arquivo descartável, force o encerramento do app e confirme a reconexão. Em ARM64, confirme separadamente a inicialização local e o terminal. Essas verificações em aparelhos ARM estão pendentes.
