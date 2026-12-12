package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Build
import android.util.Log

/**
 * The device owner's own password requirements, and the checks that decide
 * whether a passcode an administrator picked can actually be set.
 *
 * A device owner is the only party that can set these, which puts Fleet in an
 * unusual position: it is both the author of the policy and the thing asking
 * whether a passcode is acceptable. The two jobs pull in opposite directions, so
 * they are kept strictly apart here.
 *
 *  - Setting or replacing a passcode *validates* against the policy and reports
 *    precisely what is wrong. Silently weakening a policy an administrator
 *    configured would make Fleet's "the passcode was set" meaningless.
 *  - Removing a passcode has to do the opposite. An empty credential still has
 *    to pass the owner's requirements on some builds, so a policy that forbids
 *    one has to be relaxed for the duration of the reset and then put back. The
 *    restore is what keeps a temporary step from becoming permanent policy.
 */
object PasswordPolicy {

    private const val TAG = "PasswordPolicy"

    /**
     * A snapshot of the device owner's password requirements. Held as a value so
     * a policy can be restored exactly as it was found after a temporary change.
     */
    data class Policy(
        val quality: Int = DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED,
        val minLength: Int = 0,
        val minUpperCase: Int = 0,
        val minLowerCase: Int = 0,
        val minLetters: Int = 0,
        val minNumeric: Int = 0,
        val minSymbols: Int = 0,
        val minNonLetter: Int = 0,
        val complexity: Int = DevicePolicyManager.PASSWORD_COMPLEXITY_NONE,
    ) {
        /**
         * Whether this policy would refuse a credential of no length.
         *
         * Every per-class minimum counts. A device requiring "at least one
         * number" refuses a credential containing none just as surely as one
         * requiring eight characters, so leaving these out would report the
         * policy as permitting an empty credential when it does not, and the
         * clear would then fail against a requirement nobody relaxed.
         */
        val forbidsEmpty: Boolean
            get() = minLength > 0 ||
                complexity != DevicePolicyManager.PASSWORD_COMPLEXITY_NONE ||
                minUpperCase > 0 || minLowerCase > 0 || minLetters > 0 ||
                minNumeric > 0 || minSymbols > 0 || minNonLetter > 0
    }

    /** Quality constants as a stable name, so an error can quote one. */
    fun qualityName(quality: Int): String = when (quality) {
        DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED -> "unspecified"
        DevicePolicyManager.PASSWORD_QUALITY_BIOMETRIC_WEAK -> "biometric-weak"
        DevicePolicyManager.PASSWORD_QUALITY_SOMETHING -> "something"
        DevicePolicyManager.PASSWORD_QUALITY_NUMERIC -> "numeric"
        DevicePolicyManager.PASSWORD_QUALITY_NUMERIC_COMPLEX -> "numeric-complex"
        DevicePolicyManager.PASSWORD_QUALITY_ALPHABETIC -> "alphabetic"
        DevicePolicyManager.PASSWORD_QUALITY_ALPHANUMERIC -> "alphanumeric"
        DevicePolicyManager.PASSWORD_QUALITY_COMPLEX -> "complex"
        else -> "quality($quality)"
    }

    private fun complexityName(complexity: Int): String = when (complexity) {
        DevicePolicyManager.PASSWORD_COMPLEXITY_NONE -> "none"
        DevicePolicyManager.PASSWORD_COMPLEXITY_LOW -> "low"
        DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM -> "medium"
        DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH -> "high"
        else -> "complexity($complexity)"
    }

