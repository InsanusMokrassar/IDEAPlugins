plugins { java }

sourceSets.main { java.setSrcDirs(listOf("src")) }

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

val testBootstrap = tasks.register<Exec>("testBootstrap") {
    group = "verification"
    description = "Exercise bundled analyzer extraction and cache repair with a real JVM."
    workingDir(rootProject.projectDir)
    commandLine("python3", "-m", "unittest", "discover", "-s", "openidea/runtime/tests", "-p", "*_test.py", "-v")
}

tasks.check { dependsOn(testBootstrap) }
