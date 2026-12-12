buildscript {
    // Security fixes for AGP's build-only transitive dependencies. These do not
    // add libraries to the DPC APK or change its Google-free runtime.
    configurations.classpath {
        resolutionStrategy.eachDependency {
            val patched = mapOf(
                "com.google.guava:guava" to "33.8.0-jre",
                "org.apache.commons:commons-lang3" to "3.22.0",
                "org.bitbucket.b_c:jose4j" to "0.9.7",
                "org.bouncycastle:bcprov-jdk18on" to "1.87",
                "org.bouncycastle:bcpkix-jdk18on" to "1.87",
                "org.bouncycastle:bcutil-jdk18on" to "1.87",
                "org.jdom:jdom2" to "2.0.6.1",
            )
            patched["${requested.group}:${requested.name}"]?.let {
                useVersion(it)
                because("Patched compatible build-tool dependencies; see security validation evidence")
            }
        }
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}
