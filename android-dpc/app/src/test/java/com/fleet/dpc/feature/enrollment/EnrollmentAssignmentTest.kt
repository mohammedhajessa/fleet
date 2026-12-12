package com.fleet.dpc.feature.enrollment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnrollmentAssignmentTest {
    @Test
    fun trimsAndAcceptsHumanReadableNames() {
        assertEquals("Warehouse Tablet 7", EnrollmentAssignment.normalizeOrNull("  Warehouse Tablet 7  "))
        assertEquals("A-128", EnrollmentAssignment.normalizeOrNull("A-128"))
    }

    @Test
    fun rejectsBlankOverlongOrControlValues() {
        assertNull(EnrollmentAssignment.normalizeOrNull(null))
        assertNull(EnrollmentAssignment.normalizeOrNull("   "))
        assertNull(EnrollmentAssignment.normalizeOrNull("bad\nvalue"))
        assertNull(EnrollmentAssignment.normalizeOrNull("a".repeat(EnrollmentAssignment.MAX_LENGTH + 1)))
    }
}
