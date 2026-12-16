package com.letta.mobile.data.chat.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GenericToolPresenterTest {
    @Test
    fun codeModeShowsWorktreeFactsAndHidesScriptAndRawJsonInTheDetail() {
        val call = ToolCallFacts(
            name = "CodeMode",
            rawArguments = """{"script":"println(\"hello\")"}""",
            result = """{"result":{"worktree_path":"/opt/worktree","branch":"letta/tool-output",
                "base_sha":"bea9cfe223","provisioning":"ready"}}""",
        )

        val line = GenericToolPresenter.line(call, ToolPresenterScope(CommandPresenterRegistry.Empty))
        val inset = assertIs<ToolInset.Arguments>(GenericToolPresenter.argumentsInset(call))

        assertEquals("Code mode", line.subject)
        assertEquals("", line.target)
        assertEquals(
            listOf(
                ToolArgumentField("Path", "/opt/worktree"),
                ToolArgumentField("Branch", "letta/tool-output"),
                ToolArgumentField("Base", "bea9cfe223"),
                ToolArgumentField("Provisioning", "ready"),
            ),
            inset.fields,
        )
        assertTrue(inset.result!!.contains("Script:\nprintln(\"hello\")"))
        assertTrue(inset.result!!.contains("Raw result:\n{"))
    }

    @Test
    fun codeModeWaitUsesTheSameCompactJsonFacts() {
        val call = ToolCallFacts(
            name = "CodeModeWait",
            rawArguments = "{}",
            result = """{"data":{"path":"/opt/worktree","branch":"letta/tool-output"}}""",
        )

        val line = GenericToolPresenter.line(call, ToolPresenterScope(CommandPresenterRegistry.Empty))
        val inset = assertIs<ToolInset.Arguments>(GenericToolPresenter.argumentsInset(call))

        assertEquals("Code mode wait", line.subject)
        assertEquals(listOf(ToolArgumentField("Path", "/opt/worktree"), ToolArgumentField("Branch", "letta/tool-output")), inset.fields)
        assertTrue(inset.result!!.contains("Raw result:"))
    }

    @Test
    fun enterWorktreeReadsLabelledPlainTextAndKeepsItBehindDisclosure() {
        val call = ToolCallFacts(
            name = "EnterWorktree",
            rawArguments = "{}",
            result = """Path: /opt/worktree
Branch: letta/tool-output
Base: bea9cfe223
Provisioning: installing dependencies
unstructured diagnostic""",
        )

        val line = GenericToolPresenter.line(call, ToolPresenterScope(CommandPresenterRegistry.Empty))
        val inset = assertIs<ToolInset.Arguments>(GenericToolPresenter.argumentsInset(call))

        assertEquals("Enter worktree", line.subject)
        assertEquals(
            listOf(
                ToolArgumentField("Path", "/opt/worktree"),
                ToolArgumentField("Branch", "letta/tool-output"),
                ToolArgumentField("Base", "bea9cfe223"),
                ToolArgumentField("Provisioning", "installing dependencies"),
            ),
            inset.fields,
        )
        assertTrue(inset.result!!.contains("Raw result:\nPath: /opt/worktree"))
    }
}
