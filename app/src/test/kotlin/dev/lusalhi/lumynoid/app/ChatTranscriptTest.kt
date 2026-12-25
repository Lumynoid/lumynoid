package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.Attachment
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.userland.ExportCopy
import dev.lusalhi.lumynoid.userland.ExportRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The text file of an exported chat: complete enough to look into a bug, without anything that looks like a key. */
class ChatTranscriptTest {
    private val info = TranscriptInfo(
        env = CrashEnv("0.7.3 (13)", "16 (API 36)", "Google Pixel 8"),
        exportedAtMillis = 1_798_203_600_000L,
        conversationId = "chat-1",
        title = "Install jq",
        providerNames = mapOf("p1" to "OpenRouter"),
    )

    private fun requested(id: String, argsJson: String, name: String = "shell_exec") =
        TaskEvent.RequestedToolCall(ToolCall(id, name, argsJson), UiText(name))

    @Test
    fun aFailedTaskReadsFromTopToBottomWithItsCause() {
        val call = requested("call-a", """{"command":"apt install jq"}""")
        val text = chatTranscript(
            info,
            listOf(
                TaskEvent.TaskQueued("e0", "t1", 0L),
                TaskEvent.UserMessage("e1", "t1", 1_000L, Origin.User, "Install jq", attachments = listOf(Attachment("attachments/list.csv", "text/csv", 12L))),
                TaskEvent.LlmUsage("e2", "t1", 2_000L, callNumber = 1, providerId = "p1", modelId = "some/model", inputTokens = 900, outputTokens = 20),
                TaskEvent.ToolCallRequested("e3", "t1", 3_000L, "I will install it.", listOf(call)),
                TaskEvent.ApprovalRequested("e4", "t1", 4_000L, ToolApproval("a1", call, RiskAssessment.DESTRUCTIVE, 9_000L)),
                TaskEvent.ApprovalResolved("e5", "t1", 5_000L, "a1", "call-a", ApprovalResolution.APPROVED),
                TaskEvent.ToolResult("e6", "t1", 6_000L, "call-a", ToolOutcome("E: no such package", exitCode = 100, succeeded = false)),
                TaskEvent.TaskFailed("e7", "t1", 7_000L, FailureReason.RATE_LIMITED),
            ),
        )

        assertEquals(
            """
            Lumynoid chat export
            App: 0.7.3 (13)
            Android: 16 (API 36)
            Device: Google Pixel 8
            Exported: 2026-12-25T13:00:00Z
            Chat: chat-1
            Title: Install jq
            Text that looks like a key or password is replaced with [hidden]. Other private details can remain, so read this file before you share it.

            == 1970-01-01T00:00:01Z User
            Install jq
            [Attached: list.csv, text/csv, 12 bytes]

            == 1970-01-01T00:00:02Z AI call 1: some/model (OpenRouter, 900 tokens in, 20 out)

            == 1970-01-01T00:00:03Z Answer
            I will install it.

            == 1970-01-01T00:00:03Z Tool call 1 (shell_exec)
            {"command":"apt install jq"}

            == 1970-01-01T00:00:04Z Approval asked for tool call 1 (shell_exec) (destructive)

            == 1970-01-01T00:00:05Z Approval of tool call 1 (shell_exec): approved

            == 1970-01-01T00:00:06Z Result of tool call 1 (shell_exec): failed (exit code 100)
            E: no such package

            == 1970-01-01T00:00:07Z TASK FAILED: rate_limited

            """.trimIndent(),
            text,
        )
    }

    @Test
    fun sameCallIdInTwoTasksGetsTwoNumbers() {
        val text = chatTranscript(
            info,
            listOf(
                TaskEvent.ToolCallRequested("e1", "t1", 1L, "", listOf(requested("call", "{}"))),
                TaskEvent.ToolCallRequested("e2", "t2", 2L, "", listOf(requested("call", "{}", "web_read"))),
                TaskEvent.ToolResult("e3", "t1", 3L, "call", ToolOutcome("one")),
            ),
        )
        assertTrue("Tool call 2 (web_read)" in text)
        assertTrue("Result of tool call 1 (shell_exec): success not recorded" in text)
    }

    @Test
    fun aTaskThatNeverEndedIsNamed() {
        val open = listOf(TaskEvent.UserMessage("e1", "t1", 1L, Origin.User, "Hi"))
        val note = "The last task had not ended"
        assertTrue(note in chatTranscript(info, open))
        assertFalse(note in chatTranscript(info, open + TaskEvent.TaskFinished("e2", "t1", 2L)))
        assertFalse(note in chatTranscript(info, emptyList()))
    }

    @Test
    fun longToolOutputKeepsItsStartAndEndWhileMessagesStayWhole() {
        val long = "start" + "x".repeat(50_000) + "end"
        val text = chatTranscript(
            info,
            listOf(
                TaskEvent.UserMessage("e1", "t1", 1L, Origin.User, "m".repeat(50_000)),
                TaskEvent.ToolResult("e2", "t1", 2L, "call", ToolOutcome(long)),
            ),
        )
        assertTrue("m".repeat(50_000) in text)
        assertTrue("startxxx" in text && "xxxend" in text)
        assertTrue("[... 42008 of 50008 characters left out ...]" in text)
    }

    @Test
    fun aCutNeverSplitsAnEmoji() {
        // An odd offset puts a pair on both cuts.
        val text = chatTranscript(info, listOf(TaskEvent.ToolResult("e", "t", 1L, "c", ToolOutcome("a" + "😀".repeat(20_000) + "b"))))
        assertEquals(text, text.encodeToByteArray().decodeToString())
    }

