package ai.opencode.app.local

import java.io.File
import org.json.JSONObject

fun main(args: Array<String>) {
    val files = LocalFiles(File(args.single()))
    val store = LocalAgentFiles(files)
    val path = "home/.config/opencode/android-models.json"
    files.save(files.read(path), """{"android-review":"fixture/audit","android-tester":"{env:SECRET}/bad"}""")
    store.save(LocalAgentFiles.Agent("", "android-programmer", "", "", "[]", "Custom", LocalAgentFiles.Mode.Subagent))
    store.save(LocalAgentFiles.Agent("", "orquestrador", "", "", "[]", "Custom"))
    fun runtime(agents: LocalAgentFiles = store) = JSONObject(agents.writeRuntimeConfiguration().readText()).getJSONObject("agents")
    val before = runtime()
    check(before.getJSONObject("orquestrador").getString("system") == "Custom")
    val coordinator = before.getJSONObject("orquestrador-1")
    check(coordinator.getString("mode") == "primary")
    check(!coordinator.getJSONArray("permissions").toString().contains("android-programmer"))
    check(!before.getJSONObject("android-tester").has("model"))
    check(before.getJSONObject("android-review").getString("model") == "fixture/audit")

    val coordinatorEdit = store.readBuiltInPrompt("orquestrador")
    val original = coordinator.getString("system")
    check(coordinatorEdit.base == original && coordinatorEdit.document.text.isEmpty())
    val extra = "Prefira testes pequenos.\nLiteral {env:SECRET} e {file:example}"
    store.saveBuiltInPrompt(coordinatorEdit, extra)
    val stale = runCatching { store.saveBuiltInPrompt(coordinatorEdit, "stale") }
    check(stale.isFailure)
    val review = store.readBuiltInPrompt("android-review")
    store.saveBuiltInPrompt(review, "Revise o resultado com referências.")
    val collided = store.readBuiltInPrompt("android-programmer")
    store.saveBuiltInPrompt(collided, "Não deve substituir um agente personalizado.")

    val reopened = LocalAgentFiles(LocalFiles(File(args.single())))
    check(reopened.readBuiltInPrompt("orquestrador").document.text == extra)
    val compiled = reopened.writeRuntimeConfiguration().readText()
    check("{env:SECRET}" !in compiled && "{file:example}" !in compiled)
    val after = JSONObject(compiled).getJSONObject("agents")
    val patched = after.getJSONObject("orquestrador-1").getString("system")
    check(patched.startsWith(original) && patched.endsWith(extra))
    check(patched.indexOf(extra) == patched.lastIndexOf(extra))
    check(runtime(reopened).getJSONObject("orquestrador-1").getString("system") == patched)
    check(after.getJSONObject("orquestrador").getString("system") == "Custom")
    check(after.getJSONObject("android-programmer").getString("system") == "Custom")
    for (role in listOf("orquestrador-1", "android-review")) {
        val old = before.getJSONObject(role)
        val new = after.getJSONObject(role)
        for (key in listOf("mode", "steps", "permissions", "model")) {
            check(old.opt(key)?.toString() == new.opt(key)?.toString())
        }
    }
    val reviewSystem = after.getJSONObject("android-review").getString("system")
    check(reviewSystem.startsWith(review.base))
    check(reviewSystem.endsWith("Revise o resultado com referências."))
    for (role in listOf("android-review", "android-investigator", "android-tester", "android-optimizer")) {
        val system = after.getJSONObject(role).getString("system")
        check(system.startsWith(reopened.readBuiltInPrompt(role).base))
        check(system.indexOf(extra) >= 0 && system.indexOf(extra) == system.lastIndexOf(extra))
        check(original !in system)
        val old = before.getJSONObject(role)
        val new = after.getJSONObject(role)
        for (key in listOf("mode", "steps", "permissions", "model")) {
            check(old.opt(key)?.toString() == new.opt(key)?.toString())
        }
    }
    // Identical shared and specialist supplements must not be duplicated.
    val tester = reopened.readBuiltInPrompt("android-tester")
    reopened.saveBuiltInPrompt(tester, extra)
    val same = runtime(reopened).getJSONObject("android-tester").getString("system")
    check(same.indexOf(extra) >= 0 && same.indexOf(extra) == same.lastIndexOf(extra))
    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("android-tester"), "")
    check(runCatching { reopened.readBuiltInPrompt("../bad") }.isFailure)
    check(runCatching { reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("orquestrador"), "é".repeat(16385)) }.isFailure)
    check(reopened.readBuiltInPrompt("orquestrador").document.text == extra)
    val target = files.resolve("home/.config/opencode/AGENTS.md")
    files.save(files.read("home/.config/opencode/AGENTS.md"), "Global fixtures")
    val link = java.io.File(files.root, LocalAgentFiles.PROMPT_DIRECTORY + "/android-optimizer.md")
    java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
    try {
        check(runCatching { reopened.readBuiltInPrompt("android-optimizer") }.isFailure)
    } finally { check(link.delete()) }
    check(files.read("home/.config/opencode/AGENTS.md").text == "Global fixtures")
    val projectRules = "projects/test-project/AGENTS.md"
    files.save(files.read(projectRules), "Project fixtures")
    check(LocalFiles(File(args.single())).read(projectRules).text == "Project fixtures")

    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("orquestrador"), "")
    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("android-review"), "")
    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("android-programmer"), "")
    val reset = runtime(reopened)
    check(reset.getJSONObject("orquestrador-1").getString("system") == original)
    check(reset.getJSONObject("android-review").getString("system") == review.base)
    for (role in listOf("android-investigator", "android-tester", "android-optimizer"))
        check(reset.getJSONObject(role).getString("system") == reopened.readBuiltInPrompt(role).base)

    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("orquestrador"), "ANDROID_COORDINATOR_SUPPLEMENT_123")
    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("android-review"), "ANDROID_REVIEW_SUPPLEMENT_456")
    reopened.saveBuiltInPrompt(reopened.readBuiltInPrompt("android-investigator"), "ANDROID_INVESTIGATOR_SUPPLEMENT_789")
    val custom = reopened.list().first { it.name == "android-programmer" }
    reopened.save(custom.copy(instructions = "ANDROID_COLLIDED_CUSTOM_PROMPT_321"))
    // Reopen the actual persistent files before generating the fixture configuration.
    runtime(LocalAgentFiles(LocalFiles(File(args.single()))))
    println("PERSISTENT_BUILTIN_PROMPTS_OK")
}
