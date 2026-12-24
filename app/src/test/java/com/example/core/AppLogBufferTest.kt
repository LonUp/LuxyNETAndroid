package com.example.core

import com.example.data.local.ServerProfileEntity
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogBufferTest {
    @Test fun concurrentRecordsPublishAnOrderedRingWithExactlyTheNewestEntries() {
        val buffer = AppLogBuffer()
        val threads = 6
        val records = 80
        val ready = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val saved = (0 until threads).map { worker ->
                pool.submit(Callable {
                    ready.await(5, TimeUnit.SECONDS)
                    (0 until records).map { index ->
                        buffer.record(LogLevel.INFO, LogCategory.CORE, "worker $worker event $index", 1L)
                    }
                })
            }.flatMap { it.get(5, TimeUnit.SECONDS) }.sortedBy { it.sequence }
            assertEquals((1L..480L).toList(), saved.map { it.sequence })
            assertEquals(saved.takeLast(250), buffer.entries.value)
            assertEquals(250, buffer.entries.value.map { it.message }.toSet().size)

            buffer.clear()
            assertTrue(buffer.entries.value.isEmpty())
            val next = buffer.record(LogLevel.WARN, LogCategory.DIAGNOSTICS, "Route changed")
            assertEquals(481L, next.sequence)
            assertEquals(listOf(next), buffer.entries.value)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun ingestionRedactsOverlappingNamesAndCredentialsAndStripsControlCharacters() {
        val uuid = "ab65078d-32b8-4ea6-9f31-c964fa598a97"
        val profile = ServerProfileEntity(
            name = "private-remark $uuid", address = "private-gateway.test", uuidOrPassword = "p! secret value"
        )
        val buffer = AppLogBuffer { profile }
        val message = """
            test ${profile.name} -> ${profile.address}
            actual password ${profile.uuidOrPassword}
            password="multi word $uuid tail"
            REALITY Private key: hidden-key-material
            provider https://provider.example/download/secret-path?token=query-token
        """.trimIndent() + "\u202e"
        val entry = buffer.record(LogLevel.WARN, LogCategory.TUNNEL, message, 0)
        val sensitive = listOf(
            "private-remark", uuid, profile.address, profile.uuidOrPassword, "multi word", "tail",
            "hidden-key-material", "provider.example", "secret-path", "query-token", "\n", "\u202e"
        )
        assertEquals(entry, buffer.entries.value.single())
        sensitive.forEach { assertFalse("Left sensitive material in the entry", entry.message.contains(it)) }
        assertTrue(entry.message.startsWith("test <redacted> -> <redacted>"))
        assertTrue(entry.message.contains("REALITY Private key: <redacted>"))

        assertEquals(
            "LuxyNet log\n1970-01-01T00:00:00.000Z [WARN] [TUNNEL] ${entry.message}",
            buffer.formatForExport(buffer.entries.value, "LuxyNet log")
        )
    }

    @Test fun exportReappliesRedactionWithTheCurrentProfileAndDoesNotMutateTheSnapshot() {
        var active: ServerProfileEntity? = null
        val buffer = AppLogBuffer { active }
        val firstPass = buffer.record(LogLevel.INFO, LogCategory.SUBSCRIPTION, "Token-free label Later Profile", 0)
        active = ServerProfileEntity(name = "Later Profile")
        val exported = buffer.formatForExport(
            listOf(firstPass, firstPass.copy(message = "password=unsafe-copied-text")),
            "Log for Later Profile"
        )
        assertEquals(
            "Log for <redacted>\n1970-01-01T00:00:00.000Z [INFO] [SUBSCRIPTION] Token-free label <redacted>\n" +
                "1970-01-01T00:00:00.000Z [INFO] [SUBSCRIPTION] password=<redacted>",
            exported
        )
        assertEquals(firstPass, buffer.entries.value.single())
    }

    @Test fun controlRemovalPreservesBothJoinersAndCollapsesAdjacentControls() {
        val buffer = AppLogBuffer()
        val message = "a\u200cb\u200dc\u0000\n\u2028\u2029\u202e\uDB40\uDC01d"
        val entry = buffer.record(LogLevel.INFO, LogCategory.CORE, message)
        assertEquals("a\u200cb\u200dc d", entry.message)
    }

    @Test fun redactionReadsCredentialLabelsEvenWhenTheProfileIsNamedAfterOne() {
        val profile = ServerProfileEntity(name = "password", uuidOrPassword = "q!")
        val buffer = AppLogBuffer { profile }
        val entry = buffer.record(LogLevel.INFO, LogCategory.CORE, "password=unrecognized-value actual q!")
        assertEquals("<redacted>=<redacted> actual <redacted>", entry.message)
    }
}
