import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

application {
    mainClass.set("com.curtaintranslator.desktop.MainKt")
    applicationDefaultJvmArgs = listOf(
        "-Dfile.encoding=UTF-8",
        "-Dsun.java2d.noddraw=true",
    )
}

val nativeOcrSource = layout.projectDirectory.file("src/main/native/WinOcrHelper.cs")
val nativeOcrExe = layout.buildDirectory.file("native/win-ocr-helper.exe")

val compileWinOcrHelper by tasks.registering(Exec::class) {
    description = "Compiles the native Windows.Media.Ocr persistent stdio worker via built-in .NET csc.exe"
    group = "build"
    inputs.file(nativeOcrSource)
    outputs.file(nativeOcrExe)

    onlyIf {
        System.getProperty("os.name").lowercase().contains("windows") &&
            nativeOcrSource.asFile.exists()
    }

    doFirst {
        nativeOcrExe.get().asFile.parentFile.mkdirs()
    }

    val frameworkDir = "C:\\Windows\\Microsoft.NET\\Framework64\\v4.0.30319"
    val winMetaDir = "C:\\Windows\\System32\\WinMetadata"
    commandLine(
        "$frameworkDir\\csc.exe",
        "/nologo",
        "/optimize+",
        "/target:exe",
        "/platform:x64",
        "/out:${nativeOcrExe.get().asFile.absolutePath}",
        "/r:$frameworkDir\\System.Runtime.dll",
        "/r:$frameworkDir\\System.Runtime.WindowsRuntime.dll",
        "/r:$frameworkDir\\System.Runtime.InteropServices.WindowsRuntime.dll",
        "/r:$winMetaDir\\Windows.Foundation.winmd",
        "/r:$winMetaDir\\Windows.Globalization.winmd",
        "/r:$winMetaDir\\Windows.Graphics.winmd",
        "/r:$winMetaDir\\Windows.Media.winmd",
        "/r:$winMetaDir\\Windows.Storage.winmd",
        nativeOcrSource.asFile.absolutePath,
    )
}

tasks.named("processResources") {
    dependsOn(compileWinOcrHelper)
}

distributions {
    main {
        contents {
            from(compileWinOcrHelper) {
                into("bin")
            }
        }
    }
}

val stageRuntime by tasks.registering(Sync::class) {
    description = "Stages runnable JARs and win-ocr-helper.exe into build/dist-current for lock-free PC launches"
    group = "distribution"
    dependsOn(tasks.named("jar"), compileWinOcrHelper)
    into(layout.buildDirectory.dir("dist-current"))
    from(tasks.named("jar")) { into("lib") }
    from(configurations.runtimeClasspath) { into("lib") }
    from(compileWinOcrHelper) { into("bin") }
}

// Tests, benches and replays write their session logs under build/logs, never into the user's logs.
fun logDirFor(name: String): String = layout.buildDirectory.dir("logs/$name").get().asFile.absolutePath

tasks.test {
    systemProperty("curtain.log.dir", logDirFor("test"))
}

tasks.register<JavaExec>("replayReading") {
    group = "verification"
    description = "Replays local OCR and overlay tracking on saved frames without a translation service"
    dependsOn(tasks.named("testClasses"), compileWinOcrHelper)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.curtaintranslator.desktop.qa.ReadingReplayKt")
    systemProperty("curtain.ocr.helper", nativeOcrExe.get().asFile.absolutePath)
    systemProperty("curtain.log.dir", logDirFor("replay"))
}

tasks.register<JavaExec>("benchReading") {
    group = "verification"
    description = "Benchmarks native OCR and typography on a deterministic local corpus"
    dependsOn(tasks.named("testClasses"), compileWinOcrHelper)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.curtaintranslator.desktop.qa.BenchRunnerKt")
    systemProperty("curtain.ocr.helper", nativeOcrExe.get().asFile.absolutePath)
    systemProperty("curtain.bench.root", layout.buildDirectory.dir("bench").get().asFile.absolutePath)
    systemProperty("curtain.log.dir", logDirFor("bench"))
    systemProperty("java.awt.headless", "true")
}
