package com.fleet.dpc

import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.notifications.NotificationDismissOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dismissal command's reporting, tested without a live listener.
 *
 * The wording matters more than it looks. An administrator pressing "Dismiss on
 * device" is asking whether the tablet is now clear. Reporting success for a
 * notification that expired an hour ago would answer that question wrongly, which
 * is worse than reporting a failure the administrator can act on.
 */
class DismissNotificationTest {

    @Test
    fun aCancellationIsReportedAsSuccess() {
        assertNull(CommandExecutor.dismissalFailure(NotificationDismissOutcome.CANCELLED))
    }

    @Test
    fun anAlreadyGoneNotificationIsNotReportedAsSuccess() {
        val message = CommandExecutor.dismissalFailure(NotificationDismissOutcome.NOT_FOUND)

        assertNotNull(
            "a notification that was already gone must not claim it was dismissed",
            message,
        )
        assertTrue(message!!.contains("no longer active"))
    }

    @Test
    fun missingNotificationAccessNamesWhereToFixIt() {
        val message = CommandExecutor.dismissalFailure(NotificationDismissOutcome.ACCESS_NOT_GRANTED)

        assertNotNull(message)
        assertTrue(
            "the message must tell the administrator notification access is the problem",
            message!!.contains("notification access is not enabled"),
        )
        assertTrue(
            "the message must say where to enable it",
            message.contains("Notification access"),
        )
    }

    @Test
    fun everyOutcomeIsAccountedFor() {
        // A new Outcome added to the listener without a mapping here would silently
        // become a success, because a null failure means success. This forces the
        // new case to be spelled out.
        val mapped = NotificationDismissOutcome.entries.map { CommandExecutor.dismissalFailure(it) }
        assertEquals(NotificationDismissOutcome.entries.size, mapped.size)

        val successes = mapped.count { it == null }
        assertEquals(
            "exactly one outcome may be treated as success; " +
                NotificationDismissOutcome.entries.toString() + " -> " + mapped.toString(),
            1,
            successes,
        )
    }
}
