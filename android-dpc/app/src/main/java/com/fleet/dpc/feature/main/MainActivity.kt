package com.fleet.dpc.feature.main

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import android.os.UserManager
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.fleet.dpc.BuildConfig
import com.fleet.dpc.R
import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.configuration.ConfigApplier
import com.fleet.dpc.feature.configuration.ConfigUpdate
import com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver
import com.fleet.dpc.feature.devicepolicy.adminComponent
import com.fleet.dpc.feature.devicepolicy.isDeviceOwner
import com.fleet.dpc.feature.enrollment.EnrollmentAssignment
import com.fleet.dpc.feature.enrollment.EnrollmentWorker
import com.fleet.dpc.feature.heartbeat.Heartbeat
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler
import com.fleet.dpc.feature.heartbeat.HeartbeatService
import com.fleet.dpc.feature.main.CatalogPresentation
import com.fleet.dpc.feature.main.CatalogPresentation.AppStatus
import com.fleet.dpc.feature.monitoring.HeartbeatLink
import com.fleet.dpc.feature.monitoring.heartbeatLink
import org.json.JSONArray
import org.json.JSONObject

/** Hosts device enrollment, management status, and the managed app catalog. */
class MainActivity : Activity() {

    private val TAG = "FleetDpc"

    private lateinit var serverEdit: EditText
    private lateinit var tokenEdit: EditText
    private lateinit var assignmentEdit: EditText
    private lateinit var trustedEnrollmentButton: Button
    private lateinit var keyRecoveryButton: Button
    private lateinit var keyRotationButton: Button
    private lateinit var resetButton: Button
    private lateinit var statusText: TextView
    private lateinit var setupSection: View
    private lateinit var successSection: View
    private lateinit var catalogSection: View
    private lateinit var catalogContainer: LinearLayout
    private lateinit var catalogLoading: ProgressBar
    private lateinit var emptyCatalog: TextView
    private lateinit var refreshButton: Button

    /**
     * The server URL last known to this device, used to pre-fill the enrollment
     * form after Fleet deletes the host.
     *
     * Held in memory as well as in preferences because [DpcConfig.clearEnrollment]
     * runs on the heartbeat thread; reading the surviving value back out of
     * preferences at the moment the form is shown is what keeps the field from
     * coming back blank.
     */
    private var lastKnownServerUrl: String? = null

    private var unenrolledReceiver: BroadcastReceiver? = null

    /** Re-renders the enrollment state while the screen is visible. */
    private val uiTick = Handler(Looper.getMainLooper())

    private lateinit var searchEdit: EditText
    private var catalogRequestInFlight = false

    // Set right after provisioning returns, so the personal-side app shows the
    // success state even before the OS reflects the new profile.
    private var justProvisioned = false
    private var provisionFailed = false
    private var searchQuery = ""
    private var headerTapCount = 0
    private var lastHeaderTapAt = 0L
    private val sections = mutableListOf<CatalogSection>()

    private class CatalogSection(val root: View) {
        val cards = mutableListOf<AppCard>()
    }

    private class AppCard(val root: View, val search: String)

    // Views shown under a card while its APK downloads and installs.
    private class DownloadProgress(val container: View, val bar: ProgressBar, val percent: TextView)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        serverEdit = findViewById(R.id.serverUrl)
        tokenEdit = findViewById(R.id.token)
        assignmentEdit = findViewById(R.id.assignmentTo)
        trustedEnrollmentButton = findViewById(R.id.btnTrustedEnrollment)
        keyRecoveryButton = findViewById(R.id.btnKeyRecovery)
        keyRotationButton = findViewById(R.id.btnKeyRotation)
        resetButton = findViewById(R.id.btnReset)
        statusText = findViewById(R.id.status)
        setupSection = findViewById(R.id.setupSection)
        successSection = findViewById(R.id.successSection)
        catalogSection = findViewById(R.id.catalogSection)
        catalogContainer = findViewById(R.id.catalogContainer)
        catalogLoading = findViewById(R.id.catalogLoading)
        emptyCatalog = findViewById(R.id.emptyCatalog)
        refreshButton = findViewById(R.id.btnRefresh)
        searchEdit = findViewById(R.id.searchApps)
        findViewById<TextView>(R.id.kioskAvailabilityNote).visibility = View.GONE
        findViewById<View>(R.id.headerBrand).setOnClickListener { onHeaderTapped() }

