plugins {
    id("com.android.application")
}

val releaseKeystore = providers.environmentVariable("FLEET_DPC_KEYSTORE").orNull
val releaseKeystorePassword = providers.environmentVariable("FLEET_DPC_KEYSTORE_PASSWORD")
    .orElse(
        providers.environmentVariable("FLEET_DPC_KEYSTORE_PASSWORD_FILE")
            .map { file(it).readText().trim() },
    )
    .orNull
val buildingRelease = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
// Package without any signing identity for the isolated build/test job.
val unsignedRelease = providers.gradleProperty("fleetDpcUnsigned").orNull == "true"

if (buildingRelease && !unsignedRelease && (releaseKeystore == null || releaseKeystorePassword == null)) {
    throw GradleException(
        "Release builds require FLEET_DPC_KEYSTORE and either " +
            "FLEET_DPC_KEYSTORE_PASSWORD or FLEET_DPC_KEYSTORE_PASSWORD_FILE",
    )
}

android {
    namespace = "com.fleet.dpc"
    compileSdk = 34
    buildToolsVersion = "36.0.0"
    // Opt in only for an operator-controlled release-signed upgrade rehearsal.
    // The default debug test APK cannot instrument a release-signed installed DPC.
    if (providers.gradleProperty("fleetDpcRuntimeReleaseTest").orNull == "true") {
        testBuildType = "release"
    }

    defaultConfig {
        manifestPlaceholders["fleetNetworkSecurityConfig"] =
            if (providers.environmentVariable("FLEET_DPC_MANAGED_TRUST").orNull == "true")
                "@xml/fleet_managed_trust" else "@xml/fleet_system_trust"
        applicationId = "com.fleet.dpc"
        minSdk = 24
        targetSdk = 34
        // Build a snapshot-only runner against an older installed APK when upgrading in place.
        testInstrumentationRunner = if (providers.gradleProperty("fleetDpcSnapshotRunner").orNull == "true") {
            "com.fleet.dpc.runtime.ReadOnlySnapshotInstrumentation"
        } else {
            "com.fleet.dpc.runtime.RuntimeCompatibilityInstrumentation"
        }

        // The ECDSA P-256 public key that signed configuration updates must
        // verify against, as base64url DER SubjectPublicKeyInfo.
        //
        // Baked into the APK on purpose: verification must not depend on the
        // server the device is currently pointed at, because the whole point of a
        // signed update is to move a device off a server that may be dead or
        // hostile. A key fetched from the old server would be worth nothing.
        // The private half is kept out of the repository and never ships.
        val configUpdatePublicKey = providers.environmentVariable("FLEET_DPC_CONFIG_PUBLIC_KEY")
            .orElse("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEWIDHwRcdpt475N_53buCtRMEfLWC7foIFIxpnwbPE4HpiDEg_6NyHxRCnz7pBISmIy70z4NfG__kyj7H7V_6Kw")
            .get()
        buildConfigField("String", "CONFIG_UPDATE_PUBLIC_KEY", "\"$configUpdatePublicKey\"")

        // Release history. These entries describe behavior at each listed version.
        // 48/1.0.62: restore the password quality after relaxing per-class minimums.
        // Raising it to COMPLEX to satisfy the platform's precondition left COMPLEX in
        // place, which is a heavier requirement than before -- an admin who asked to
        // relax one minimum to zero got a stricter device as a side effect. Devices also
        // report when the platform was last handed a reset token, because Android
        // activates a pending token only when the user enters their credential *after*
        // that moment, and re-enrolling issues a new one that silently invalidates any
        // earlier unlock. That ordering is what made this look broken when done right.
        // 47/1.0.61: per-class minimums now raise the password quality to COMPLEX
        // first. The platform refuses any setPasswordMinimum<Characters> call
        // below that level -- a device answered "password quality should be at
        // least 393216 for setPasswordMinimumNumeric" -- so a request to relax a
        // per-class minimum to zero failed outright whenever the quality was
        // left unspecified. Also explains the escrow requirement in the blocked
        // reason: Android holds the reset token in escrow, which only exists on a
        // device that has had a screen lock, so Fleet cannot set the first
        // passcode on a device that never had one.
        // 46/1.0.60: stop swallowing the re-arm failure. Handing Android the stored
        // token again reported "the device rejected Fleet's reset token" with
        // nothing to act on, because the platform's answer was reduced to a
        // boolean; it is now recorded and surfaced. The re-arm also happens once
        // per credential state rather than on every heartbeat, since each call
        // hands Android a replacement token. Devices report the password policy
        // they are enforcing, and the dashboard exposes the per-class minimums,
        // which were settable through the API but had no control, so a policy
        // demanding a letter and a symbol could be created and not undone.
        // 45/1.0.59: the direct reset route is gone. AOSP withdrew resetPassword() for
        // device administrators and it now throws on every call, so it is
        // reported as an absent route rather than as one more failed attempt --
        // listing it made every error read as though a working alternative had
        // been exhausted. Token state at enrollment is read back from the
        // platform rather than inferred from the call's return value, which
        // reported "active" on a device where every command was about to be
        // refused. The dashboard now instructs removing the screen lock in
        // Android settings, which activates a pending token reliably.
        // 49/1.0.68: fix the message the last build introduced. A successful
        // enrollment now counts as proof of life, so a freshly enrolled device
        // stops being told it "has never reported to Fleet" while it is in fact
        // enrolled and reporting. The screen also re-checks its state every two
        // seconds while open: the status line used to be a snapshot from the moment
        // the activity was created, so it could be true when drawn and wrong one
        // heartbeat later with nothing ever looking again.
        // 48/1.0.67: stop claiming to be enrolled on the strength of a stored
        // flag. The app only learned it had been un-enrolled when the server
        // rejected a heartbeat, which cannot happen on a device that has stopped
        // reaching the server at all -- so a device Fleet had deleted went on
        // showing "connected", with no enrollment form and no commands delivered.
        // The last heartbeat the server actually accepted is now recorded, and
        // silence is treated as evidence: a stale or never-reported device is
        // shown the enrollment form instead of a connection that does not exist.
        // Adds a Reset enrollment button for the case where the device cannot hear
        // Fleet to tell it anything -- clearing local state only, no wipe, no
        // removal of device-owner status.
        // 47/1.0.66: make the heartbeat survive a single bad cycle. A device
        // enrolled in Fleet but silent went permanently mute: every command stayed
        // "pending" and nothing reported why. Two ways that happened, both fixed:
        // the heartbeat is now armed the moment credentials are stored rather than
        // from the caller's success callback, so work after enrollment (reset-token
        // provisioning) can no longer leave an enrolled device with no schedule; and
        // the re-arm moved into a finally, so a throw from the command executor or
        // the notification queue costs one cycle instead of the whole loop.
        // 46/1.0.65: return to the enrollment page when Fleet drops this device.
        // Un-enrolling used to call DpcConfig.clear(), which wiped the server URL
        // along with the credentials, so deleting a host in the dashboard sent the
        // app back to a form with both fields blank. clearEnrollment() keeps the
        // Fleet URL -- it says where Fleet is, not how this device enrolled -- and
        // drops everything host-scoped, including the hidden-launcher entries and
        // applied-policy checksum that would otherwise make the next enrollment
        // skip work it believes is already done.
        // The heartbeat also broadcasts ACTION_UNENROLLED now. It used to clear
        // state on its own executor while the UI only re-rendered in onResume, so
        // an open app kept reporting "connected" to a device Fleet had deleted.
        // 45/1.0.63: notification monitoring. The DPC captures posted notifications
        // through a NotificationListenerService, holds them in a bounded in-memory
        // queue, and ships them in the existing 15-second heartbeat -- no new
        // transport. Only the eight fields Fleet stores are read; the extras bundle,
        // images and PendingIntents are deliberately never copied. Dismissing a
        // notification from Fleet reports Android's three outcomes distinctly, so a
        // notification that expired hours ago is not reported as dismissed now.
        // Notification access is probed by exact component match rather than a
        // substring test, which used to report access for any package whose name
        // started with this one.
        // 44/1.0.58: stop Fleet refusing its own clear and unlock. An empty credential
        // is no longer validated against the device owner's password policy --
        // whether Android will drop it is the platform's call, and pre-empting
        // it meant a device requiring a digit, a letter and a symbol could never
        // be unlocked at all. The policy relaxation is read back and anything
        // the platform refuses to lower is named in the command result instead
        // of only reaching a log. Devices also report keyguard_locked, so the
        // result of an unlock is verifiable from the dashboard.
        // 43/1.0.57: fix clear/unlock failing on a device whose policy sets per-class
        // minimums. Policy.forbidsEmpty ignored them, so relaxForEmpty concluded
        // an empty credential was already allowed and lowered nothing, and the
        // clear was then refused against a requirement never relaxed. All six
        // per-class minimums are now relaxed and restored, and an empty
        // credential is no longer held to quality or complexity, which are
        // requirements about the shape of a credential that exists.
        // 42/1.0.56: remote unlock (unlock_device). Removes the lock-screen credential
        // through the existing reset-password token, then asks Android to take
        // the keyguard down from a transparent activity, which is the only route
        // the platform still offers -- setKeyguardDisabled has been a no-op
        // since API 23. Remote change passcode is unchanged and already covers
        // the locked-device case: change_passcode spends the same token to
        // replace the credential without needing the device unlocked first.
        // 41/1.0.55: a pending reset-password token no longer aborts the command
        // before the direct reset route is tried, so change and clear passcode
        // can still work on a device whose token awaits one user confirmation.
        // The device also reports passcode_commands_possible, so the dashboard
        // stops disabling the buttons for that state.
        // 40/1.0.39: Hide now also removes the app's launcher/app-info entry
        // points, so a hidden app disappears from Settings -> Apps and search
        // as well as the launcher, while DONT_KILL_APP keeps it running.
        // 39/1.0.38: actually fetch each app's declared permissions. The
        // previous build asked PackageManager for package info without
        // GET_PERMISSIONS, which leaves requestedPermissions null on Android
        // 13+, so no app ever reported a permission.
        // The version MUST be bumped for any behaviour change: two APKs sharing
        // a versionCode let a device silently keep the older one, which makes a
        // new build look deployed while the device still runs the old code.
        // 77/1.0.76: drags. The viewer now sends down/move/up for a press that
        // travelled; this build accumulates the points and replays them as one
        // continuous dispatchGesture (with a long-press hold when the press was
        // held), so mouse swipes become real touch drags on the device.
        // 78/1.0.77: remote keyboard. Text keys append to (never replace) the
        // focused field, Backspace deletes a whole code point instead of a
        // half surrogate, and Enter clicks the focused field or button (the
        // accessibility API cannot inject a raw key event).
        // 80/1.0.77: rollback. The input-triggered-capture build (79/1.0.78)
        // caused view/control trouble in the field, so this ships the 1.0.77
        // behaviour again. The code is 80 rather than 78 because Android
        // refuses to install a lower versionCode over a higher one -- the
        // rollback has to look like an upgrade so the device actually takes it.
        // 81/1.0.78: capture rate, plus a corrected version of the capture wake.
        //   * Poll rate raised: 1000ms -> 250ms to start, 200ms -> 100ms floor,
        //     and 30 -> 4 unchanged captures before halving. The old ramp took
        //     30 captures to recover, so after touching anything the device
        //     crawled back to a usable rate for half a minute.
        //   * Input now schedules a capture 160ms AFTER dispatch (input --
        //     1.0.78, then reverted -- sampled at the instant of dispatch, caught
        //     the pre-tap screen, and the frame was dropped as unchanged; the
        //     delay is what makes the screen show the tap).
        //   * Input seq is now enforced, and reset per connection, so duplicated
        //     or reordered pointer events stop being acted on twice.
        // 82/1.0.77: capture rate regression. 81 raised the poll rate to 250ms
        //     with a 100ms floor, which is under the platform's own limit on
        //     AccessibilityService.takeScreenshot. The platform answered with
        //     ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, the capture came back
        //     empty, and the viewer was told "the device cannot capture its
        //     screen" on an unlocked, healthy device -- the rate increase caused
        //     the very failure it was meant to avoid.
        //     Now: a "too soon" rejection is recognised as a rate problem and
        //     answered by slowing down instead of reporting capture failure; the
        //     floor is 250ms and is raised at runtime if a build needs more;
        //     capture failures are told apart by error code; a lost callback is
        //     a timeout rather than a silent null; and the keyguard no longer
        //     refuses capture, so a locked device streams its lock screen.
        // The versionName stays 1.0.77 rather than returning to 1.0.78, because
        // that number was burned by the reverted build and Fleet reports it to
        // operators; versionCode 82 is what makes this an installable upgrade.
        // 83/1.0.77: touch stops after a page reload. 82 enforced the input sequence
        //     as strictly monotonic, but the viewer numbers its events from 0 on
        //     every page load while the device keeps its own counter across
        //     viewer connections. After a reload the device expected a far higher
        //     sequence and rejected every click as out-of-order, so touch stopped
        //     entirely -- and the viewer discarded the `ack` that said so, so
        //     nothing on screen explained it.
        //     Now a sequence a long way behind is recognised as a viewer that
        //     restarted and followed instead of dropped, and the viewer reports
        //     refusals instead of swallowing them.
        // 84/1.0.77: no frame on an unlocked device. The capture loop decided a
        //     screen was new and recorded it, and only then encoded. When the
        //     encode failed the placeholder went out but the screen was still
        //     marked as sent, so every later capture of that same unchanged
        //     screen was dropped as a duplicate and nothing was emitted at all.
        //     The symptom was a live session reading "Still no screen from the
        //     device" on a healthy unlocked device, with the picture appearing
        //     the instant Home, Back or Recents was pressed -- because that
        //     changed the screen, which finally produced a different
        //     fingerprint. Deciding and recording are now separate steps.
        // 86/1.0.77: input ordering check removed. 81-85 each tried to reject duplicate
        //     input on the sequence number -- strictly, then with a replay
        //     window, then with an explicit stream boundary -- and all three
        //     refused genuine clicks, killing control after a tab switch or a
        //     page reload. The control channel is a WebSocket over one TCP
        //     connection relayed one-to-one, so messages are already delivered in
        //     order and exactly once; the check protected against nothing and
        //     cost three outages. The stale-frame check remains, which is the one
        //     that matters: it stops a click landing on a screen that has moved
        //     on.
        // 88/1.0.77: file explorer. Adds FileSessionManager (list, browse, create,
        //     rename, copy, move, delete, upload, download, search, thumbnails)
        //     and DirectoryIndex, a cancellable disk-backed SQLite snapshot so a
        //     directory of 100,000 entries is served as keyset-paginated pages
        //     instead of being held in memory or rescanned per page.
        // 96/1.0.80: file access at any time. The reporting loop never took a
        //     wake lock, so with the screen off the CPU suspended and
        //     Thread.sleep did not bring it back: Fleet's own log shows an idle
        //     device reporting roughly once a minute instead of the five
        //     seconds it is asked for, and the file channel -- whose keep-alive
        //     pings live on the same loop -- being torn down by an idle timeout
        //     every few minutes. Files therefore only worked while somebody was
        //     using the device, which is the opposite of a managed DPC's job.
        //     HeartbeatService now holds a partial wake lock for as long as it
        //     runs, so both the cadence and the channel survive the screen
        //     going off.
        // 97/1.0.81: a reset token the platform never took is re-armed, even on a
        //     device that has a credential. The re-arm decision used to be "the
        //     token is not active and nothing is protecting the device", on the
        //     reasoning that an inactive token on an unlocked device must have
        //     been lost. That missed the other way the platform can lack it: it
        //     was never handed one. Every set is a replacement that disarms
        //     whatever token is already in place, so a set the platform refused
        //     leaves the app holding bytes the platform has never seen -- and on
        //     a device with a credential that state was reported as "waiting for
        //     the user to confirm", where no confirmation could ever come. Every
        //     passcode command stayed refused, and the dashboard asked for an
        //     unlock that could not help, which is what a person experiences as
        //     "I unlocked it and it still does not work". A refusal is also now
        //     reported ahead of that advice, so the two states are told apart by
        //     the platform's own words instead of by a guess.
        // 98/1.0.82: the escrow refusal now says what it means. The reset-password
        //     token lives in escrow data that Android writes once, when the user
        //     is created, and destroys permanently if the device is provisioned
        //     and unmanaged at that moment; recreating it needs reinitialising the
        //     synthetic password, which the framework refuses, so it is gone for
        //     good. The old reason told administrators to set a passcode in the
        //     device's settings once, on the theory that a passcode is what
        //     creates escrow data. It does not, and that advice could not change
        //     the outcome on any device it appeared on. The reason now rules
        //     Fleet out and names the only place the lock can be changed.
        // 99/1.0.83: adds signed configuration updates. A device can now be
        // moved to a different Fleet address without re-enrolling: a signed
        // `fleetdpc://config/update` link, delivered over the command channel
        // or typed/scanned locally, is verified against a key compiled into
        // this build, then applied only after the new server confirms it
        // recognises the device's existing credentials. Nothing about device
        // identity, the enrollment secret or Device Owner changes, and a link
        // for a server the device cannot authenticate to is refused rather
        // than silently re-enrolling it.
        // 100/1.0.84: spreads the reporting cadence. Every device was armed with
        // the same interval, so a batch configuration update made the whole
        // fleet wait the same two seconds and then reach the newly configured
        // server together. The wait now carries a bounded, additive jitter.
        // 101/1.0.85: version-only bump for an in-place upgrade from 1.0.84.
        // 102/1.0.86: launch_app handler extraction; no command protocol change.
        // 103/1.0.87: dismiss_notification handler extraction; no wire change.
        // 104/1.0.88: set_app_suspended handler extraction; no wire change.
        // 105/1.0.89: set_app_enabled handler extraction; no wire change.
        // 106/1.0.90: telephony inventory collector extraction; no wire change.
        // 107/1.0.91: battery inventory collector extraction; no wire change.
        // 108/1.0.92: hardware and Wi-Fi network inventory extractions; no inventory schema change.
        // 109/1.0.93: RAM and storage inventory extractions; no inventory schema change.
        // 110/1.0.94: read-only OS version inventory extraction; no inventory schema change.
        // 111/1.0.95: read-only file roots/access response extraction; no protocol change.
        // 112/1.0.96: remote Accessibility input responsibility extraction; no protocol change.
        // 113/1.0.97: main catalog presentation decisions extraction; no UI redesign.
        // 114/1.0.98: final single-module package consolidation; no wire, schema,
        // Android component identity, persistence-key or session behavior change.
        // 116/1.0.100: restriction handlers and checksum-bound per-setting policy read-back.
        // Browser/application profile controls, preserving component and signing identity.
        // 135/1.0.106: require a unique Assignment-To during enrollment and carry it
        // through direct, work-profile and setup-wizard provisioning.
        // 136/1.0.107: persist/recheck Device Owner add-user, user-switch and logout restrictions.
        // 140/1.0.111: remotely managed factoryResetDisabled JSON policy.
        // 141/1.0.112: network/app reset restrictions and host network identity.
        // 142/1.0.113: best-effort, DPC-only app-preferences reset confirmation guard.
        // 143: bounded heartbeat calls/retries and network recovery without identity loss.
        // 144/1.0.115: separate USB file-transfer restriction from USB data signaling; avoid repeated port toggles.
        // 145/1.0.116: durable app-operation worker and bounded-memory large APK transfers; heartbeat stays responsive.
        // Whole-profile schedules use server-resolved UTC timelines and a monotonic anchor.

        // P4-04 / D-057: Keystore RFC 9421 GET unification, rotation-safe identity,
        // and visible managed Reset enrollment escape hatch (upgrade over v153).
        // 155/1.0.0: Keystore-by-default RFC 9421 HTTPS enrollment (zero static secret),
        // split /heartbeat + /inventory + GET /commands/pending, and structured 401 diagnostics.
        // 156/1.0.0: Android 11+ (API 30+) Device Owner setUserControlDisabledPackages for com.fleet.dpc.
        // 157/1.0.0: Adaptive remote control FPS & slow-link backpressure controller.
        // 158/1.0.0: On-demand Keystore-safe scoped file sessions (start_file_session/stop_file_session).
        // 159/1.0.0: Auto-unenroll on signed 401 host_revoked; 5-tap Admin tools dialog.
        // 160/1.0.0: Offload WakeConnection & channel socket close off Android Main Thread.
        // 161/1.0.0: Clear enrollment inputs on unenroll; Device Owner Build.getSerial(), system_update_status, top-level IMEI, boot time.
        versionCode = 161
        versionName = "1.0.0"
    }

    sourceSets.named("main") {
        res.srcDir("pki-res")
    }

    signingConfigs {
        create("fleetRelease") {
            if (releaseKeystore != null && releaseKeystorePassword != null) {
                storeFile = file(releaseKeystore)
                storePassword = releaseKeystorePassword
                keyAlias = "fleet-dpc"
                keyPassword = releaseKeystorePassword
            }
        }
    }

    buildTypes {
        if (unsignedRelease) {
            debug {
                signingConfig = null
            }
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (unsignedRelease) {
                null
            } else if (releaseKeystore != null && releaseKeystorePassword != null) {
                signingConfigs.getByName("fleetRelease")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

// AGP resolves Lint in an isolated classpath, separate from both the plugin
// classpath and the application. Keep its known affected libraries patched too.
configurations.named("androidLintTool") {
    resolutionStrategy.eachDependency {
        val patched = mapOf(
            "com.google.guava:guava" to "33.8.0-jre",
            "org.apache.commons:commons-lang3" to "3.22.0",
            "org.apache.httpcomponents:httpclient" to "4.5.14",
            "org.bouncycastle:bcprov-jdk18on" to "1.87",
            "org.bouncycastle:bcpkix-jdk18on" to "1.87",
            "org.bouncycastle:bcutil-jdk18on" to "1.87",
        )
        patched["${requested.group}:${requested.name}"]?.let {
            useVersion(it)
            because("Patched, build-only Lint dependencies")
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okio:okio:3.18.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}
