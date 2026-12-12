package com.fleet.dpc.feature.devicepolicy

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ResetAppPreferencesDialogTest {
    private val settings = "com.android.settings"
    private val trusted = setOf(settings)
    private val active = ResetGuardPolicy(true, true, true, true, true)
    private val message = "This will reset all preferences for:\n" +
        "Disabled apps\nDisabled app notifications\nDefault applications for actions\n" +
        "Background data restrictions for apps\nAny permission restrictions\nBattery usage settings\n" +
        "You will not lose any app data."

    private fun dialog() = ResetDialogWindow(settings, 7, listOf(
        ResetDialogNode(settings, "android:id/alertTitle", "Reset app preferences?"),
        ResetDialogNode(settings, "android:id/message", message),
        ResetDialogNode(settings, "android:id/button1", "Reset apps", clickable = true),
        ResetDialogNode(settings, "android:id/button2", "Cancel", clickable = true),
    ))

    private fun change(index: Int, transform: (ResetDialogNode) -> ResetDialogNode): ResetDialogWindow =
        dialog().let { window -> window.copy(nodes = window.nodes.mapIndexed { i, node -> if (i == index) transform(node) else node }) }

    @Test fun recognizesReportedOnePlusEnglishConfirmationAndReturnsOnlyCancel() {
        assertEquals(3, ResetAppPreferencesDialog.cancelIndex(dialog(), trusted))
    }

    @Test fun recognizesStandardShortDescriptionAndKnownPositiveLabels() {
        for (positive in listOf("Reset", "Reset apps", "Reset app preferences")) {
            val window = dialog().copy(nodes = listOf(
                dialog().nodes[0].copy(text = "Reset app preferences"),
                dialog().nodes[1].copy(text = "Reset all preferences for disabled apps, disabled app notifications, default apps and permission restrictions."),
                dialog().nodes[2].copy(text = positive), dialog().nodes[3],
            ))
            assertEquals(3, ResetAppPreferencesDialog.cancelIndex(window, trusted))
        }
    }

    @Test fun supportsOplusResourceProvidersWithoutTrustingOtherApplicationWindows() {
        for (provider in listOf("android", settings, "oplus", "com.oplus", "com.oneplus")) {
            val window = dialog().let { it.copy(nodes = it.nodes.map { node ->
                node.copy(viewId = node.viewId!!.replace("android:id/", "$provider:id/"))
            }) }
            assertEquals(3, ResetAppPreferencesDialog.cancelIndex(window, trusted))
        }
    }

    @Test fun normalizationIsLocaleIndependentAndToleratesFormattingOnly() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val window = change(0) { it.copy(text = "  RESET\nAPP   PREFERENCES？ ") }
            assertEquals(3, ResetAppPreferencesDialog.cancelIndex(window, trusted))
        } finally { Locale.setDefault(previous) }
    }

    @Test fun titleOrSettingsSearchResultAloneIsNotAConfirmation() {
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = listOf(dialog().nodes[0])), trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(change(0) { it.copy(viewId = "android:id/title") }, trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(change(0) { it.copy(viewId = null) }, trusted))
    }

    @Test fun ordinaryResetDashboardAndOtherSettingsPagesAreLeftAlone() {
        for (title in listOf("Reset options", "Reset all settings", "Reset network settings", "Erase all data (factory reset)",
                "Wi-Fi", "App preferences", "Permissions", "Battery usage", "Reset enrollment", "Uninstall Fleet")) {
            assertNull(title, ResetAppPreferencesDialog.cancelIndex(change(0) { it.copy(text = title) }, trusted))
        }
    }

    @Test fun exactTitleDoesNotMatchAdditionalWordsOrOtherLanguages() {
        for (title in listOf("Do not reset app preferences", "Reset app preferences for Fleet", "Réinitialiser les préférences", "إعادة ضبط تفضيلات التطبيقات")) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(0) { it.copy(text = title) }, trusted))
        }
    }

    @Test fun unrelatedOrIncompleteMessagesAreLeftAlone() {
        for (text in listOf("Reset Wi-Fi, mobile data and Bluetooth", "This will erase all data", "Reset all preferences",
                "Disabled apps and notifications", "Reset all preferences for default applications and permission restrictions")) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(1) { it.copy(text = text) }, trusted))
        }
    }

    @Test fun unknownMessageOrTitleResourceIsNotGuessedFromTheWords() {
        for (index in listOf(0, 1)) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(viewId = "com.unknown:id/" + it.viewId!!.substringAfterLast('/')) }, trusted))
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(text = null) }, trusted))
        }
    }

    @Test fun neverTouchesOtherAppsEvenWhenTheyCopyTheExactDialog() {
        val other = "com.example.lookalike"
        val window = dialog().let { it.copy(packageName = other, nodes = it.nodes.map { node -> node.copy(packageName = other) }) }
        assertNull(ResetAppPreferencesDialog.cancelIndex(window, trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog(), emptySet()))
    }

    @Test fun nodesFromOtherPackagesCannotCompleteADialog() {
        for (index in dialog().nodes.indices) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(packageName = "com.example.lookalike") }, trusted))
        }
    }

    @Test fun hiddenOrDisabledOrNonClickableControlsAreNotUsed() {
        for (index in dialog().nodes.indices) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(visible = false) }, trusted))
        }
        for (index in listOf(2, 3)) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(enabled = false) }, trusted))
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(index) { it.copy(clickable = false) }, trusted))
        }
    }

    @Test fun requiresUniqueSafeCancelAndWillNotClickTheResetControl() {
        assertNull(ResetAppPreferencesDialog.cancelIndex(change(3) { it.copy(text = "Reset apps") }, trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(change(3) { it.copy(viewId = "android:id/button1") }, trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = dialog().nodes.dropLast(1)), trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = dialog().nodes + dialog().nodes[3]), trusted))
    }

    @Test fun positiveControlMustBeRecognizedButIsNeverReturned() {
        for (text in listOf("Erase everything", "OK", "Install", "Cancel")) {
            assertNull(ResetAppPreferencesDialog.cancelIndex(change(2) { it.copy(text = text) }, trusted))
        }
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = dialog().nodes + dialog().nodes[2]), trusted))
    }

    @Test fun ambiguousTitlesAndWindowsAreIgnored() {
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = dialog().nodes + dialog().nodes[0]), trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(windowId = -1), trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(complete = false), trusted))
    }

    @Test fun oversizedSnapshotsAndTextsCannotTriggerActions() {
        val fillers = List(ResetAppPreferencesDialog.MAX_NODES) { ResetDialogNode(settings, null, "text") }
        assertNull(ResetAppPreferencesDialog.cancelIndex(dialog().copy(nodes = dialog().nodes + fillers), trusted))
        assertNull(ResetAppPreferencesDialog.cancelIndex(change(1) { it.copy(text = message + "x".repeat(ResetAppPreferencesDialog.MAX_TEXT_LENGTH)) }, trusted))
    }

    @Test fun invalidAuthorityAndReadBackCombinationsNeverAct() {
        for (enrolled in listOf(false, true)) for (owner in listOf(false, true))
            for (requested in listOf(null, false, true)) for (own in listOf(false, true)) for (effective in listOf(false, true)) {
                var calls = 0
                val policy = ResetGuardPolicy(enrolled, owner, requested, own, effective)
                val result = ResetDialogGuard().requestCancellation(policy, dialog(), trusted, 1000) { calls++; true }
                val allowed = enrolled && owner && requested == true && own && effective
                assertEquals(allowed, result)
                assertEquals(if (allowed) 1 else 0, calls)
            }
    }

    @Test fun callbackReceivesOnlyTheNegativeControlIndex() {
        val indexes = mutableListOf<Int>()
        assertTrue(ResetDialogGuard().requestCancellation(active, dialog(), trusted, 0) { indexes.add(it); true })
        assertEquals(listOf(3), indexes)
    }

    @Test fun noCallbackForAnUnrecognizedDialog() {
        assertFalse(ResetDialogGuard().requestCancellation(active, change(0) { it.copy(text = "Reset network settings") }, trusted, 0) {
            fail("unrecognized dialog must never trigger an action"); true
        })
    }

    @Test fun cancellationFailureIsNotReportedAsSuccess() {
        assertFalse(ResetDialogGuard().requestCancellation(active, dialog(), trusted, 0) { false })
    }

    @Test fun failedAndSuccessfulAttemptsAreBothBoundedButLaterRetryIsAllowed() {
        for (success in listOf(false, true)) {
            val guard = ResetDialogGuard()
            var calls = 0
            guard.requestCancellation(active, dialog(), trusted, 1000) { calls++; success }
            assertFalse(guard.requestCancellation(active, dialog(), trusted, 1499) { calls++; success })
            guard.requestCancellation(active, dialog(), trusted, 1500) { calls++; success }
            assertEquals(2, calls)
        }
    }

    @Test fun policyRemovalOrOwnerLossStopsActionsEvenAfterEarlierCancellation() {
        for (disabled in listOf(active.copy(requested = false), active.copy(requested = null), active.copy(deviceOwner = false),
                active.copy(enrolled = false), active.copy(ownRestriction = false), active.copy(effectiveRestriction = false))) {
            val guard = ResetDialogGuard()
            assertTrue(guard.requestCancellation(active, dialog(), trusted, 0) { true })
            assertFalse(guard.requestCancellation(disabled, dialog(), trusted, 1000) { fail("disabled guard acted"); true })
        }
    }

    @Test fun aNewWindowIsNotSuppressedByAnotherWindowsCooldown() {
        val guard = ResetDialogGuard()
        assertTrue(guard.requestCancellation(active, dialog(), trusted, 0) { true })
        assertTrue(guard.requestCancellation(active, dialog().copy(windowId = 8), trusted, 1) { true })
    }

    @Test fun monotonicClockResetDoesNotPermanentlyDisableTheGuard() {
        val guard = ResetDialogGuard()
        assertTrue(guard.requestCancellation(active, dialog(), trusted, 1000) { true })
        assertTrue(guard.requestCancellation(active, dialog(), trusted, 0) { true })
    }
}
