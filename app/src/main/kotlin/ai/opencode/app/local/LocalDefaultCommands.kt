package ai.opencode.app.local

import org.json.JSONArray
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Built-in slash commands seeded into the global OpenCode config directory.
 *
 * The files are ordinary editable Markdown, never overwrite an existing user file, and a private
 * marker remembers which defaults were already offered so a command the user deletes stays deleted
 * after the engine restarts. Seeding is best-effort and must not block the engine when a command
 * path is replaced by a link or cannot be written.
 */
class LocalDefaultCommands(private val files: LocalFiles) {
    data class Command(
        val name: String,
        val description: String,
        val template: String,
        val agent: String? = null,
    )

    private val markerPath = "command-defaults.json"
    private val configDirectory = "home/.config/opencode"
    private val commandDirectory = "$configDirectory/command"
    private val namePattern = Regex("[a-z0-9][a-z0-9-]{0,63}")

    @Synchronized fun seed() {
        val seeded = readSeeded().toMutableSet()
        var changed = false
        for (command in defaults) {
            if (command.name in seeded) continue
            try {
                val existing = listOf("command", "commands").any { directory ->
                    files.resolve("$configDirectory/$directory/${command.name}.md").exists()
                }
                if (!existing) writeExclusive(command)
                if (seeded.add(command.name)) changed = true
            } catch (_: Exception) {
                // A symlink outside the root or a write conflict is skipped and can be retried later.
            }
        }
        if (changed) writeSeeded(seeded)
    }

    /** CREATE_NEW prevents a concurrent editor save from being overwritten between check and write. */
    private fun writeExclusive(command: Command) {
        val target = files.resolve("$commandDirectory/${command.name}.md")
        if (target.exists()) return
        target.parentFile!!.mkdirs()
        Files.write(
            target.toPath(),
            render(command).toByteArray(Charsets.UTF_8),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
    }

    private fun render(command: Command): String = buildString {
        append("---\n")
        append("description: \"")
        append(command.description.replace("\\", "\\\\").replace("\"", "\\\""))
        append("\"\n")
        command.agent?.let { append("agent: ").append(it).append("\n") }
        append("---\n")
        append(command.template.trimIndent().trim()).append("\n")
    }

    private fun readSeeded(): Set<String> {
        return try {
            val marker = files.resolve(markerPath)
            if (!marker.exists() || marker.isDirectory || marker.length() > 65536) return emptySet()
            val array = JSONArray(marker.readText())
            val names = linkedSetOf<String>()
            for (i in 0 until minOf(array.length(), 64)) {
                val name = array.optString(i)
                if (namePattern.matches(name)) names += name
            }
            names
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun writeSeeded(names: Set<String>) {
        try {
            val marker = files.resolve(markerPath)
            if (marker.isDirectory) return
            val temporary = File(files.root, ".command-defaults-${UUID.randomUUID()}.tmp")
            try {
                temporary.writeText(JSONArray(names.sorted()).toString(2) + "\n")
                Files.move(
                    temporary.toPath(),
                    marker.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } finally {
                temporary.delete()
            }
        } catch (_: Exception) {
            // The next engine start retries; existing command files are never overwritten.
        }
    }

    companion object {
        /**
         * Keep templates free of shell interpolation (`!` followed by a backtick) and avoid names
         * already reserved by the engine or app (`init`, `review`, `goal`, `compact`, `clear`,
         * `btw`, `connect`).
         */
        val defaults: List<Command> = listOf(
            Command(
                name = "plan",
                description = "Investigar e planejar sem editar arquivos (usa o agente Plan)",
                agent = "plan",
                template = """
                    Analise o pedido abaixo e prepare um plano de implementação. Você está no agente Plan: não edite arquivos e não implemente mudanças.

                    Pedido: ${'$'}ARGUMENTS

                    Antes de responder:
                    - leia AGENTS.md/CLAUDE.md, README e as configurações relevantes do projeto;
                    - localize arquivos, símbolos e testes envolvidos com buscas direcionadas;
                    - separe fatos observados no código de hipóteses e não invente comandos, APIs ou configurações.

                    Responda com: objetivo, contexto relevante com caminhos, arquivos ou áreas que serão alterados, passos em ordem, riscos ou decisões em aberto e como validar a mudança. Faça no máximo uma pergunta curta se algo bloquear o plano; caso contrário, assuma o mínimo necessário e deixe a suposição explícita.
                """,
            ),
            Command(
                name = "fix",
                description = "Investigar e corrigir um problema com mudança mínima e verificação",
                template = """
                    Corrija o problema descrito abaixo.

                    Problema: ${'$'}ARGUMENTS

                    Fluxo:
                    1. Reproduza ou localize a causa no código e nas configurações relevantes; leia os arquivos e testes envolvidos antes de editar. Se faltar uma decisão que impeça uma correção segura, faça apenas a pergunta mínima necessária.
                    2. Faça a mudança mínima e completa, seguindo o estilo do projeto e preservando comportamento não relacionado e arquivos fora do escopo.
                    3. Ajuste ou adicione testes quando o projeto tiver infraestrutura para isso e execute as verificações relevantes com os comandos reais do repositório. Use task_checks se as etapas de verificação dependerem umas das outras; confira o código de saída e o conteúdo real das saídas.
                    4. Responda de forma concisa com a causa, os arquivos alterados, o que foi verificado e qualquer limitação ou risco restante. Não afirme ter testado algo que não executou.
                """,
            ),
            Command(
                name = "check",
                description = "Executar verificações relevantes e relatar evidências reais",
                template = """
                    Verifique o estado atual do projeto sem modificar arquivos.

                    Foco ou escopo solicitado: ${'$'}ARGUMENTS

                    1. Se o foco acima estiver vazio, verifique as alterações atuais; se houver, priorize-o. Descubra os comandos reais de teste, lint, typecheck e build no AGENTS.md/CLAUDE.md, README, manifests e workflows; não invente comandos.
                    2. Quando houver repositório Git, inspecione git status e git diff para delimitar as mudanças atuais; se não houver, diga qual verificação foi escolhida e por quê.
                    3. Para verificações com etapas dependentes, registre-as em task_checks com objetivo, requisitos, comandos, workdir quando aplicável e covers; execute os comandos reais via Shell e confira a saída e o código de saída, não apenas o exit 0.
                    4. Entregue um resumo objetivo: comandos executados, resultado real de cada um, falhas relevantes com trechos curtos da saída e o que não pôde ser verificado. Não edite arquivos para fazer testes passarem sem solicitação explícita.
                """,
            ),
            Command(
                name = "explain",
                description = "Explicar arquivo, símbolo ou fluxo com referências verificadas",
                template = """
                    Explique de forma objetiva: ${'$'}ARGUMENTS

                    Se o alvo não estiver claro, localize-o primeiro no projeto. Leia os arquivos relevantes antes de responder e cite caminhos e linhas quando possível. Descreva o fluxo de execução, as dependências importantes e os pontos de extensão; diferencie o que foi observado no código de hipóteses. Não altere arquivos.
                """,
            ),
        )
    }
}
