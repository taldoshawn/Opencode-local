package ai.opencode.app.local

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalSessionImportTests {
    @Test fun importsBothJsonExportShapesWithoutTransferringPrivileges() {
        val export = """{"info":{"id":"ses_export","title":"Conversa","permissions":[],"parentID":"ses_old",
            "location":{"directory":"/other"}},"messages":[{"id":"msg_user","type":"user","text":"olá"},
            {"id":"msg_system","type":"system","text":"instructions"},
            {"id":"msg_assistant","type":"assistant","content":[],"snapshot":{"start":"old"}}]}"""
        val imported = LocalSessionImport.json(export, "/projects/default")
        assertEquals(imported, LocalSessionImport.json("""{"data":$export}""", "/projects/default"))
        val info = imported.getValue("info").jsonObject
        assertEquals("ses_export", info.getValue("id").jsonPrimitive.content)
        assertEquals(imported["location"], info["location"])
        assertFalse("permissions" in info || "parentID" in info)
        val messages = imported.getValue("messages").jsonArray
        assertEquals(listOf("user", "assistant"), messages.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertFalse("snapshot" in messages.last().jsonObject)
    }

    @Test fun parsesExportedMarkdownAndPreservesHeadingsInsideCodeFences() {
        val markdown = """
            # Conversa de teste

            **Session ID:** ses_old

            ---

            ## User

            Olá

            ---

            ## Assistant

            ```markdown
            ---

            ## User
            ```

            ---

            ## Shell

            ```
            $ pwd
            /projects/default
            ```
        """.trimIndent()
        val imported = LocalSessionImport.markdown(markdown, "file", "/projects/default", 12)
        val messages = imported.getValue("messages").jsonArray
        assertEquals(listOf("user", "assistant", "assistant"), messages.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        val answer = messages[1].jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("```markdown\n---\n\n## User\n```", answer.getValue("text").jsonPrimitive.content)
        assertEquals("Conversa de teste", imported.getValue("info").jsonObject.getValue("title").jsonPrimitive.content)
        val repeated = LocalSessionImport.markdown(markdown, "file", "/projects/default", 13)
        assertEquals(imported.getValue("info").jsonObject["id"], repeated.getValue("info").jsonObject["id"])
    }

    @Test fun enforcesUtf8AndSizeBeforeParsing() {
        assertEquals("olá", LocalSessionImport.read("\uFEFFolá".byteInputStream()))
        assertThrows(LocalSessionImport.Invalid::class.java) { LocalSessionImport.read(byteArrayOf(0xff.toByte()).inputStream()) }
        assertThrows(LocalSessionImport.TooLarge::class.java) { LocalSessionImport.read(ByteArray(8 * 1024 * 1024 + 1).inputStream()) }
        assertThrows(LocalSessionImport.Invalid::class.java) { LocalSessionImport.json("{}", "/projects/default") }
    }
}
