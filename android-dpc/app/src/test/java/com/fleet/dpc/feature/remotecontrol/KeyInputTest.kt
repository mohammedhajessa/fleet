package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Backspace deletion policy for the focused-text field.
 *
 * Deletion must go through code points: `dropLast(1)` would cut a surrogate
 * pair (an emoji, or any astral-plane character) in half and leave a lone
 * surrogate in the field. These tests pin the boundary calculation that keeps
 * deletions whole.
 */
class KeyInputTest {

    @Test
    fun `an ascii delete drops exactly the last character`() {
        assertEquals(4, FleetAccessibilityService.priorCodePointIndex("hello", 5))
        assertEquals("hell", "hello".substring(0, FleetAccessibilityService.priorCodePointIndex("hello", 5)))
    }

    @Test
    fun `an emoji is deleted whole, not cut in half`() {
        val s = "a\uD83D\uDE00b" // 'a', emoji, 'b'
        val cut = FleetAccessibilityService.priorCodePointIndex(s, s.length)
        // Deleting the trailing 'b' must remove exactly that one character
        // and leave the preceding surrogate pair intact.
        assertEquals("a\uD83D\uDE00", s.substring(0, cut))
    }

    @Test
    fun `an emoji at the end of the field is removed alone`() {
        val s = "\uD83D\uDE00b" // emoji, then a letter
        val cut = FleetAccessibilityService.priorCodePointIndex(s, s.length)
        assertEquals("\uD83D\uDE00", s.substring(0, cut))
    }

    @Test
    fun `an accented precomposed character is one code unit and deletes whole`() {
        val s = "héllo"
        val cut = FleetAccessibilityService.priorCodePointIndex(s, s.length)
        assertEquals("héll", s.substring(0, cut))
    }

    @Test
    fun `several deletions end at an empty field`() {
        var s = "x"
        while (s.isNotEmpty()) {
            val cut = FleetAccessibilityService.priorCodePointIndex(s, s.length)
            assert(cut <= s.length)
            s = s.substring(0, cut)
        }
        assertEquals("", s)
    }

    @Test
    fun `an empty field has nothing to delete`() {
        assertEquals(0, FleetAccessibilityService.priorCodePointIndex("", 0))
    }
}
