plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":vault"))
    implementation(project(":engine-ytdlp"))
    implementation(project(":media-transcode"))
    implementation(project(":export"))
    implementation(project(":workflow"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.okio)
}

compose.desktop {
    application {
        mainClass = "io.opencode.desktop.MainKt"
        nativeDistributions {
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Rpm,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Exe,
            )
            packageName = "OpenVaultMedia"
            packageVersion = "0.1.0"
            description = "Offline vault media downloader/converter"
            vendor = "OpenCode"
            linux { modules("jdk.security.auth") }
            windows { upgradeUuid = "c7f2b8a1-7d4c-4a7a-9d4f-2b7a1e4f9c01" }
        }
    }
}