    fun read(dpm: DevicePolicyManager, admin: ComponentName): Policy {
        val policy = Policy(
            quality = readQuietly("getPasswordQuality") { dpm.getPasswordQuality(admin) }
                ?: DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED,
            minLength = readQuietly("getPasswordMinimumLength") { dpm.getPasswordMinimumLength(admin) } ?: 0,
            minUpperCase = readQuietly("getPasswordMinimumUpperCase") { dpm.getPasswordMinimumUpperCase(admin) } ?: 0,
            minLowerCase = readQuietly("getPasswordMinimumLowerCase") { dpm.getPasswordMinimumLowerCase(admin) } ?: 0,
            minLetters = readQuietly("getPasswordMinimumLetters") { dpm.getPasswordMinimumLetters(admin) } ?: 0,
            minNumeric = readQuietly("getPasswordMinimumNumeric") { dpm.getPasswordMinimumNumeric(admin) } ?: 0,
            minSymbols = readQuietly("getPasswordMinimumSymbols") { dpm.getPasswordMinimumSymbols(admin) } ?: 0,
            minNonLetter = readQuietly("getPasswordMinimumNonLetter") { dpm.getPasswordMinimumNonLetter(admin) } ?: 0,
        )
        // The complexity getters are single-argument, because the requirement is
        // read for the calling user rather than for a named admin.
        val complexity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            readQuietly("getRequiredPasswordComplexity") { dpm.getRequiredPasswordComplexity() }
                ?: DevicePolicyManager.PASSWORD_COMPLEXITY_NONE
        } else {
            DevicePolicyManager.PASSWORD_COMPLEXITY_NONE
        }
        return policy.copy(complexity = complexity)
    }

    private inline fun <T> readQuietly(what: String, block: () -> T): T? =
        runCatching(block).onFailure { Log.w(TAG, "could not read $what", it) }.getOrNull()

    /**
     * Everything in [policy] that [password] fails, phrased for an administrator
     * who is about to change a PIN and wants to know why it was refused.
     */
    fun violations(policy: Policy, password: String): List<String> {
        val problems = mutableListOf<String>()

        if (password.length < policy.minLength) {
            problems += "it is ${password.length} characters and this device's policy requires at least ${policy.minLength}"
        }
        if (count(password) { it.isDigit() } < policy.minNumeric) {
            problems += "it needs at least ${policy.minNumeric} number(s) and has ${count(password) { it.isDigit() }}"
        }
        if (count(password) { it.isLetter() } < policy.minLetters) {
            problems += "it needs at least ${policy.minLetters} letter(s) and has ${count(password) { it.isLetter() }}"
        }
        if (count(password) { it.isUpperCase() } < policy.minUpperCase) {
            problems += "it needs at least ${policy.minUpperCase} uppercase letter(s)"
        }
        if (count(password) { it.isLowerCase() } < policy.minLowerCase) {
            problems += "it needs at least ${policy.minLowerCase} lowercase letter(s)"
        }
        if (count(password) { !it.isLetterOrDigit() && !it.isWhitespace() } < policy.minSymbols) {
            problems += "it needs at least ${policy.minSymbols} symbol(s)"
        }
        if (count(password) { !it.isLetterOrDigit() } < policy.minNonLetter) {
            problems += "it needs at least ${policy.minNonLetter} non-letter character(s)"
        }

        // Quality and complexity describe the shape of a credential that exists.
        // Holding a credential of zero length to them would mean a device could
        // never have its screen lock removed, which is the one thing an empty
        // string is ever passed in for. The requirements that still apply to it --
        // the length and the per-class minimums above -- are checked first, so a
        // relaxation that failed to reach one of those is still reported rather
        // than quietly passed over.
        if (password.isEmpty()) return problems

        // Quality classes are the pre-Android-8 way of expressing "must look
        // like one of these", and are still what a device owner inherits from a
        // profile even on newer releases, so they are checked independently of
        // complexity.
        if (!satisfiesQuality(policy.quality, password)) {
            problems += "this device's policy requires a ${qualityName(policy.quality)} passcode"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val needed = when (policy.complexity) {
                DevicePolicyManager.PASSWORD_COMPLEXITY_LOW -> 1
                DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM -> 2
                DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH -> 3
                else -> 0
            }
            if (needed > 0) {
                val classes = sequenceClasses(password)
                if (classes < needed) {
                    problems += "this device's policy requires ${complexityName(policy.complexity)} " +
                        "complexity: a mix of at least $needed of lowercase, uppercase, numbers " +
                        "and symbols. It uses $classes."
                }
            }
        }
        return problems
    }

    private fun satisfiesQuality(quality: Int, password: String): Boolean = when (quality) {
        DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED,
        DevicePolicyManager.PASSWORD_QUALITY_BIOMETRIC_WEAK,
        -> true

        DevicePolicyManager.PASSWORD_QUALITY_SOMETHING -> password.isNotEmpty()

        DevicePolicyManager.PASSWORD_QUALITY_NUMERIC ->
            password.isNotEmpty() && password.all { it.isDigit() }

        DevicePolicyManager.PASSWORD_QUALITY_NUMERIC_COMPLEX ->
            password.isNotEmpty() &&
                password.any { it.isDigit() } &&
                password.any { !it.isDigit() }

        DevicePolicyManager.PASSWORD_QUALITY_ALPHABETIC ->
            password.isNotEmpty() && password.all { it.isLetter() }

        DevicePolicyManager.PASSWORD_QUALITY_ALPHANUMERIC ->
            password.isNotEmpty() &&
                password.any { it.isLetter() } &&
                password.any { it.isDigit() }

        DevicePolicyManager.PASSWORD_QUALITY_COMPLEX ->
            password.isNotEmpty() &&
                password.any { it.isUpperCase() } &&
                password.any { it.isLowerCase() } &&
                password.any { it.isDigit() }

        // An unrecognised level is treated as "cannot prove it passes" rather
        // than as a pass, so a vendor-specific quality blocks the change instead
        // of silently accepting something the device may refuse moments later.
        else -> false
    }

    private inline fun count(password: String, predicate: (Char) -> Boolean) =
        password.count(predicate)
    /**
     * How many of Android's four character classes a passcode uses. Android
     * counts "sequences" rather than classes, so a password made only of letters
     * scores 1 however many letters it has; that is the behaviour reproduced
     * here, since a stricter count would let Fleet accept a passcode the device
     * is about to refuse.
     */
    private fun sequenceClasses(password: String): Int {
        var classes = 0
        if (password.any { it.isLowerCase() }) classes++
        if (password.any { it.isUpperCase() }) classes++
        if (password.any { it.isDigit() }) classes++
        if (password.any { !it.isLetterOrDigit() && !it.isWhitespace() }) classes++
        return classes
    }

    /**
     * Applies an administrator's requested requirements, ignoring any field the
     * request left out so a partial request does not quietly reset the rest.
     * Returns the policy that is now in force.
     */
    /**
     * The per-class minimums, which are applied after the length because the
     * platform validates a per-class minimum against the minimum length: asking
     * for four digits under a two-character minimum is refused outright.
     */
    class Minimums(
        val digits: Int? = null,
        val letters: Int? = null,
        val symbols: Int? = null,
        val nonLetter: Int? = null,
        val upperCase: Int? = null,
        val lowerCase: Int? = null,
    ) {
        val isEmpty: Boolean
            get() = digits == null && letters == null && symbols == null &&
                nonLetter == null && upperCase == null && lowerCase == null

        companion object {
            /** Android's own limit on a per-class minimum. */
            const val MAX_PER_CLASS = 20
        }
    }

    /**
     * Applies an administrator's requested requirements, ignoring any field the
     * request left out so a partial request does not quietly reset the rest.
     * Returns the policy that is now in force.
     *
     * The order is not incidental. Minimum length is validated against quality
     * ("password quality should be at least 131072 for setPasswordMinimumLength"),
     * and each per-class minimum is validated against the minimum length, so the
     * order has to be quality, then length, then classes. Applying them in any
     * other sequence produces a platform rejection that reads like a bad value
     * rather than a sequencing mistake.
     */
    fun apply(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        quality: Int?,
        minLength: Int?,
        complexity: Int?,
        minimums: Minimums = Minimums(),
    ): Policy {
        // The platform validates password requirements against the quality
        // level, and the bar differs per requirement:
        //
        //   - setPasswordMinimumLength needs at least PASSWORD_QUALITY_NUMERIC
        //     when the minimum is 0, because a zero length under an unspecified
        //     quality is a contradiction.
        //   - every setPasswordMinimum<Characters> call needs at least
        //     PASSWORD_QUALITY_COMPLEX, whatever the value being set, including
        //     zero. A device observed answering "password quality should be at
        //     least 393216 for setPasswordMinimumNumeric" -- 393216 being
        //     COMPLEX -- when a per-class minimum of zero was requested under an
        //     unspecified quality.
        //
        // Both are raised as preconditions rather than reported, because the
        // administrator asked for the requirement to change and the platform
        // makes the quality a precondition of that. The original quality is
        // logged so the change is not silent, and the policy is read back and
        // returned, so the caller reports what is actually in force rather than
        // what was asked for.
        val wantsPerClass = !minimums.isEmpty
        val needsComplex = wantsPerClass

        if (quality != null) {
            dpm.setPasswordQuality(admin, quality)
        }

        val effective = quality ?: read(dpm, admin).quality

        if (minLength != null) {
            if (minLength == 0 && effective < DevicePolicyManager.PASSWORD_QUALITY_NUMERIC) {
                Log.w(TAG, "raising password quality to numeric: a zero minimum length requires it")
                dpm.setPasswordQuality(admin, DevicePolicyManager.PASSWORD_QUALITY_NUMERIC)
            }
            dpm.setPasswordMinimumLength(admin, minLength)
        }

        if (needsComplex && effective < DevicePolicyManager.PASSWORD_QUALITY_COMPLEX) {
            Log.w(TAG, "raising password quality to complex: the platform requires it to set any per-class minimum")
            dpm.setPasswordQuality(admin, DevicePolicyManager.PASSWORD_QUALITY_COMPLEX)
        }

        minimums.digits?.let { dpm.setPasswordMinimumNumeric(admin, it) }
        minimums.letters?.let { dpm.setPasswordMinimumLetters(admin, it) }
        minimums.symbols?.let { dpm.setPasswordMinimumSymbols(admin, it) }
        minimums.nonLetter?.let { dpm.setPasswordMinimumNonLetter(admin, it) }
        minimums.upperCase?.let { dpm.setPasswordMinimumUpperCase(admin, it) }
        minimums.lowerCase?.let { dpm.setPasswordMinimumLowerCase(admin, it) }

        // Put the quality back if it was only raised to satisfy the platform's
        // precondition and the administrator never asked for it.
        //
        // COMPLEX is a heavy requirement to leave lying around: it demands an
        // uppercase letter, a lowercase letter and a digit from every future
        // passcode. An administrator who asked to *relax* a per-class minimum to
        // zero, and left quality untouched, must not be left with a harsher
        // policy than before as a side effect of relaxing one. When they did name
        // a quality it is left alone, because that was the instruction.
        if (quality == null && needsComplex && effective < DevicePolicyManager.PASSWORD_QUALITY_COMPLEX) {
            runCatching { dpm.setPasswordQuality(admin, effective) }
                .onFailure { Log.w(TAG, "could not return the password quality to $effective", it) }
        }

        if (complexity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dpm.setRequiredPasswordComplexity(complexity)
        }
        return read(dpm, admin)
    }

    /**
     * Lowers the requirements just far enough for an empty credential to be
     * accepted, and returns the policy to put back afterwards. Callers must
     * always pass the result to [restore], even on the failure path, so a
     * rejected clear does not leave the device permanently unlocked by policy.
     *
     * The relaxation is read back afterwards and anything that did not take is
     * returned as [unrelaxable]. Reporting it is the point: the platform refuses
     * password-policy changes for reasons that vary by build, and a refusal that
     * is only written to a log is indistinguishable from a success until the
     * clear fails for reasons that no longer explain why. Naming it turns the
     * next failure into something an administrator can act on.
     */
    fun relaxForEmpty(dpm: DevicePolicyManager, admin: ComponentName): Policy {
        val original = read(dpm, admin)
        if (!original.forbidsEmpty) return original
        Log.w(TAG, "relaxing the password policy to allow an empty credential: $original")
        // The order is forced by the platform's own validation, not by taste.
        //
        // A minimum length of 0 is only accepted alongside a real quality level,
        // so quality goes first. Each per-class minimum is validated against the
        // minimum length, so they have to be zeroed while the length is still the
        // original one (zero satisfies any minimum) rather than after it drops to
        // 0 and the pair becomes "at least 1 digit under a 0 character minimum",
        // which is refused.
        runCatching { dpm.setPasswordQuality(admin, DevicePolicyManager.PASSWORD_QUALITY_NUMERIC) }
            .onFailure { Log.w(TAG, "could not lower the password quality", it) }
        relaxMinimums(dpm, admin, Minimums(0, 0, 0, 0, 0, 0))
        runCatching { dpm.setPasswordMinimumLength(admin, 0) }
            .onFailure { Log.w(TAG, "could not lower the minimum password length", it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { dpm.setRequiredPasswordComplexity(DevicePolicyManager.PASSWORD_COMPLEXITY_NONE) }
                .onFailure { Log.w(TAG, "could not lower the password complexity", it) }
        }
        return original
    }

    /**
     * What [relaxForEmpty] could not lower, read back from the device.
     *
     * A field counts as stuck only when it is still exactly the value the
     * original policy had, so a value the platform changed for its own reasons
     * is not reported as a failure. Empty means nothing is standing in the way
     * of an empty credential; anything listed is a requirement still in force,
     * and the caller is expected to name it in the failure it reports rather
     * than letting the reset be refused later for a reason nobody kept.
     */
    fun unrelaxable(dpm: DevicePolicyManager, admin: ComponentName, original: Policy): List<String> {
        val current = read(dpm, admin)
        val stuck = mutableListOf<String>()

        fun stuckAt(name: String, before: Int, after: Int) {
            if (before != 0 && after == before) stuck += "$name (still $after)"
        }

        stuckAt("minimum length", original.minLength, current.minLength)
        stuckAt("minimum digits", original.minNumeric, current.minNumeric)
        stuckAt("minimum letters", original.minLetters, current.minLetters)
        stuckAt("minimum symbols", original.minSymbols, current.minSymbols)
        stuckAt("minimum non-letter characters", original.minNonLetter, current.minNonLetter)
        stuckAt("minimum uppercase", original.minUpperCase, current.minUpperCase)
        stuckAt("minimum lowercase", original.minLowerCase, current.minLowerCase)

        if (original.quality != current.quality) {
            stuck += "password quality (still ${qualityName(current.quality)})"
        }
        return stuck
    }

    /** Puts back a policy captured by [relaxForEmpty]. Best effort by design. */
    fun restore(dpm: DevicePolicyManager, admin: ComponentName, policy: Policy) {
        // The reverse ordering, for the same validation reasons. The per-class
        // minimums go back last, once the length is what it was, so each one is
        // restored into a minimum length that can accommodate it.
        runCatching { dpm.setPasswordMinimumLength(admin, policy.minLength) }
            .onFailure {
                // Expected when the original policy was "unspecified quality, no
                // minimum". The resulting state is the original one, so this is
                // logged at warning level rather than treated as a failure.
                Log.w(TAG, "could not restore the minimum password length exactly", it)
            }
        runCatching { dpm.setPasswordQuality(admin, policy.quality) }
            .onFailure { Log.w(TAG, "could not restore the password quality", it) }
        relaxMinimums(
            dpm,
            admin,
            Minimums(
                digits = policy.minNumeric,
                letters = policy.minLetters,
                symbols = policy.minSymbols,
                nonLetter = policy.minNonLetter,
                upperCase = policy.minUpperCase,
                lowerCase = policy.minLowerCase,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { dpm.setRequiredPasswordComplexity(policy.complexity) }
                .onFailure { Log.w(TAG, "could not restore the password complexity", it) }
        }
    }

    /**
     * Writes the per-class minimums, each independently. They are not a set the
     * platform validates as a group, so one refusal must not stop the rest from
     * being written -- each is reported and the others still attempted.
     */
    private fun relaxMinimums(dpm: DevicePolicyManager, admin: ComponentName, m: Minimums) {
        val setters = listOf(
            "minimum digits" to { v: Int -> dpm.setPasswordMinimumNumeric(admin, v) },
            "minimum letters" to { v: Int -> dpm.setPasswordMinimumLetters(admin, v) },
            "minimum symbols" to { v: Int -> dpm.setPasswordMinimumSymbols(admin, v) },
            "minimum non-letters" to { v: Int -> dpm.setPasswordMinimumNonLetter(admin, v) },
            "minimum uppercase" to { v: Int -> dpm.setPasswordMinimumUpperCase(admin, v) },
            "minimum lowercase" to { v: Int -> dpm.setPasswordMinimumLowerCase(admin, v) },
        )
        val values = listOf(m.digits, m.letters, m.symbols, m.nonLetter, m.upperCase, m.lowerCase)
        setters.forEachIndexed { i, (label, setter) ->
            val value = values[i] ?: return@forEachIndexed
            runCatching { setter(value) }
                .onFailure { Log.w(TAG, "could not set the $label", it) }
        }
    }
}
