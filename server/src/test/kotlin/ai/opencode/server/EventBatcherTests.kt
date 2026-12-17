package ai.opencode.server

import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeLiveContentEvent.ReasoningDelta
import ai.opencode.server.OpenCodeLiveContentEvent.ReasoningEnded
import ai.opencode.server.OpenCodeLiveContentEvent.ReasoningStarted
import ai.opencode.server.OpenCodeLiveContentEvent.StepEnded
import ai.opencode.server.OpenCodeLiveContentEvent.TextDelta
import ai.opencode.server.OpenCodeLiveContentEvent.TextEnded
import ai.opencode.server.OpenCodeLiveContentEvent.TextStarted
import ai.opencode.server.OpenCodeLiveContentEvent.ToolInputDelta
import ai.opencode.server.OpenCodeLiveContentEvent.ToolInputStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class EventBatcherTests {
    @get:Rule val isolation = TestIsolationRule()

    private class Stream(
        scope: CoroutineScope,
        private val remaining: Int = EventBatcher.BUFFER_CAPACITY,
        private val capacity: Int = EventBatcher.BUFFER_CAPACITY,
    ) {
        val focused = mutableSetOf<String>()
        val output = mutableListOf<OpenCodeLiveContentEvent>()
        val prepared = mutableListOf<Pair<String, Boolean>>()
        val overflows = mutableListOf<EventStreamOverflow>()
        val batcher = EventBatcher(
            scope, clock = TestClock(), isFocused = focused::contains,
            capacity = capacity,
            hooks = EventBatcherHooks(prepareMarkdown = { _, text, streaming -> prepared.add(text to streaming) }),
            emit = { batch ->
                output += (batch as OpenCodeServerEvent.ContentBatch).events
                EventEmission.Enqueued(remaining)
            },
            onOverflow = { overflows.add(it) },
        )

        fun batch(session: String, vararg events: OpenCodeLiveContentEvent) {
            batcher.receive(OpenCodeServerEvent.ContentBatch(session, events.toList()))
            batcher.flush()
        }
    }

    @Test fun oldestFocusedPartKeepsStreamingWith32OtherUnfinishedParts() = runTest {
        val s = Stream(backgroundScope)
        s.focused += "open"
        s.batch("open", TextStarted("m", 0), TextDelta("m", 0, "A"))
        for (ordinal in 32 downTo 0) s.batch("hidden", TextStarted("h", ordinal), TextDelta("h", ordinal, "H"))
        s.output.clear()
        s.batch("open", TextDelta("m", 0, "B"))
        s.batch("open", TextDelta("m", 0, "C"))
        // Revisiting the oldest discarded ID must not evict the next live accumulator.
        s.batch("hidden", TextDelta("h", 32, "1"), TextDelta("h", 31, "2"), TextEnded("h", 32, "H1"))
        // Hidden streaming stays off the store; durable ends still arrive.
        assertEquals(
            listOf(TextDelta("m", 0, "B", "AB"), TextDelta("m", 0, "C", "ABC"), TextEnded("h", 32, "H1")),
            s.output,
        )
        assertEquals(listOf("A" to true, "AB" to true, "ABC" to true), s.prepared)
    }

    @Test fun oversizedOffscreenPartWaitsForItsEndAfterOpening() = runTest {
        for (remaining in listOf(1, EventBatcher.BUFFER_CAPACITY)) {
            val s = Stream(backgroundScope, remaining)
            val limit = "é".repeat(64 * 1024) // 128 KiB in UTF-8.
            val end = TextEnded("m", 0, "A${limit}tail")
            s.batch("s", TextStarted("m", 0), TextDelta("m", 0, "A"))
            s.batch("s", TextDelta("m", 0, limit))
            s.focused += "s"
            s.batch("s", TextDelta("m", 0, "tail"), end)
            // The hidden start passed, its prefix was never emitted and was discarded past its bound; the durable end arrives.
            assertEquals(listOf<OpenCodeLiveContentEvent>(TextStarted("m", 0), end), s.output)
            assertEquals(listOf(end.text to false), s.prepared)
        }
    }

    @Test fun gainingFocusAfterOffscreenDeltasCarriesTheirPrefix() = runTest {
        val s = Stream(backgroundScope)
        s.batch("s", TextStarted("m", 0), TextDelta("m", 0, "First"))
        s.batch("s", TextDelta("m", 0, " second"))
        // The hidden start passed; no delta did, while the accumulator holds the prefix.
        assertEquals(listOf<OpenCodeLiveContentEvent>(TextStarted("m", 0)), s.output)
        s.focused += "s"
        s.batch("s", TextDelta("m", 0, " third"))
        assertEquals(
            listOf(TextStarted("m", 0), TextDelta("m", 0, " third", "First second third")),
            s.output,
        )
    }

    @Test fun hiddenStreamingStaysOffTheStoreWhileBoundariesArrive() = runTest {
        val s = Stream(backgroundScope)
        s.batch(
            "sub",
            TextStarted("m", 0),
            TextDelta("m", 0, "hidden"),
            ReasoningStarted("m", 1),
            ReasoningDelta("m", 1, "think"),
            ToolInputStarted("m", "t", "write"),
            ToolInputDelta("m", "t", "x"),
        )
        // Starts and tool lifecycle pass so a followed run's live activity keeps its step.
        assertEquals(
            listOf<OpenCodeLiveContentEvent>(
                TextStarted("m", 0),
                ReasoningStarted("m", 1),
                ToolInputStarted("m", "t", "write"),
            ),
            s.output,
        )
        s.batch("sub", StepEnded("m"))
        assertEquals(
            listOf<OpenCodeLiveContentEvent>(
                TextStarted("m", 0),
                ReasoningStarted("m", 1),
                ToolInputStarted("m", "t", "write"),
                StepEnded("m"),
            ),
            s.output,
        )
        s.focused += "sub"
        s.batch("sub", TextDelta("m", 0, " still"))
        assertEquals(TextDelta("m", 0, " still", "hidden still"), s.output.last())
    }

    @Test fun pressureDiscardsDeltaOnlyOffscreenPrefix() = runTest {
        val s = Stream(backgroundScope, remaining = 4, capacity = 8)
        // The hidden start is emitted with half the buffer left waiting, so pressure starts.
        s.batch("hidden", TextStarted("m", 0))
        // A delta whose start this connection never saw has no recoverable prefix: under pressure it goes.
        s.batch("hidden", TextDelta("gap", 0, "dropped"))
        s.focused += "hidden"
        s.batch("hidden", TextDelta("gap", 0, " next"), TextEnded("gap", 0, "dropped next"))
        assertEquals(
            listOf<OpenCodeLiveContentEvent>(TextStarted("m", 0), TextEnded("gap", 0, "dropped next")),
            s.output,
        )
        assertEquals(listOf("dropped next" to false), s.prepared)
    }

    @Test fun withoutPressureDeltaOnlyAccumulatorSurvives() = runTest {
        val s = Stream(backgroundScope)
        s.batch("hidden", TextDelta("gap", 0, "kept"))
        s.focused += "hidden"
        s.batch("hidden", TextDelta("gap", 0, " next"))
        // Without pressure the accumulator supplies the Markdown; the partial prefix is not claimed as complete.
        assertEquals(listOf<OpenCodeLiveContentEvent>(TextDelta("gap", 0, " next")), s.output)
        assertEquals(listOf("kept next" to true), s.prepared)
    }

    @Test fun focusedDeltaKeepsItsPrefixUnderPressure() = runTest {
        val s = Stream(backgroundScope, remaining = 4, capacity = 8)
        s.batch("hidden", TextStarted("m", 0), TextDelta("m", 0, "A"))
        // Emitting the hidden start left half the buffer waiting: the next hidden delta is not emitted.
        s.batch("hidden", TextDelta("m", 0, "B"))
        s.focused += "hidden"
        s.batch("hidden", TextDelta("m", 0, "C"))
        assertEquals(
            listOf<OpenCodeLiveContentEvent>(TextStarted("m", 0), TextDelta("m", 0, "C", "ABC")),
            s.output,
        )
    }

    @Test fun aStreamingThoughtCarriesItsPrefix() = runTest {
        val s = Stream(backgroundScope)
        s.focused += "s"
        s.batch("s", ReasoningStarted("m", 0), ReasoningDelta("m", 0, "First"))
        s.batch("s", ReasoningDelta("m", 0, " second"), ReasoningEnded("m", 0, "First second"))
        s.batch("s", ReasoningStarted("m", 1), ReasoningDelta("m", 1))
        assertEquals(
            listOf(
                ReasoningStarted("m", 0), ReasoningDelta("m", 0, "First", "First"),
                ReasoningDelta("m", 0, " second", "First second"), ReasoningEnded("m", 0, "First second"),
                ReasoningStarted("m", 1), ReasoningDelta("m", 1),
            ),
            s.output,
        )
    }

    @Test fun tooManyUnfinishedPartsIncludingDiscardedPrefixesEndsTheStream() = runTest {
        val s = Stream(backgroundScope)
        repeat(1024) { s.batch("hidden", TextStarted("m", it)) }
        // Hidden starts still pass (for live activity) and each one occupies an unfinished-part slot.
        assertEquals(1024, s.output.size)
        assertEquals(0, s.overflows.size)
        s.output.clear()
        // Ending a discarded part frees one slot for a focused part.
        s.focused += "open"
        s.batch("hidden", TextEnded("m", 0, "done"))
        s.batch("open", TextStarted("m", 1024))
        assertEquals(2, s.output.size)
        s.batch("open", TextStarted("m", 1025))
        s.batch("open", TextEnded("m", 1025, "after overflow"))
        assertEquals(1, s.overflows.size)
        assertEquals(2, s.output.size)
    }

    @Test
    fun batcherOverflowFinishesAndCancelsFurtherEmission() = runTest {
        for (path in listOf("boundary", "sessionFlush", "allFlush")) {
            // A one-event buffer whose overflow ends the stream, as the live subscription's does.
            val channel = Channel<OpenCodeServerEvent>(1)
            val batcher = EventBatcher(
                scope = backgroundScope,
                emit = { event ->
                    val result = channel.trySend(event)
                    when {
                        result.isSuccess -> EventEmission.Enqueued(remaining = 0)
                        result.isClosed -> EventEmission.Terminated
                        else -> {
                            channel.close(EventStreamOverflow())
                            EventEmission.Dropped
                        }
                    }
                },
                clock = TestClock(),
            )
            batcher.receive(OpenCodeServerEvent.Connected)
            if (path == "boundary") {
                batcher.receive(OpenCodeServerEvent.ExecutionEnded("s"))
            } else {
                batcher.receive(OpenCodeServerEvent.ContentBatch("s", listOf(OpenCodeLiveContentEvent.TextDelta("m", 0, "part"))))
                if (path == "sessionFlush") {
                    batcher.receive(OpenCodeServerEvent.ExecutionEnded("s"))
                } else {
                    batcher.flush()
                }
            }
            batcher.receive(OpenCodeServerEvent.ExecutionStarted("must-not-arrive"))
            try {
                for (event in channel) {
                    assertNotEquals(path, OpenCodeServerEvent.ExecutionStarted("must-not-arrive"), event)
                }
                fail("$path: the direct stream must report overflow")
            } catch (_: EventStreamOverflow) {
                // Expected.
            }
        }
    }
}