        findViewById<Button>(R.id.btnPersonal).setOnClickListener { startPersonal() }
        findViewById<Button>(R.id.btnCompany).setOnClickListener { startCompany() }
        trustedEnrollmentButton.setOnClickListener { openTrustedEnrollment() }
        keyRecoveryButton.setOnClickListener { openTrustedEnrollment(recovery = true) }
        keyRotationButton.setOnClickListener { rotateReportingKey() }
        resetButton.setOnClickListener { confirmResetEnrollment() }
        refreshButton.setOnClickListener { loadCatalog() }
        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                searchQuery = CatalogPresentation.normalizeQuery(s)
                applySearch()
            }
        })

        lastKnownServerUrl = DpcConfig.serverUrl(this)
        refreshUi()
        updateButtonLabels()
        requestTelemetryPermissionsIfManaged()
        handleEnrollmentLink(intent)
        handleConfigLink(intent)
        registerUnenrolledReceiver()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleEnrollmentLink(intent)
        handleConfigLink(intent)
    }

    override fun onResume() {
        super.onResume()
        // A host deleted while the app was closed leaves the stored enrollment
        // stale until a heartbeat lands, so refresh before deciding what to show.
        DpcConfig.serverUrl(this)?.let { lastKnownServerUrl = it }
        refreshUi()
        updateButtonLabels()
        if (isManaged()) {
            if (DpcConfig.keyRecoveryInProgress(this)) resumeKeyRecovery() else {
                HeartbeatScheduler.startReporting(this)
                loadCatalog()
            }
        } else if (isWorkSide() && DpcConfig.hasPendingTrustedEnrollment(this)) {
            EnrollmentWorker.resumeTrustedEnrollment(applicationContext) {
                runOnUiThread { if (!isFinishing && !isDestroyed) refreshUi() }
            }
        }
        startUiTicking()
    }

    override fun onPause() {
        stopUiTicking()
        super.onPause()
    }

    override fun onDestroy() {
        unenrolledReceiver?.let {
            runCatching { unregisterReceiver(it) }
        }
        unenrolledReceiver = null
        super.onDestroy()
    }

    /**
     * Re-evaluates the enrollment state while the screen is open.
     *
     * Without this the status line is a snapshot from the moment the activity was
     * created. That is what produced a screen reading "this device has never
     * reported to Fleet" on a device that had enrolled successfully thirty seconds
     * earlier and was heartbeating normally: the text was true when drawn and
     * wrong within a heartbeat, and nothing ever looked again.
     *
     * Two seconds is well inside the heartbeat interval, so the screen converges
     * on the truth quickly without polling anything over the network -- it only
     * re-reads local state that the heartbeat is already updating.
     */
    private fun startUiTicking() {
        uiTick.removeCallbacks(uiTickRunnable)
        uiTick.post(uiTickRunnable)
    }

    private fun stopUiTicking() {
        uiTick.removeCallbacks(uiTickRunnable)
    }

    private val uiTickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshUi()
            uiTick.postDelayed(this, UI_TICK_INTERVAL_MS)
        }
    }

    /**
     * Returns the screen to the enrollment form the moment Fleet stops accepting
     * this device.
     *
     * The heartbeat runs on its own executor, so without this the credential clear
     * would only become visible the next time the activity happened to resume.
     * An administrator who deletes a host and looks back at the tablet would
     * otherwise be told the device is still connected.
     */
    private fun registerUnenrolledReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val code = intent?.getIntExtra(HeartbeatService.EXTRA_HTTP_CODE, 0) ?: 0
                Log.w(TAG, "unenrolled broadcast received (HTTP $code); returning to enrollment")
                runOnUiThread {
                    clearEnrollmentInputs()
                    refreshUi(unenrolledStatus = code)
                    updateButtonLabels()
                }
            }
        }
        val filter = IntentFilter(HeartbeatService.ACTION_UNENROLLED)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        unenrolledReceiver = receiver
    }

    // Inside a managed work profile the primary button must connect with the
    // credentials in the form, not attempt to provision a second profile.
    private val personalButton: Button
        get() = findViewById<Button>(R.id.btnPersonal)

    private fun updateButtonLabels() {
        personalButton.text =
            getString(if (isProfileOwnerComponent()) R.string.connect_to_fleet else R.string.enroll_work_profile)
    }

    /**
     * Renders whichever state the device is actually in.
     *
     * [unenrolledStatus] is the HTTP status that made Fleet drop this device, or 0
     * when the enrollment form is being shown for any other reason. It only
     * changes the wording: the form itself is the same either way, because an
     * administrator who removed the host and one who is enrolling a brand new
     * device both need to supply a token.
     */
    private fun refreshUi(unenrolledStatus: Int = 0) {
        val workSide = isWorkSide()
        val link = currentLink()
        val stored = DpcConfig.isEnrolled(this)
        trustedEnrollmentButton.visibility = if (workSide && !stored) View.VISIBLE else View.GONE

        // The enrollment form is shown for exactly one reason: Fleet answered a
        // request this device actually made and said it no longer knows the device.
        // That is the server speaking. Silence is not the server speaking.
        //
        // Silence used to be treated the same way, which is what produced the
        // "dashboard says enrolled, app says enroll me" state. The tolerance was
        // two minutes, and Android does not deliver a background heartbeat on a
        // two-minute promise -- so a healthy device lost its whole management
        // screen minutes after every time the app was closed, and the only thing
        // on offer was a token field. Taking that field re-enrolled the device,
        // minted a *new* host, and abandoned the old one still holding it. Repeating
        // that is how a single tablet accumulated host after host and why its
        // commands never appeared: they were queued against hosts it had stopped
        // reporting from.
        val rejectedByServer = unenrolledStatus != 0
        val managed = stored && workSide && !rejectedByServer
        catalogSection.visibility = if (managed) View.VISIBLE else View.GONE
        keyRecoveryButton.visibility = View.GONE
        keyRotationButton.visibility = View.GONE
        resetButton.visibility =
            if (!managed && DpcConfig.hasPendingTrustedEnrollment(this)) View.VISIBLE else View.GONE

        if (managed) {
            setupSection.visibility = View.GONE
            successSection.visibility = View.GONE
            val resetGuard = com.fleet.dpc.feature.devicepolicy.AndroidResetAppPreferencesGuard.statusText(this)
            val status = if (DpcConfig.keyRecoveryInProgress(this)) getString(R.string.key_recovery_pending) else managedStatus(link)
            showStatus(status + (resetGuard?.let { "\n\n$it" } ?: ""))
            return
        }

        if (workSide) {
            // Reached only when the device is not enrolled, or when the server
            // rejected it. A device that is merely late to report was handled
            // above, on the managed screen.
            successSection.visibility = View.GONE
            setupSection.visibility = View.VISIBLE
            prefillServerUrl()
            if (rejectedByServer) {
                showStatus(getString(R.string.enrollment_ended_removed, unenrolledStatus))
            } else {
                statusText.visibility = View.GONE
            }
            return
        }

        // Personal side. Once a work profile exists there is nothing left to set
        // up here: show only the success message, never the enrollment form.
        if (workProfileExists()) {
            setupSection.visibility = View.GONE
            successSection.visibility = View.VISIBLE
            statusText.visibility = View.GONE
        } else {
            setupSection.visibility = View.VISIBLE
            successSection.visibility = View.GONE
            if (provisionFailed) {
                showStatus(getString(R.string.work_profile_not_provisioned))
            } else {
                statusText.visibility = View.GONE
            }
        }
    }

    private fun isWorkSide(): Boolean = isDeviceOwner(this) || isProfileOwnerComponent()

    private fun resumeKeyRecovery() {
        EnrollmentWorker.resumeKeyRecovery(applicationContext) {
            runOnUiThread { if (!isFinishing && !isDestroyed) refreshUi() }
        }
    }

    private fun rotateReportingKey() {
        keyRotationButton.isEnabled = false
        Thread {
            val rotated = runCatching { Heartbeat.rotateReportingKey(applicationContext) }.isSuccess
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                keyRotationButton.isEnabled = true
                val message = if (rotated) R.string.key_rotation_complete else R.string.key_rotation_pending
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshUi()
            }
        }.start()
    }

    private fun openTrustedEnrollment(recovery: Boolean = false) {
        val button = if (recovery) keyRecoveryButton else trustedEnrollmentButton
        button.isEnabled = false
        val onPrepared: (Result<TrustedEnrollmentState>) -> Unit = { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                val state = result.getOrElse {
                    val message = if (recovery) R.string.key_recovery_prepare_failed else R.string.trusted_enrollment_prepare_failed
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val input = EditText(this).apply {
                    hint = getString(R.string.trusted_enrollment_grant)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    isSaveEnabled = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle(if (recovery) R.string.key_recovery else R.string.trusted_enrollment)
                    .setMessage(getString(
                        if (recovery) R.string.key_recovery_verify else R.string.trusted_enrollment_verify,
                        state.serverUrl, state.recoveryDeviceId ?: EnrollmentWorker.deviceIdentifier(this), state.keyId,
                    ))
                    .setView(input)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.connect_to_fleet) { _, _ ->
                        val grant = input.text.toString()
                        input.text.clear()
                        button.isEnabled = false
                        val onCompleted: (Result<TrustedEnrollmentState>) -> Unit = { completion ->
                            runOnUiThread completionUi@{
                                if (isFinishing || isDestroyed) return@completionUi
                                button.isEnabled = true
                                refreshUi()
                                if (completion.isFailure) {
                                    val message = if (recovery) R.string.key_recovery_pending else R.string.trusted_enrollment_pending
                                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                                    if (recovery && DpcConfig.keyRecoveryInProgress(this)) resumeKeyRecovery()
                                }
                            }
                        }
                        if (recovery) EnrollmentWorker.completeKeyRecovery(applicationContext, grant, onCompleted)
                        else EnrollmentWorker.completeTrustedEnrollment(applicationContext, grant, onCompleted)
                    }
                    .show()
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        if (recovery) EnrollmentWorker.prepareKeyRecovery(applicationContext, onPrepared)
        else EnrollmentWorker.prepareTrustedEnrollment(applicationContext, normalizeServerUrl(serverEdit.text.toString()), onPrepared)
    }

    /** How much the stored enrollment state can currently be trusted. */
    private fun currentLink(): HeartbeatLink = heartbeatLink(
        nowEpochMs = System.currentTimeMillis(),
        lastSuccessEpochMs = DpcConfig.lastHeartbeatSuccess(this),
        intervalSeconds = DpcConfig.heartbeatIntervalSeconds(this),
    )

    /**
     * The status line for a device that is still enrolled, whether or not Fleet
     * has heard from it lately.
     *
     * Split out so that "connected" and "not reporting right now" are visibly
     * different without the screen itself changing underneath: the distinction is
     * wording, not a different mode. A device that is enrolled and merely quiet is
     * still managed, and saying so is what stops it being re-enrolled.
     */
    private fun managedStatus(link: HeartbeatLink): String {
        val profile = DpcConfig.managementMode(this) == "profile_owner"
        if (link == HeartbeatLink.FRESH) {
            return getString(
                if (profile) R.string.work_profile_connected else R.string.company_device_connected,
            )
        }

        val label = getString(
            if (profile) R.string.management_label_work_profile else R.string.management_label_device,
        )
        val lastContact = describeLastContact()
        val base = if (lastContact != null) {
            getString(R.string.management_not_reporting, label, lastContact)
        } else {
            getString(R.string.management_never_reported, label)
        }

        // Why the last attempt failed, when one did. This is the difference between
        // "not reporting" and "not reporting because the server address does not
        // resolve", which look identical from the dashboard and need opposite
        // fixes.
        val failure = DpcConfig.lastHeartbeatFailure(this)
        return if (failure != null) {
            val detail = base + "\n\n" + getString(R.string.management_last_attempt_failed, failure)
            if (failure.contains("HTTP 401") && !failure.contains("clock", ignoreCase = true)) {
                detail + "\n\n" + getString(R.string.management_rejected_reset_hint)
            } else {
                detail
            }
        } else {
            base
        }
    }

    /**
     * How long ago Fleet last accepted a heartbeat, or null if it never has.
     *
     * Deliberately coarse. This line exists to reassure somebody that the device
     * is still enrolled and to say roughly how long it has been quiet; a
     * precise-looking "4m 37s" would advertise a delivery guarantee that a 15s
     * background heartbeat on Android does not actually keep, and that mismatch
     * is what made the old copy look like an accusation.
     */
    private fun describeLastContact(): String? {
        val last = DpcConfig.lastHeartbeatSuccess(this)
        if (last <= 0L) return null

        val minutes = (System.currentTimeMillis() - last).coerceAtLeast(0L) / 60_000L
        if (minutes < 1L) return "less than a minute"
        if (minutes < 60L) {
            return "$minutes minute" + if (minutes == 1L) "" else "s"
        }
        val hours = minutes / 60L
        return "$hours hour" + if (hours == 1L) "" else "s"
    }

    /**
     * Asks before discarding the stored enrollment.
     *
     * It is destructive from the app's point of view -- the device stops reporting
     * -- so it is confirmed rather than fired on a single tap, even though nothing
     * on the device is erased.
     */
    private fun onHeaderTapped() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastHeaderTapAt > 3000L) {
            headerTapCount = 0
        }
        lastHeaderTapAt = now
        headerTapCount += 1
        if (headerTapCount >= 5) {
            headerTapCount = 0
            showAdminToolsDialog()
        }
    }

    private fun showAdminToolsDialog() {
        val managed = isManaged()
        val stored = DpcConfig.isEnrolled(this)
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (managed) {
            labels.add(getString(R.string.key_recovery))
            actions.add { openTrustedEnrollment(recovery = true) }
            if (DpcConfig.requestSigningBinding(this) != null) {
                labels.add(getString(R.string.key_rotation))
                actions.add { rotateReportingKey() }
            }
        }
        if (managed || stored || DpcConfig.hasPendingTrustedEnrollment(this)) {
            labels.add(getString(R.string.reset_enrollment))
            actions.add { confirmResetEnrollment() }
        }
        if (labels.isEmpty()) {
            Toast.makeText(
                this,
                "Fleet DPC ${com.fleet.dpc.BuildConfig.VERSION_NAME} (code ${com.fleet.dpc.BuildConfig.VERSION_CODE})",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("${getString(R.string.admin_tools)} (v${com.fleet.dpc.BuildConfig.VERSION_CODE})")
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmResetEnrollment() {
        val enrolled = DpcConfig.isEnrolled(this)
        val deviceId = DpcConfig.deviceIdentifier(this)
        val message = if (enrolled) {
            getString(R.string.reset_enrollment_confirm_connected, deviceId ?: "this device")
        } else {
            getString(R.string.reset_enrollment_confirm_idle)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.reset_enrollment)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.reset_enrollment) { _, _ -> resetEnrollment() }
            .show()
    }

    /**
     * Forgets the local enrollment so the form comes back, whatever Fleet thinks.
     *
     * Provided because the alternative is being stuck: if this device cannot reach
     * Fleet it will never be told it was removed, so it can never volunteer to
     * reset itself. An administrator standing at the tablet needs a way out that
     * does not depend on the thing that is broken.
     *
     * This clears local state only. It does not wipe the device, does not release
     * device-owner status, and does not remove the admin -- those are separate,
     * deliberate decisions. What it does is stop claiming a connection that is not
     * demonstrably there, so the enrollment form is reachable again.
     */
    private fun clearEnrollmentInputs() {
        tokenEdit.setText("")
        assignmentEdit.setText("")
    }

    private fun resetEnrollment() {
        val server = DpcConfig.serverUrl(this)
        val deviceId = DpcConfig.deviceIdentifier(this)
        val wasEnrolled = DpcConfig.isEnrolled(this)
        DpcConfig.clearEnrollment(this)
        lastKnownServerUrl = server
        clearEnrollmentInputs()
        HeartbeatScheduler.dispose(this)
        CommandExecutor.stopFileChannel()
        Log.w(
            TAG,
            "local enrollment reset by the administrator (wasEnrolled=$wasEnrolled, " +
                "device=${deviceId ?: "unknown"})",
        )
        Toast.makeText(this, R.string.enrollment_reset_done, Toast.LENGTH_LONG).show()
        refreshUi()
        updateButtonLabels()
    }

    /**
     * Fills the Fleet URL into the enrollment form when it is not already there.
     *
     * Only ever writes a value the administrator cannot already see, and never
     * overwrites what they typed: a field that clears itself mid-edit because a
     * heartbeat happened to land would be worse than an empty one. The value comes
     * from what this device was last pointed at, so it survives Fleet deleting the
     * host -- which is exactly the moment it is needed.
     */
    private fun prefillServerUrl() {
        val known = lastKnownServerUrl?.takeIf { it.isNotBlank() }
            ?: DpcConfig.serverUrl(this)?.takeIf { it.isNotBlank() }
            ?: return
        if (serverEdit.text.isNullOrBlank()) {
            serverEdit.setText(known)
            serverEdit.setSelection(known.length)
        }
    }

    private fun isManaged(): Boolean = DpcConfig.isEnrolled(this) && isWorkSide()

    private fun isProfileOwnerComponent(): Boolean {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return dpm.isProfileOwnerApp(packageName)
    }

    // Whether a work profile already exists on this personal-side device. Live
    // detection is preferred and keeps the stored flag in sync; the flag is only
    // consulted when the platform cannot answer.
    private fun workProfileExists(): Boolean {
        if (justProvisioned) return true
        val live = try {
            val userManager = getSystemService(Context.USER_SERVICE) as UserManager
            userManager.userProfiles.any { it != Process.myUserHandle() }
        } catch (_: Exception) {
            return DpcConfig.isWorkProfileCreated(this)
        }
        if (live) {
            DpcConfig.markWorkProfileCreated(this)
        } else {
            DpcConfig.clearWorkProfileCreated(this)
        }
        return live
    }

    /**
     * Normalizes a typed or linked server address into something the HTTP client
     * can actually use.
     *
     * The address reaches this app in whatever shape a person copied it: with
     * or without a scheme, with a trailing slash, or with whitespace. A URL
     * object rejects a scheme-less string outright, and that failure surfaces
     * as an opaque MalformedURLException during enrollment rather than as a
     * validation message -- so the device is told enrollment failed for a
     * reason that has nothing to do with the token. Defaulting a bare host to
     * https is the safe direction: Fleet serves over TLS, and silently
     * downgrading a management channel to cleartext would be worse than
     * reporting a connection error.
     */
    private fun normalizeServerUrl(raw: String): String {
        var value = raw.trim().trimEnd('/')
        if (value.isEmpty()) return value
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "https://$value"
        }
        return value
    }

    private fun validate(): Boolean {
        val server = serverEdit.text.toString().trim().trimEnd('/')
        val token = tokenEdit.text.toString().trim()
        if (server.isEmpty()) {
            Toast.makeText(this, R.string.enter_server_url, Toast.LENGTH_SHORT).show()
            return false
        }
        if (token.isEmpty()) {
            Toast.makeText(this, R.string.enter_enrollment_token, Toast.LENGTH_SHORT).show()
            return false
        }
        if (EnrollmentAssignment.normalizeOrNull(assignmentEdit.text.toString()) == null) {
            Toast.makeText(this, R.string.enter_assignment_to, Toast.LENGTH_SHORT).show()
            return false
        }
        if (!server.startsWith("http://", ignoreCase = true) &&
            !server.startsWith("https://", ignoreCase = true)
        ) {
            // Caught before enrollment rather than surfacing as an opaque
            // MalformedURLException from deep inside the HTTP client.
            Toast.makeText(this, R.string.enter_server_url_with_scheme, Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun handleEnrollmentLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || data.scheme != "fleetdpc" || data.host != "enroll") {
            return
        }

        val server = data.getQueryParameter("server_url")?.trim()?.trimEnd('/')
        val token = data.getQueryParameter("enroll_token")?.trim()
        val assignment = data.getQueryParameter("assignment_to")?.trim()
        val mode = data.getQueryParameter("management_mode")
        if (
            server.isNullOrEmpty() ||
            token.isNullOrEmpty() ||
            assignment == null ||
            EnrollmentAssignment.normalizeOrNull(assignment) == null ||
            mode != "profile_owner"
        ) {
            Toast.makeText(this, R.string.invalid_enrollment_link, Toast.LENGTH_LONG).show()
            return
        }

        // Already connected: nothing to do.
        if (isManaged()) {
            Toast.makeText(this, R.string.already_enrolled, Toast.LENGTH_SHORT).show()
            refreshUi()
            return
        }

        serverEdit.setText(server)
        tokenEdit.setText(token)
        assignmentEdit.setText(EnrollmentAssignment.normalizeOrNull(assignment))

        // Already inside a managed work profile that is not yet connected (its
        // provisioning extras were never delivered): the link carries fresh
        // credentials, so enroll right away. startPersonal() routes to a direct
        // enrollment when this copy is the profile owner.
        if (isWorkSide()) {
            startPersonal()
            return
        }

        // A work profile exists on this device (personal-side copy): re-opening
        // the link must not try to provision a second profile.
        if (workProfileExists()) {
            Toast.makeText(this, R.string.already_enrolled, Toast.LENGTH_SHORT).show()
            refreshUi()
            return
        }

        startPersonal()
    }

    /**
     * Handles `fleetdpc://config/update?payload=...&sig=...`: a signed request to
     * point this device at a different Fleet address without re-enrolling.
     *
     * This is deliberately usable while the device is *not* reporting, because
     * that is the situation it exists to repair: the stored server URL has stopped
     * resolving and the device cannot be reached over the old channel at all.
     *
     * Work happens off the main thread because applying probes the candidate
     * server with the device's existing credentials before committing anything.
     */
    private fun handleConfigLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW ||
            data.scheme != "fleetdpc" ||
            data.host != "config"
        ) {
            return
        }
        if (data.path?.trimEnd('/') != "/update") {
            Toast.makeText(this, R.string.config_update_invalid, Toast.LENGTH_LONG).show()
            return
        }

        val payload = data.getQueryParameter("payload")
        val sig = data.getQueryParameter("sig")
        if (payload.isNullOrBlank() || sig.isNullOrBlank()) {
            Toast.makeText(this, R.string.config_update_invalid, Toast.LENGTH_LONG).show()
            return
        }

        val prefs = getSharedPreferences("fleet_dpc", MODE_PRIVATE)
        Thread {
            val outcome = try {
                val validated = ConfigUpdate.parseAndValidate(
                    payloadB64 = payload,
                    sigB64 = sig,
                    publicKeyDerB64 = BuildConfig.CONFIG_UPDATE_PUBLIC_KEY,
                    nowEpochSec = System.currentTimeMillis() / 1000L,
                    // This build pins the configuration signing key. ConfigApplier
                    // requires device scope and verifies its existing Fleet binding.
                    currentOrg = null,
                    seenNonces = DpcConfig.appliedConfigNonces(prefs),
                    lastAppliedIat = DpcConfig.lastAppliedConfigIat(prefs),
                    currentDeviceIdentifier = DpcConfig.deviceIdentifier(this),
                )
                ConfigApplier.apply(this, validated) { applied ->
                    // The heartbeat loop re-reads the server URL every cycle, so it
                    // moves on its own. The file channel caches its gateway, so it
                    // has to be re-pointed explicitly.
                    applied.gatewayUrl?.let { CommandExecutor.ensureFileChannel(this, it) }
                }
            } catch (e: ConfigUpdate.ValidationException) {
                ConfigApplier.Outcome.Refused(e.message ?: "invalid configuration")
            } catch (e: Exception) {
                ConfigApplier.Outcome.Refused(e.message ?: "could not apply configuration")
            }

            runOnUiThread {
                val message = when (outcome) {
                    is ConfigApplier.Outcome.Applied -> getString(R.string.config_update_applied)
                    ConfigApplier.Outcome.NoChange -> getString(R.string.config_update_no_change)
                    is ConfigApplier.Outcome.Refused ->
                        getString(R.string.config_update_refused, outcome.reason)
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshUi()
            }
        }.start()
    }

    private fun loadCatalog() {
        if (!isManaged() || catalogRequestInFlight) return
        val server = DpcConfig.serverUrl(this) ?: return
        val deviceIdentifier = DpcConfig.deviceIdentifier(this) ?: return
        val signingBinding = DpcConfig.requestSigningBinding(this)
        val secret = if (signingBinding == null) DpcConfig.secret(this) ?: return else null

        catalogRequestInFlight = true
        catalogLoading.visibility = View.VISIBLE
        emptyCatalog.visibility = View.GONE
        refreshButton.isEnabled = false
        showStatus(getString(R.string.loading_apps))

        Thread {
            try {
                val catalogResp = if (signingBinding != null) {
                    val signer = com.fleet.dpc.core.network.AndroidDeviceRequestKey.load(signingBinding)
                    DpcApi.heartbeatHttp.get(server, com.fleet.dpc.core.network.HeartbeatHttp.CATALOG, signer)
                } else {
                    DpcApi.getAuthenticated(
                        server,
                        "/api/v1/fleet/android_dpc/catalog",
                        deviceIdentifier,
                        checkNotNull(secret),
                    )
                }
                val apps = catalogResp.optJSONArray("apps") ?: JSONArray()
                // Remove any stale installed copies of catalog apps that were
                // left behind when a previous update changed application IDs
                // (best effort; must not fail the catalog load).
                try {
                    reconcileCatalogState(apps)
                } catch (e: Exception) {
                    Log.w(TAG, "catalog reconciliation failed", e)
                }
                runOnUiThread {
                    finishCatalogRequest()
                    renderCatalog(apps)
                    refreshUi()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    finishCatalogRequest()
                    catalogContainer.removeAllViews()
                    sections.clear()
                    showStatus(getString(R.string.catalog_load_failed))
                }
            }
        }.start()
    }

    private fun finishCatalogRequest() {
        catalogRequestInFlight = false
        catalogLoading.visibility = View.GONE
        refreshButton.isEnabled = true
    }

    private fun renderCatalog(apps: JSONArray) {
        catalogContainer.removeAllViews()
        sections.clear()

        val groups = CatalogPresentation.group(apps, ::statusOf)
        addSection(R.string.section_updates, groups.updates)
        addSection(R.string.section_not_installed, groups.notInstalled)
        addSection(R.string.section_installed, groups.installed)

        if (apps.length() == 0) {
            emptyCatalog.setText(R.string.no_apps)
            emptyCatalog.visibility = View.VISIBLE
        } else {
            emptyCatalog.visibility = View.GONE
        }
        applySearch()
    }

    private fun addSection(titleRes: Int, apps: List<JSONObject>) {
        if (apps.isEmpty()) return

        val sectionRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(16), dp(4), dp(8))
        }
        header.addView(TextView(this).apply {
            text = getString(titleRes)
            setTextColor(getColor(R.color.fleet_black))
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = apps.size.toString()
            setTextColor(getColor(R.color.fleet_slate))
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = getDrawable(R.drawable.bg_badge)
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.fleet_slate_bg))
            setPadding(dp(9), dp(2), dp(9), dp(2))
        })
        sectionRoot.addView(header)

        val cardContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val section = CatalogSection(sectionRoot)
        for (app in apps) {
            val card = createAppCard(app)
            cardContainer.addView(card)
            section.cards.add(AppCard(card, CatalogPresentation.searchKey(app)))
        }
        sectionRoot.addView(cardContainer)
        catalogContainer.addView(sectionRoot)
        sections.add(section)
    }

    private fun applySearch() {
        if (sections.isEmpty()) return
        var anyVisible = false
        for (section in sections) {
            var sectionVisible = false
            for (card in section.cards) {
                val visible = CatalogPresentation.matches(searchQuery, card.search)
                card.root.visibility = if (visible) View.VISIBLE else View.GONE
                if (visible) {
                    sectionVisible = true
                    anyVisible = true
                }
            }
            section.root.visibility = if (sectionVisible) View.VISIBLE else View.GONE
        }
        when {
            anyVisible -> emptyCatalog.visibility = View.GONE
            searchQuery.isNotEmpty() -> {
                emptyCatalog.setText(R.string.no_apps_match)
                emptyCatalog.visibility = View.VISIBLE
            }
            else -> emptyCatalog.visibility = View.GONE
        }
    }

    private fun statusOf(app: JSONObject): AppStatus {
        val catalogPackageName = app.optString("package_name")
        val installedPackageName = DpcConfig.installedPackage(this, catalogPackageName) ?: catalogPackageName
        // Apps Fleet removed from this device (hidden in the managed profile)
        // count as not installed, so the DPC UI shows "Install" again — the same
        // state Fleet and the device report.
        if (isRemovedOrHidden(installedPackageName)) return AppStatus.INSTALL
        val installedVersion = installedVersionCode(installedPackageName) ?: return AppStatus.INSTALL
        // The catalog's real_version_code is parsed from the APK itself at
        // upload time, so both sides of this comparison are in the same units.
        // The admin-entered version_code is a display label that usually does
        // not match the code baked into the APK (e.g. label "75" vs the real
        // play-style 605194300), which made every upgrade look "Installed".
        // Fall back to it only for apps uploaded before the real code existed.
        return CatalogPresentation.statusForInstalledVersion(app, installedVersion)
    }

    private fun createAppCard(app: JSONObject): View {
        val catalogPackageName = app.optString("package_name")
        val appName = app.optString("app_name", catalogPackageName).ifBlank { catalogPackageName }
        val versionName = app.optString("version_name").ifBlank { app.optString("version_code") }
        val installedPackageName = DpcConfig.installedPackage(this, catalogPackageName) ?: catalogPackageName
        val status = statusOf(app)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(14), dp(16))
            background = getDrawable(R.drawable.bg_app_card)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val appIcon = TextView(this).apply {
            text = appName.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.fleet_black))
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            background = getDrawable(R.drawable.bg_app_icon)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
        }

        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
                marginEnd = dp(10)
            }
        }
        details.addView(TextView(this).apply {
            text = appName
            setTextColor(getColor(R.color.fleet_black))
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        details.addView(createBadge(status))
        details.addView(TextView(this).apply {
            text = getString(R.string.version_size, versionName, CatalogPresentation.formatSize(app.optLong("size_bytes")))
            setTextColor(getColor(R.color.fleet_black_75))
            textSize = 12f
            setPadding(0, dp(6), 0, 0)
        })
        details.addView(TextView(this).apply {
            text = installedPackageName
            setTextColor(getColor(R.color.fleet_black_50))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(3), 0, 0)
        })

        val errorText = TextView(this).apply {
            setTextColor(getColor(R.color.fleet_error))
            textSize = 11f
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        details.addView(errorText)

        // Download progress row, hidden until the user taps Install/Update.
        val progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(0, dp(6), 1f)
        }
        val progressPercent = TextView(this).apply {
            textSize = 11f
            setTextColor(getColor(R.color.fleet_black_75))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        progressRow.addView(progressBar)
        progressRow.addView(progressPercent)
        val progress = DownloadProgress(progressRow, progressBar, progressPercent)

        val button = createActionButton(status, app, errorText, progress)

        row.addView(appIcon)
        row.addView(details)
        row.addView(button)
        card.addView(row)
        card.addView(progressRow)
        return card
    }

    private fun createBadge(status: AppStatus): TextView {
        val labelRes: Int
        val textColorRes: Int
        val backgroundRes: Int
        when (status) {
            AppStatus.INSTALLED -> {
                labelRes = R.string.installed
                textColorRes = R.color.fleet_green
                backgroundRes = R.color.fleet_green_bg
            }
            AppStatus.UPDATE -> {
                labelRes = R.string.status_update_available
                textColorRes = R.color.fleet_amber
                backgroundRes = R.color.fleet_amber_bg
            }
            AppStatus.INSTALL -> {
                labelRes = R.string.status_not_installed
                textColorRes = R.color.fleet_slate
                backgroundRes = R.color.fleet_slate_bg
            }
        }
        return TextView(this).apply {
            text = getString(labelRes)
            setTextColor(getColor(textColorRes))
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            background = getDrawable(R.drawable.bg_badge)
            backgroundTintList = ColorStateList.valueOf(getColor(backgroundRes))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
    }

    private fun createActionButton(
        status: AppStatus,
        app: JSONObject,
        errorText: TextView,
        progress: DownloadProgress,
    ): Button {
        val installed = status == AppStatus.INSTALLED
        return Button(this).apply {
            text = getString(
                when (status) {
                    AppStatus.INSTALLED -> R.string.open
                    AppStatus.UPDATE -> R.string.update
                    AppStatus.INSTALL -> R.string.install
                },
            )
            minWidth = dp(82)
            minimumWidth = 0
            minimumHeight = 0
            setPadding(dp(14), 0, dp(14), 0)
            textSize = 13f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            if (installed) {
                setTextColor(getColor(R.color.fleet_green))
                background = getDrawable(R.drawable.bg_button_secondary)
            } else {
                setTextColor(getColor(R.color.white))
                background = getDrawable(R.drawable.bg_button_primary)
            }
            backgroundTintList = null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42))
            setOnClickListener {
                if (installed) {
                    openApp(app)
                } else {
                    installCatalogApp(app, this, errorText, progress)
                }
            }
        }
    }

    private fun openApp(app: JSONObject) {
        val catalogPackageName = app.optString("package_name")
        val installedPackageName = DpcConfig.installedPackage(this, catalogPackageName) ?: catalogPackageName
        val name = app.optString("app_name", catalogPackageName).ifBlank { catalogPackageName }
        val launchIntent = packageManager.getLaunchIntentForPackage(installedPackageName)
        if (launchIntent == null) {
            showStatus(getString(R.string.open_failed, name))
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(launchIntent)
        } catch (_: Exception) {
            showStatus(getString(R.string.open_failed, name))
        }
    }

    private fun isRemovedOrHidden(packageName: String): Boolean {
        if (DpcConfig.isRemoved(this, packageName)) return true
        return runCatching {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isApplicationHidden(adminComponent(this), packageName)
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(packageName: String): Long? = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    // Legacy leftovers: a catalog entry may have been "updated" to an APK with
    // a different application ID before the update flow started removing the
    // replaced package. Android then installs the new package as a SEPARATE app
    // and the old package stays installed — the reported "two apps installed".
    // The catalog entry's own package_name often still names the old package
    // (its original identity), so if that package is installed at an OLDER
    // version than the package the DPC now tracks, it is a leftover: remove it
    // so the device keeps a single installed copy. Conservative: never touches
    // the tracked package, the DPC itself, or anything newer.
    private fun reconcileCatalogState(apps: JSONArray) {
        for (index in 0 until apps.length()) {
            val app = apps.optJSONObject(index) ?: continue
            val catalogPackageName = app.optString("package_name")
            if (catalogPackageName.isBlank()) continue
            if (catalogPackageName == packageName) continue // never the DPC itself
            val current = DpcConfig.installedPackage(this, catalogPackageName) ?: continue
            if (current == catalogPackageName) continue
            if (isRemovedOrHidden(current)) continue
            val currentVersion = installedVersionCode(current) ?: continue
            if (isRemovedOrHidden(catalogPackageName)) continue
            val catalogPackageVersion = installedVersionCode(catalogPackageName) ?: continue
            if (catalogPackageVersion >= currentVersion) continue
            Log.i(
                TAG,
                "catalog entry '$catalogPackageName' resolves to '$current' ($currentVersion) " +
                    "but the old package $catalogPackageName ($catalogPackageVersion) is still installed; removing it",
            )
            CommandExecutor.removeLegacyPackageVersion(this, catalogPackageName, current)
        }
    }

    private fun installCatalogApp(
        app: JSONObject,
        button: Button,
        errorText: TextView,
        progress: DownloadProgress,
    ) {
        val name = app.optString("app_name", app.optString("package_name"))
        button.isEnabled = false
        button.text = getString(R.string.installing)
        errorText.visibility = View.GONE
        progress.container.visibility = View.VISIBLE
        progress.bar.isIndeterminate = false
        progress.bar.progress = 0
        progress.percent.text = getString(R.string.download_percent, 0)
        showStatus(getString(R.string.installing_app, name))
        Thread {
            var lastUiUpdateMs = 0L
            try {
                CommandExecutor.installAvailableApp(this, app) { downloaded, total ->
                    val now = System.currentTimeMillis()
                    val finished = total != null && downloaded >= total
                    if (!finished && now - lastUiUpdateMs < 100) return@installAvailableApp
                    lastUiUpdateMs = now
                    runOnUiThread {
                        if (total != null && total > 0) {
                            val permille = ((downloaded * 1000) / total).toInt().coerceIn(0, 1000)
                            progress.bar.isIndeterminate = false
                            progress.bar.progress = permille
                            progress.percent.text = getString(R.string.download_percent, permille / 10)
                        } else {
                            // Server did not report a Content-Length: show an
                            // indeterminate bar instead of a percentage.
                            progress.bar.isIndeterminate = true
                            progress.percent.text = getString(R.string.downloading)
                        }
                    }
                }
                runOnUiThread {
                    progress.container.visibility = View.GONE
                    Toast.makeText(this, getString(R.string.installed_app, name), Toast.LENGTH_SHORT).show()
                    loadCatalog()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progress.container.visibility = View.GONE
                    progress.bar.isIndeterminate = false
                    val detail = e.message ?: getString(R.string.unknown_error)
                    button.isEnabled = true
                    button.text = getString(
                        if (statusOf(app) == AppStatus.UPDATE) R.string.update else R.string.install,
                    )
                    errorText.text = detail
                    errorText.visibility = View.VISIBLE
                    showStatus(getString(R.string.install_failed, name, detail))
                }
            }
        }.start()
    }

    private fun startPersonal() {
        if (!validate()) return
        provisionFailed = false
        val server = normalizeServerUrl(serverEdit.text.toString())
        val token = tokenEdit.text.toString().trim()
        val assignment = EnrollmentAssignment.normalizeOrNull(assignmentEdit.text.toString())
            ?: return
        // This copy already owns the (work) profile — e.g. the app inside a work
        // profile whose provisioning extras were not delivered by the device.
        // Nothing left to provision: connect directly with the entered
        // credentials (server-side enroll is authenticated by the token alone).
        if (isProfileOwnerComponent()) {
            enrollNow(server, token, assignment, "profile_owner")
            return
        }
        try {
            val extras = PersistableBundle().apply {
                putString("fleet_server_url", server)
                putString("enroll_token", token)
                putString("assignment_to", assignment)
                putString("management_mode", "profile_owner")
            }
            val intent = Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE).apply {
                putExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                    ComponentName(this@MainActivity, FleetDeviceAdminReceiver::class.java),
                )
                putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE, extras)
            }
            startActivityForResult(intent, REQUEST_PROVISION_PROFILE)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.provisioning_unavailable, e.message ?: getString(R.string.unknown_error)),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun startCompany() {
        if (!validate()) return
        val assignment = EnrollmentAssignment.normalizeOrNull(assignmentEdit.text.toString())
            ?: return
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (dpm.isDeviceOwnerApp(packageName)) {
            requestTelemetryPermissionsIfManaged()
            enrollNow(
                normalizeServerUrl(serverEdit.text.toString()),
                tokenEdit.text.toString().trim(),
                assignment,
                "device_owner",
            )
            return
        }
        showStatus(getString(R.string.company_enrollment_instructions))
        Toast.makeText(this, R.string.company_enrollment_toast, Toast.LENGTH_LONG).show()
    }

    /**
     * Asks for the permissions the device vitals need — READ_PHONE_STATE for
     * the IMEI behind the dashboard's "IMEI" vital, READ_PHONE_NUMBERS for the
     * phone number and SIM serial behind "Phone number".
     *
     * The system auto-grants both of these to a device owner without showing a
     * prompt, so on a properly provisioned device this resolves immediately.
     * It still has to be asked for on a device that was already provisioned as
     * owner before the app declared them: that grant happens at provisioning
     * time, so an app upgraded afterwards has to request them to get them.
     * Harmless everywhere else — an unmanaged app that isn't an owner simply
     * keeps the usual prompt, and the app reports the rest of the vitals
     * either way.
     */
    private fun requestTelemetryPermissionsIfManaged() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName) && !dpm.isProfileOwnerApp(packageName)) return
        val wanted = buildList {
            add(android.Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(android.Manifest.permission.READ_PHONE_NUMBERS)
            }
        }
        val missing = wanted.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), TELEMETRY_PERMISSION_REQUEST)
        }
    }

    private fun enrollNow(server: String, token: String, assignmentTo: String, mode: String) {
        showStatus(getString(R.string.enrolling))
        EnrollmentWorker.enroll(this, server, token, assignmentTo, mode) { success, detail ->
            runOnUiThread {
                if (success) {
                    clearEnrollmentInputs()
                    refreshUi()
                    HeartbeatScheduler.startReporting(this)
                    Toast.makeText(this, R.string.enrollment_complete, Toast.LENGTH_SHORT).show()
                    loadCatalog()
                } else {
                    showStatus(getString(R.string.enrollment_failed, detail))
                }
            }
        }
    }

    private fun showStatus(text: String) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROVISION_PROFILE) return
        if (resultCode == RESULT_OK) {
            justProvisioned = true
            provisionFailed = false
            DpcConfig.markWorkProfileCreated(this)
            refreshUi()
        } else {
            justProvisioned = false
            provisionFailed = true
            refreshUi()
        }
    }

    companion object {
        private const val REQUEST_PROVISION_PROFILE = 1001
        private const val TELEMETRY_PERMISSION_REQUEST = 1002

        /** How often the open screen re-checks local enrollment state. */
        private const val UI_TICK_INTERVAL_MS = 2_000L
    }
}
