plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

version = "0.1.0"
kotlin { jvmToolchain(17) }
repositories {
    exclusiveContent {
        forRepository { google() }
        filter { includeGroupAndSubgroups("com.android.tools") }
    }
}

dependencies {
    implementation(libs.standalone.uast)
    implementation(libs.analysis.kotlin.stdlib)
    implementation(libs.analysis.kotlin.reflect)
    implementation(libs.gson)
}

// The exact Koin semantics are compiled for both IDEs. Only the standalone Analysis API
// entry-point aliases live here; no copy of the resolver or library contracts is maintained.
kotlin.sourceSets.main {
    kotlin.srcDir(rootProject.file("koin-dependency-navigation/src/main/kotlin"))
    kotlin.include(
        "dev/inmo/openidea/**",
        "org/jetbrains/kotlin/analysis/**",
        "dev/inmo/idea/koin/dependency/navigation/DiModel.kt",
        "dev/inmo/idea/koin/dependency/navigation/DiOperations.kt",
        "dev/inmo/idea/koin/dependency/navigation/DiResolver.kt",
        "dev/inmo/idea/koin/dependency/navigation/DiPsi.kt",
        "dev/inmo/idea/koin/dependency/navigation/adapters/MicroUtilsOperations.kt",
    )
}

val fixtureLibraries by configurations.creating
dependencies {
    fixtureLibraries(libs.koin.core)
    fixtureLibraries(libs.micro.utils.koin)
}

application {
    mainClass = "dev.inmo.openidea.cli.MainKt"
    applicationName = "idea-plugins-analyzer"
    applicationDefaultJvmArgs = listOf("-Xmx2g", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8")
}

distributions.main {
    contents {
        from(rootProject.file("openidea/gradle/export-model.gradle")) { into("tools") }
    }
}

tasks.test {
    maxHeapSize = "2g"
    systemProperty("java.awt.headless", "true")
    doFirst { systemProperty("koin.fixture.libraries", fixtureLibraries.asPath) }
    testLogging { events("failed", "skipped") }
}

apply(from = rootProject.file("openidea/runtime-bundle.gradle"))
