package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

class MemoryInventoryCollectorTest {
    @Test fun rawByteCountsAreDecimalStringsIncludingZeroAndLargeValues() {
        for (bytes in listOf(0L, 8_589_934_592L, Long.MAX_VALUE, -1L)) {
            assertEquals(bytes.toString(), MemoryInventoryCollector(object : MemoryInventorySource {
                override fun totalMem(): Long = bytes
            }).ram())
        }
    }

    @Test fun valueIsReadOnlyWhenRamIsRequestedOncePerRequest() {
        var reads = 0
        var bytes = 10L
        val collector = MemoryInventoryCollector(object : MemoryInventorySource {
            override fun totalMem(): Long { reads++; return bytes }
        })
        assertEquals(0, reads)
        bytes = 42L
        assertEquals("42", collector.ram())
        assertEquals(1, reads)
        bytes = 43L
        assertEquals("43", collector.ram())
        assertEquals(2, reads)
    }

    @Test fun readFailurePropagatesWithoutSubstitutingDefault() {
        val collector = MemoryInventoryCollector(object : MemoryInventorySource {
            override fun totalMem(): Long = throw SecurityException("RAM read failed")
        })
        assertThrows(SecurityException::class.java) { collector.ram() }
    }
}
