import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin { jvmToolchain(21) }

// JavaFX plays chat videos. Its jars are per platform: take the build host's, so the Windows CI job packages the
// Windows natives into the MSI and Linux test runs get Linux ones.
val javafxVersion = "21.0.5"
val javafxPlatform: String = System.getProperty("os.name").lowercase().let { os ->
    val arm = System.getProperty("os.arch").lowercase().let { it == "aarch64" || it == "arm64" }
    when {
        os.contains("win") -> "win"
        os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
        else -> if (arm) "linux-aarch64" else "linux"
    }
}

dependencies {
    implementation(project(":relay-client"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(libs.kotlinx.coroutines.swing)
    implementation("io.nayuki:qrcodegen:1.8.0")
    // Windows' GetLastInputInfo, for Away after 10 minutes without input (see Idle.kt).
    implementation("net.java.dev.jna:jna:5.9.0")
    for (module in listOf("base", "graphics", "media", "swing")) {
        implementation("org.openjfx:javafx-$module:$javafxVersion:$javafxPlatform")
    }

    testImplementation(testFixtures(project(":relay-client")))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(kotlin("test"))
    testImplementation(compose.desktop.uiTestJUnit4)
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
}

// The running app reads its own version from this resource (sent to the relay as Mjolnir-App-Version).
val generateAppVersion by tasks.registering {
    val version = rootProject.extra["mjolnirVersion"] as String
    val out = layout.buildDirectory.dir("generated/appVersion")
    inputs.property("version", version)
    outputs.dir(out)
    doLast {
        out.get().asFile.mkdirs()
        out.get().file("app-version.properties").asFile.writeText("version=$version\n")
    }
}
sourceSets.main { resources.srcDir(generateAppVersion) }

tasks.processResources {
    val relayUrl = (findProperty("mjolnir.relayUrl") as String?) ?: ""
    inputs.property("relayUrl", relayUrl)
    filesMatching("mjolnir.properties") { expand("relayUrl" to relayUrl) }
}

tasks.test { useJUnitPlatform() }

compose.desktop {
    application {
        mainClass = "app.mjolnir.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Mjolnir"
            packageVersion = rootProject.extra["mjolnirVersion"] as String
            description = "Send tabs and files between your phone and this PC"
            vendor = "Mjolnir"
            // Windows only, and only when desktop/share-target/build.ps1 ran first: what puts Mjolnir in the Share panel.
            appResourcesRootDir.set(layout.buildDirectory.dir("share-target"))
            // From suggestRuntimeModules, plus jdk.crypto.ec, which TLS (ECDHE) needs on JDK 21 but jdeps cannot see.
            // jdk.unsupported.desktop: JavaFX's Swing interop (JFXPanel) for the chat video player.
            modules("java.instrument", "java.management", "jdk.unsupported", "jdk.crypto.ec", "jdk.unsupported.desktop")
            windows {
                menuGroup = "Mjolnir"
                perUserInstall = true
                shortcut = true
                iconFile.set(project.file("src/main/resources/mjolnir.ico"))
                // Generated once; never change it, or upgrades install side by side.
                upgradeUuid = "4d1b4e02-79e1-44b8-9b45-0a822cce7a31"
            }
        }
    }
}
