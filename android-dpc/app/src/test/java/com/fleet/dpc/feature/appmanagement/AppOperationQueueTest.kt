package com.fleet.dpc.feature.appmanagement

import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.heartbeat.Heartbeat
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppOperationQueueTest {
    private class Manual : Executor {
        val tasks = mutableListOf<Runnable>()
        override fun execute(task: Runnable) { tasks.add(task) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeAt(0).run() }
    }
    private fun payload() = JSONObject().put("package_name", "example.test").put("apk_url", "https://example.invalid/app.apk")
    private fun command(id: String, type: String = "install_app") = JSONObject().put("command_uuid", id)
        .put("command_type", type).put("payload", payload())

    private fun fixture(run: (File) -> Unit) {
        val directory = Files.createTempDirectory("app-jobs-test-").toFile()
        try { run(directory) } finally { directory.deleteRecursively() }
    }

    @Test fun admissionAndRepeatedDeliveryNeverExecuteOrAcknowledgeOnHeartbeatThread() = fixture { directory ->
        val worker = Manual()
        val calls = mutableListOf<String>()
        val queue = AppOperationQueue(directory, worker, { _, _, id -> calls.add(id) })
        val dispatcher = CommandDispatcher(defer = { type, p, id ->
            if (AppOperationQueue.handles(type)) { queue.submit(type, p, id); true } else false
        }) { _, _, _ -> error("install must not execute inline") }
        repeat(5) {
            assertEquals(0, dispatcher.execute(JSONArray().put(command("install"))).getJSONArray("results").length())
            assertEquals(0, queue.results().length())
        }
        assertTrue(calls.isEmpty())
        assertEquals(1, worker.tasks.size)
        worker.runAll()
        assertEquals(listOf("install"), calls)
        assertEquals("acknowledged", queue.results().getJSONObject(0).getString("status"))
    }

    @Test fun allAppOperationsAreSerialButNonAppCommandsRemainResponsive() = fixture { directory ->
        val worker = Manual(); val calls = mutableListOf<String>()
        val queue = AppOperationQueue(directory, worker, { type, _, _ -> calls.add(type) })
        val dispatcher = CommandDispatcher(defer = { type, p, id ->
            if (AppOperationQueue.handles(type)) { queue.submit(type, p, id); true } else false
        }) { type, _, _ -> calls.add(type) }
        val batch = JSONArray().put(command("1")).put(command("2", "update_app"))
            .put(command("3", "uninstall_app")).put(command("4", "lock"))
        val results = dispatcher.execute(batch).getJSONArray("results")
        assertEquals(listOf("lock"), calls)
        assertEquals("4", results.getJSONObject(0).getString("command_uuid"))
        worker.runAll()
        assertEquals(listOf("lock", "install_app", "update_app", "uninstall_app"), calls)
    }

    @Test fun completedOutboxSurvivesRestartAndRetriesWithoutReinstalling() = fixture { directory ->
        val worker = Manual(); var executions = 0
        val first = AppOperationQueue(directory, worker, { _, _, _ -> executions++ })
        first.submit("install_app", payload(), "1"); worker.runAll()
        val saved = first.results().toString()
        val restarted = AppOperationQueue(directory, worker, { _, _, _ -> error("must not reinstall") })
        repeat(3) {
            restarted.submit("install_app", payload(), "1")
            assertEquals(saved, restarted.results().toString())
        }
        assertTrue(worker.tasks.isEmpty())
        restarted.acknowledge(restarted.results())
        restarted.submit("install_app", payload(), "1")
        assertEquals(0, restarted.results().length())
        assertTrue(worker.tasks.isEmpty())
        assertEquals(1, executions)
    }

    @Test fun unstartedJournalJobResumesAfterProcessReplacementEvenWithoutRedelivery() = fixture { directory ->
        val neverRun = Manual(); val resumed = Manual(); var executions = 0
        AppOperationQueue(directory, neverRun, { _, _, _ -> error("old process") }).submit("install_app", payload(), "1")
        val queue = AppOperationQueue(directory, resumed, { _, _, _ -> executions++ })
        assertEquals(0, queue.results().length())
        resumed.runAll()
        assertEquals(1, executions)
        assertEquals("acknowledged", queue.results().getJSONObject(0).getString("status"))
    }

    @Test fun changedEnrollmentCancelsOldWorkAndCannotSendOldResults() = fixture { directory ->
        var valid = true
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> error("old enrollment") }, current = { valid })
        queue.submit("install_app", payload(), "1")
        valid = false
        worker.runAll()
        assertThrows(IllegalStateException::class.java) { queue.submit("install_app", payload(), "2") }
        assertEquals(0, queue.results().length())
    }

    @Test fun differentPayloadUnderSameUuidIsRejectedButJsonKeyOrderIsNotAnIdentityChange() = fixture { directory ->
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> })
        queue.submit("install_app", payload(), "1")
        queue.submit("install_app", JSONObject().put("apk_url", "https://example.invalid/app.apk").put("package_name", "example.test"), "1")
        assertEquals(1, worker.tasks.size)
        assertThrows(IllegalStateException::class.java) {
            queue.submit("install_app", payload().put("package_name", "other.app"), "1")
        }
    }

    @Test fun pendingQueueIsBoundedAndOnlyAcknowledgedResultsMayBeEvicted() = fixture { directory ->
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> })
        repeat(AppOperationQueue.MAX_PENDING) { queue.submit("install_app", payload(), "$it") }
        assertThrows(IllegalStateException::class.java) { queue.submit("install_app", payload(), "overflow") }
        worker.runAll()
        assertEquals(AppOperationQueue.MAX_PENDING, queue.results().length())
        assertThrows(IllegalStateException::class.java) { queue.submit("install_app", payload(), "still-full") }
        queue.acknowledge(queue.results())
        queue.submit("install_app", payload(), "new")
        assertEquals(1, worker.tasks.size)
    }

    @Test fun deniedInstallAndNetworkErrorsAreTerminalHonestAndDoNotLeakCredentials() = fixture { directory ->
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, id ->
            if (id == "1") throw AppOperationFailure("Not enough free storage")
            else throw java.io.IOException("https://secret.example/token?secret=do-not-print")
        })
        queue.submit("install_app", payload(), "1"); queue.submit("install_app", payload(), "2"); worker.runAll()
        val results = queue.results()
        assertEquals("error", results.getJSONObject(0).getString("status"))
        assertEquals("Not enough free storage", results.getJSONObject(0).getString("error_message"))
        assertFalse(results.toString().contains("do-not-print"))
        assertFalse(results.toString().contains("secret.example"))
    }

    @Test fun rejectedWorkerNeverLeavesAJobThatCanInstallAfterReportingAnError() = fixture { directory ->
        val queue = AppOperationQueue(directory, Executor { throw java.util.concurrent.RejectedExecutionException() }, { _, _, _ -> error("must not execute") })
        queue.submit("install_app", payload(), "1")
        val result = queue.results().getJSONObject(0)
        assertEquals("error", result.getString("status"))
        assertEquals("AppWorkerUnavailable", result.getString("error_code"))
    }

    @Test fun failedResultPostRetainsOutboxWhileSuccessfulPostAcknowledgesIt() = fixture { directory ->
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> })
        queue.submit("install_app", payload(), "1"); worker.runAll()
        fun post(fail: Boolean) = Heartbeat.reportResults(null, JSONArray(), "device", "secret", { error("none") }, {
            assertEquals("acknowledged", it.getJSONArray("results").getJSONObject(0).getString("status"))
            if (fail) throw java.io.IOException("lost reply")
        }, { error("no wipe") }, queue::results, queue::acknowledge)
        assertThrows(java.io.IOException::class.java) { post(true) }
        assertEquals(1, queue.results().length())
        assertEquals(1, post(false))
        assertEquals(0, queue.results().length())
    }

    @Test fun wrongAcknowledgementCannotEraseASavedInstallOutcome() = fixture { directory ->
        val worker = Manual(); val queue = AppOperationQueue(directory, worker, { _, _, _ -> })
        queue.submit("install_app", payload(), "1"); worker.runAll()
        queue.acknowledge(JSONArray().put(JSONObject().put("command_uuid", "1").put("status", "error")))
        assertEquals(1, queue.results().length())
    }

    @Test fun slowInstallationDoesNotHoldUpHeartbeatResultCycleOrOtherCommands() = fixture { directory ->
        val started = CountDownLatch(1); val finish = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val queue = AppOperationQueue(directory, executor, { _, _, _ -> started.countDown(); check(finish.await(10, TimeUnit.SECONDS)) })
            val dispatcher = CommandDispatcher(defer = { type, p, id ->
                if (AppOperationQueue.handles(type)) { queue.submit(type, p, id); true } else false
            }) { _, _, _ -> }
            val commands = JSONArray().put(command("1"))
            val bodies = mutableListOf<JSONObject>()
            assertEquals(0, Heartbeat.reportResults(commands, JSONArray(), "d", "s", dispatcher::execute,
                bodies::add, {}, queue::results, queue::acknowledge))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(5) {
                assertEquals(0, Heartbeat.reportResults(commands, JSONArray(), "d", "s", dispatcher::execute,
                    bodies::add, {}, queue::results, queue::acknowledge))
                assertTrue(bodies.isEmpty())
            }
            val lock = dispatcher.execute(JSONArray().put(command("2", "lock"))).getJSONArray("results")
            assertEquals("acknowledged", lock.getJSONObject(0).getString("status"))
        } finally {
            finish.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test fun callbackBeforeWaitDoesNotLoseSuccessfulPackageInstallerResult() {
        val signal = AppInstaller.InstallSignal()
        signal.status = android.content.pm.PackageInstaller.STATUS_SUCCESS
        signal.latch.countDown()
        assertEquals(android.content.pm.PackageInstaller.STATUS_SUCCESS, signal.await(1, 1))
    }

    @Test fun pendingUserActionAndTimeoutAreNeverReportedAsInstalled() {
        val pending = AppInstaller.InstallSignal().apply { userActionRequested = true }
        assertEquals(android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION, pending.await(1, 1))
        val failed = AppInstaller.InstallSignal()
        assertEquals(android.content.pm.PackageInstaller.STATUS_FAILURE, failed.await(1, 1))
    }

    @Test fun completedOldEnrollmentCannotPublishOrEraseResultsAfterIdentityChange() = fixture { directory ->
        var valid = true
        val worker = Manual()
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> }, current = { valid })
        queue.submit("install_app", payload(), "1"); worker.runAll()
        val completed = queue.results()
        valid = false
        assertEquals(0, queue.results().length())
        queue.acknowledge(completed)
        valid = true
        assertEquals(1, queue.results().length())
    }

    @Test fun completedCacheIsBoundedAndPrunesOnlyItsOwnAcknowledgedRecords() = fixture { directory ->
        File(directory, "unrelated-note.txt").writeText("preserve")
        val worker = Manual(); var calls = 0
        val queue = AppOperationQueue(directory, worker, { _, _, _ -> calls++ })
        repeat(150) {
            queue.submit("install_app", payload(), "$it"); worker.runAll()
            queue.acknowledge(queue.results())
        }
        queue.results()
        assertEquals(128, directory.listFiles()!!.count { it.extension == "json" })
        assertEquals("preserve", File(directory, "unrelated-note.txt").readText())
        val records = directory.listFiles()!!.filter { it.extension == "json" }.map { JSONObject(it.readText()) }
        assertTrue(records.all { it.getBoolean("reported") && !it.has("payload") })
        queue.submit("install_app", payload(), "149")
        assertTrue(worker.tasks.isEmpty())
        assertEquals(150, calls)
    }

    @Test fun invalidOrUnboundedAdmissionCannotCreateWork() = fixture { directory ->
        val worker = Manual(); val queue = AppOperationQueue(directory, worker, { _, _, _ -> })
        assertThrows(IllegalArgumentException::class.java) { queue.submit("install_app", payload(), "") }
        assertThrows(IllegalArgumentException::class.java) { queue.submit("wipe", payload(), "1") }
        assertThrows(IllegalArgumentException::class.java) { queue.submit("install_app", payload().put("large", "a".repeat(70_000)), "1") }
        assertTrue(worker.tasks.isEmpty())
    }

    @Test fun androidInstallFailureDiagnosticsDoNotEchoUntrustedMessages() {
        assertEquals("INSTALL_FAILED_NO_MATCHING_ABIS", AppInstaller.installFailureCode(
            "INSTALL_FAILED_NO_MATCHING_ABIS: private-device-path https://secret.invalid"))
        assertEquals("INSTALL_PARSE_FAILED_BAD_MANIFEST", AppInstaller.installFailureCode("INSTALL_PARSE_FAILED_BAD_MANIFEST"))
        assertNull(AppInstaller.installFailureCode("https://secret.invalid/token"))
    }

    @Test fun runtimeWiringUsesDeferredWorkerAndNeverPreAcknowledgesASelfInstall() {
        fun source(name: String) = listOf(File("src/main/java/com/fleet/dpc/feature/$name.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/$name.kt")).first { it.isFile }.readText()
        val command = source("commands/CommandExecutor")
        assertTrue(command.contains("AppOperationQueue.handles(type)"))
        assertTrue(command.contains(".submit(type, payload, uuid)"))
        assertFalse(command.contains("reportAckBeforeSelfInstall"))
        assertTrue(command.contains("if (matchesInstalled(previousPackage))"))
        assertTrue(command.contains("apkFile.delete()"))
        val heartbeat = source("heartbeat/Heartbeat")
        assertTrue(heartbeat.contains("val appOutbox = CommandExecutor.appResultOutbox(context)"))
        assertTrue(heartbeat.contains("appOutbox?.acknowledge(results)"))
    }
}
