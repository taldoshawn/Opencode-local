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
    val agents = JSONObject(store.writeRuntimeConfiguration().readText()).getJSONObject("agents")
    check(agents.getJSONObject("orquestrador").getString("system") == "Custom")
    val coordinator = agents.getJSONObject("orquestrador-1")
    check(coordinator.getString("mode") == "primary")
    check(!coordinator.getJSONArray("permissions").toString().contains("android-programmer"))
    check(!agents.getJSONObject("android-tester").has("model"))
    check(agents.getJSONObject("android-review").getString("model") == "fixture/audit")
}
