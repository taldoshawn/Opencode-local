package ai.opencode.app

import ai.opencode.core.store.*
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionView
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import ai.opencode.app.local.LocalAgentFiles
import ai.opencode.app.local.LocalFiles
import org.json.JSONObject
import android.os.Bundle
import android.util.Log
import java.time.Instant

class ChatProbe : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "agents").toFile()
        try {
            val agents = LocalAgentFiles(LocalFiles(root))
            fun catalog() = JSONObject(agents.writeRuntimeConfiguration().readText()).getJSONObject("agents")
            val first = catalog()
            check(first.getJSONObject("orquestrador").getString("mode") == "primary")
            check(first.getJSONObject("android-review").getString("mode") == "subagent")
            agents.save(LocalAgentFiles.Agent("", "orquestrador", "Custom", "", "[]", "Preserve me"))
            val second = catalog()
            check(second.getJSONObject("orquestrador").getString("system") == "Preserve me")
            check(second.getJSONObject("orquestrador-1").getString("mode") == "primary")
            Log.i("ChatProbe", "COORDINATOR_OK")
        } finally {
            root.deleteRecursively()
        }
        val initial = SessionFeature.State.session(
            server = OpenCodeServer(url = "http://localhost:9", username = "", password = ""),
            session = OpenCodeSession(id = "ses_probe", serverTitle = "Test", projectID = "p", directory = filesDir.path, updatedAt = Instant.now()),
            cachedItems = emptyList(),
        ).copy(readsOnView = false, draft = "Oi")
        val feature = SessionFeature()
        val store = Store(initial, Reducer<SessionFeature.State, Action> { state, action ->
            when (action) {
                is Action.PreviewStateReplaced -> Reduced(action.state)
                Action.SendTapped -> Reduced(feature.reduce(state, action).state)
                else -> Reduced(state)
            }
        })
        setContent { OpenCodeAppTheme { SessionView(store = store) } }
        val view = window.decorView
        view.postDelayed({
            Log.i("ChatProbe", "SEND")
            store.send(Action.SendTapped)
            check(store.state.draft.isEmpty() && store.state.items.any { it is OpenCodeTranscriptItem.UserText && it.text == "Oi" })
            Log.i("ChatProbe", "USER_BUBBLE")
        }, 3500)
        view.postDelayed({
            store.send(Action.PreviewStateReplaced(store.state.copy(isExternallyActive = true)))
            Log.i("ChatProbe", "WORKING")
        }, 5500)
        view.postDelayed({
            store.send(Action.PreviewStateReplaced(initial.copy(draft = "", items = store.state.items + OpenCodeTranscriptItem.AssistantMarkdown("reply", "Resposta local"))))
            Log.i("ChatProbe", "REPLY")
        }, 8500)
        view.postDelayed({ Log.i("ChatProbe", "PASS") }, 12500)
    }
}
