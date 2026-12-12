package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

class StorageInventoryCollectorTest {
    private class Source : StorageInventorySource {
        val calls = mutableListOf<String>()
        var total = 9_000_000_000L
        var available = 4_500_000_000L
        var errorAt: String? = null
        override fun totalBytes(): Long {
            calls += "total"
            if (errorAt == "total") throw SecurityException("StatFs total failed")
            return total
        }
        override fun availableBytes(): Long {
            calls += "available"
            if (errorAt == "available") throw IllegalStateException("StatFs available failed")
            return available
        }
    }

    @Test fun readsUnscaledTotalAndRemainingBytesAsStringsNotUsedSpace() {
        val source = Source()
        val collector = StorageInventoryCollector(source)
        assertEquals("9000000000", collector.totalStorage())
        assertEquals("4500000000", collector.remainingStorage())
        assertEquals(listOf("total", "available"), source.calls)
    }

    @Test fun zeroLargeAndUnexpectedValuesAreNotReinterpreted() {
        val source = Source().apply { total = 0; available = Long.MAX_VALUE }
        val collector = StorageInventoryCollector(source)
        assertEquals("0", collector.totalStorage())
        assertEquals(Long.MAX_VALUE.toString(), collector.remainingStorage())
        source.available = -1
        assertEquals("-1", collector.remainingStorage())
    }

    @Test fun readsRemainLateAndSeparateWithoutCachingOrDefaults() {
        val source = Source()
        val collector = StorageInventoryCollector(source)
        assertTrue(source.calls.isEmpty())
        source.total = 123
        assertEquals("123", collector.totalStorage())
        assertEquals(listOf("total"), source.calls)
        source.available = 34
        assertEquals("34", collector.remainingStorage())
        assertEquals(listOf("total", "available"), source.calls)
    }

    @Test fun eachGetterFailurePropagatesWithoutReadingTheOther() {
        val source = Source().apply { errorAt = "total" }
        val collector = StorageInventoryCollector(source)
        assertThrows(SecurityException::class.java) { collector.totalStorage() }
        assertEquals(listOf("total"), source.calls)
        source.calls.clear()
        source.errorAt = "available"
        assertThrows(IllegalStateException::class.java) { collector.remainingStorage() }
        assertEquals(listOf("available"), source.calls)
    }
}
