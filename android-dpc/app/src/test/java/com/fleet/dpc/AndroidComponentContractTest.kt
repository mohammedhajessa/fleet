package com.fleet.dpc

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Checks the source manifest contract; an installed-device owner check is still required. */
class AndroidComponentContractTest {
    private val android = "http://schemas.android.com/apk/res/android"

    private fun sourceFile(path: String): File = listOf(
        File("src/main/$path"),
        File("app/src/main/$path"),
    ).firstOrNull { it.isFile } ?: error("missing source file src/main/$path")

    private fun element(path: String): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(sourceFile(path)).documentElement

    private fun Element.attr(name: String) = getAttributeNS(android, name)

    private fun Element.children(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.component(name: String): Element =
        children("activity").plus(children("receiver")).plus(children("service"))
            .single { it.attr("name") == name }

    private fun Element.actions(): Set<String> = children("action").map { it.attr("name") }.toSet()

    @Test
    fun `manifest classes are implemented in their feature packages with no root Kotlin`() {
        val root = listOf(File("src/main/java/com/fleet/dpc"),
            File("app/src/main/java/com/fleet/dpc")).first { it.isDirectory }
        assertTrue(root.listFiles().orEmpty().none { it.isFile && it.extension == "kt" })
        val app = element("AndroidManifest.xml").children("application").single()
        for (component in listOf("activity", "receiver", "service").flatMap { app.children(it) }) {
            val suffix = component.attr("name")
            assertTrue("component is outside a feature: $suffix", suffix.startsWith(".feature."))
            val className = suffix.removePrefix(".").substringBefore('$')
            val sourceClass = if (className.endsWith(".HeartbeatAlarmReceiver") ||
                className.endsWith(".BootReceiver")) className.substringBeforeLast('.') + ".Receivers"
            else className
            val file = File(root, "${sourceClass.replace('.', '/')}.kt")
            assertTrue("missing manifest implementation: $file", file.isFile)
            assertTrue("wrong declared package: $file",
                file.readText().startsWith("package com.fleet.dpc.${className.substringBeforeLast('.')}\n"))
            val declaredName = if ('$' in suffix) suffix.substringAfterLast('$')
                else className.substringAfterLast('.')
            assertTrue("missing declared component class: $file",
                file.readText().contains("class $declaredName "))
        }
    }

    @Test
    fun `application id stays fixed while all components move to feature packages`() {
        assertEquals("com.fleet.dpc", BuildConfig.APPLICATION_ID)
        val app = element("AndroidManifest.xml").children("application").single()
        val components = listOf("activity", "receiver", "service").flatMap { tag ->
            app.children(tag).map { tag to it.attr("name") }
        }.toSet()
        assertEquals(setOf(
            "activity" to ".feature.main.MainActivity",
            "activity" to ".feature.enrollment.ProvisioningModeActivity",
            "activity" to ".feature.devicepolicy.PolicyComplianceActivity",
            "activity" to ".feature.remotecontrol.KeyguardDismissActivity",
            "receiver" to ".feature.devicepolicy.FleetDeviceAdminReceiver",
            "receiver" to ".feature.heartbeat.HeartbeatAlarmReceiver",
            "receiver" to ".feature.appmanagement.AppInstaller\$StatusReceiver",
            "receiver" to ".feature.heartbeat.BootReceiver",
            "service" to ".feature.notifications.NotificationMonitor",
            "service" to ".feature.remotecontrol.FleetAccessibilityService",
            "service" to ".feature.enrollment.EnrollmentService",
            "service" to ".feature.heartbeat.HeartbeatService",
        ), components)
        assertEquals("false", app.attr("allowBackup"))
        assertEquals("false", app.attr("usesCleartextTraffic"))
    }

    @Test
    fun `device owner and provisioning components retain platform binding`() {
        val app = element("AndroidManifest.xml").children("application").single()
        val admin = app.component(".feature.devicepolicy.FleetDeviceAdminReceiver")
        assertEquals("true", admin.attr("exported"))
        assertEquals("android.permission.BIND_DEVICE_ADMIN", admin.attr("permission"))
        assertEquals("@xml/device_admin", admin.children("meta-data")
            .single { it.attr("name") == "android.app.device_admin" }.attr("resource"))
        assertEquals(setOf("android.app.action.DEVICE_ADMIN_ENABLED",
            "android.app.action.PROFILE_PROVISIONING_COMPLETE"), admin.actions())
        for ((name, action) in listOf(
            ".feature.enrollment.ProvisioningModeActivity" to "android.app.action.GET_PROVISIONING_MODE",
            ".feature.devicepolicy.PolicyComplianceActivity" to "android.app.action.ADMIN_POLICY_COMPLIANCE",
        )) {
            val activity = app.component(name)
            assertEquals("true", activity.attr("exported"))
            assertEquals("android.permission.BIND_DEVICE_ADMIN", activity.attr("permission"))
            assertTrue(action in activity.actions())
        }
        val policies = element("res/xml/device_admin.xml").children("uses-policies").single()
        assertEquals(setOf("force-lock", "wipe-data", "reset-password", "limit-password"),
            (0 until policies.childNodes.length).mapNotNull { index ->
                (policies.childNodes.item(index) as? Element)?.tagName
            }.toSet())
    }

    @Test
    fun `deep links and background service wiring remain declared`() {
        val app = element("AndroidManifest.xml").children("application").single()
        val main = app.component(".feature.main.MainActivity")
        assertEquals("true", main.attr("exported"))
        val links = main.children("data").map { data ->
            Triple(data.attr("scheme"), data.attr("host"), data.attr("pathPrefix"))
        }.toSet()
        assertEquals(setOf(
            Triple("fleetdpc", "enroll", ""),
            Triple("fleetdpc", "config", "/update"),
        ), links)
        assertTrue(main.actions().contains("android.intent.action.VIEW"))
        assertTrue(main.children("category").any { it.attr("name") == "android.intent.category.BROWSABLE" })

        val accessibility = app.component(".feature.remotecontrol.FleetAccessibilityService")
        assertEquals("false", accessibility.attr("exported"))
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", accessibility.attr("permission"))
        assertEquals("@xml/fleet_accessibility_service", accessibility.children("meta-data")
            .single { it.attr("name") == "android.accessibilityservice" }.attr("resource"))
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            app.component(".feature.notifications.NotificationMonitor").attr("permission"))
        assertEquals("dataSync|specialUse", app.component(".feature.heartbeat.HeartbeatService").attr("foregroundServiceType"))
        for (name in listOf(".feature.heartbeat.HeartbeatAlarmReceiver", ".feature.heartbeat.BootReceiver", ".feature.appmanagement.AppInstaller\$StatusReceiver")) {
            assertEquals("false", app.component(name).attr("exported"))
        }
        assertEquals(setOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"),
            app.component(".feature.heartbeat.BootReceiver").actions())
        assertFalse(app.component(".feature.remotecontrol.KeyguardDismissActivity").attr("exported").toBoolean())
    }
}