    @Test
    fun aKeyIsHiddenWhereverItStands() {
        val key = "sk-or-v1-0123456789abcdef0123456789abcdef"
        val text = chatTranscript(
            TranscriptInfo(info.env, 0L, "chat-1", "Use $key", mapOf("p1" to key)),
            listOf(
                TaskEvent.UserMessage("e1", "t1", 1L, Origin.User, "My key is $key."),
                TaskEvent.AssistantMessage("e2", "t1", 2L, "I saved `$key`"),
                TaskEvent.ToolCallRequested("e3", "t1", 3L, "Now $key", listOf(requested("c", """{"command":"echo $key"}"""))),
                // On the cut of a long output, where only a piece of it would be left.
                TaskEvent.ToolResult("e4", "t1", 4L, "c", ToolOutcome("x".repeat(3_989) + " " + key + "y".repeat(20_000).chunked(9).joinToString(" "), target = key)),
                TaskEvent.LlmUsage("e5", "t1", 5L, 1, "p1", key),
            ),
        )
        assertFalse("sk-or" in text)
        assertTrue("My key is [hidden]." in text)
    }

    @Test
    fun knownKeyFormatsAndNamedSecretsAreHidden() {
        val letters = "Ab3".repeat(20)
        val hidden = mapOf(
            "sk-ant-api03-$letters" to "[hidden]",
            "gsk_$letters" to "[hidden]",
            "ghp_$letters" to "[hidden]",
            "github_pat_11AA_$letters" to "[hidden]",
            "AIzaSy${letters.take(33)}" to "[hidden]",
            "AKIAIOSFODNN7EXAMPLE" to "[hidden]",
            "123456789:${letters.take(35)}" to "[hidden]",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.abc_def-123" to "[hidden]",
            "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\nafter" to "[hidden]\nafter",
            "-----BEGIN PRIVATE KEY-----\nabc" to "[hidden]",
            "password: hunter2hunter2" to "password: [hidden]",
            "password=1234" to "password=[hidden]",
            """{"client_secret":"abc"}""" to """{"client_secret":"[hidden]"}""",
            "Authorization: Basic YTpi" to "Authorization: Basic [hidden]",
            """{"api_key":"a1b2c3d4e5"}""" to """{"api_key":"[hidden]"}""",
            """{"content":"{\"token\": \"a1b2c3d4e5\"}"}""" to """{"content":"{\"token\": \"[hidden]\"}"}""",
            "AWS_SECRET_ACCESS_KEY=wJalrXUtnFEMI/K7MDENG" to "AWS_SECRET_ACCESS_KEY=[hidden]",
            "Authorization: Basic dXNlcjpwYXNz" to "Authorization: Basic [hidden]",
            "curl -H 'Authorization: Bearer abcdefghijklmnop1234'" to "curl -H 'Authorization: Bearer [hidden]'",
            "https://me:s3cret@example.com/repo.git" to "https://[hidden]@example.com/repo.git",
            "https://example.com/v1?key=abcdefgh1234&x=1" to "https://example.com/v1?key=[hidden]&x=1",
        )
        for ((text, expected) in hidden) {
            assertEquals(expected, hideKeys(text))
            assertEquals("Hiding twice changes nothing", expected, hideKeys(expected))
        }
    }

    @Test
    fun ordinaryTextStays() {
        val texts = listOf(
            "commit 877a0026c1d2e3f4a5b6c7d8e9f00112233445566",
            "{\"max_tokens\": 4096, \"task-id\": \"task-0123456789abcdef0123\"}",
            "npm install --save-dev typescript, then ask-the-docs-about-something-long",
            "https://example.com:8080/path?keyboard=querty12345",
            "The token was rejected. Your password is wrong.",
            "SyntaxError: Unexpected token: }",
            """{"password":""}""",
            "2026-12-25T13:00:00Z E/AndroidRuntime: java.lang.IllegalStateException",
        )
        for (text in texts) assertEquals(text, hideKeys(text))
    }

    @Test
    fun theFileNameHoldsOnlyATime() {
        assertEquals("lumynoid-chat-20261225-130000.txt", chatExportName(1_798_203_600_000L))
    }

    @Test
    fun aChatThatCannotBeReadIsRefused() {
        val out = ByteArrayOutputStream()
        assertEquals(ExportRejection.UNAVAILABLE, (textSource(null).copyTo("", 10L, out) as ExportCopy.Refused).reason)
        assertEquals(ExportRejection.TOO_BIG, (textSource("12345678901").copyTo("", 10L, out) as ExportCopy.Refused).reason)
        assertEquals(0, out.size())
        assertEquals(3L, (textSource("abc").copyTo("", 10L, out) as ExportCopy.Copied).bytes)
        assertEquals("abc", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun aLongTextIsWrittenWholeWithItsRealSize() {
        // The odd start puts an emoji on every border between two parts.
        val text = "a" + "😀".repeat(20_000) + "é€".repeat(10_000)
        val bytes = text.encodeToByteArray()
        val out = ByteArrayOutputStream()
        assertEquals(ExportRejection.TOO_BIG, (textSource(text).copyTo("", bytes.size - 1L, out) as ExportCopy.Refused).reason)
        assertEquals(0, out.size())
        assertEquals(bytes.size.toLong(), (textSource(text).copyTo("", bytes.size.toLong(), out) as ExportCopy.Copied).bytes)
        assertEquals(text, out.toByteArray().decodeToString())
    }

    @Test
    fun allTokenCountsAreNamed() {
        val usage = TaskEvent.LlmUsage("e1", "t1", 1L, 1, "p1", "some/model", 900, 20, cacheReadTokens = 700, cacheWriteTokens = 100)
        val text = chatTranscript(info, listOf(usage))
        assertTrue("some/model (OpenRouter, 900 tokens in, 700 cached, 100 written to the cache, 20 out)" in text)
    }
}
