plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation("dev.evilkt.kcore:k2")
    implementation("dev.evilkt.kcore:jvm")
    implementation(kotlin("compiler-embeddable"))
    implementation("com.google.code.gson:gson:2.15.0")
    testImplementation(kotlin("test"))
}

application {
    applicationName = "krs"
    mainClass.set("dev.evilkt.krs.cli.MainKt")
    applicationDistribution.from(rootProject.file("LICENSE"))
    // Keep Nightly optional. Build the host-specific wrapper only for --ast.
    applicationDistribution.from(rootProject.file("cargo/krs-rustc")) {
        include("src/**", "Cargo.*", "build.rs", "rust-toolchain.toml")
        into("rustc")
    }
    applicationDistribution.from(rootProject.file("stdlib")) { into("sdk/src") }
}

tasks.withType<Test>().configureEach {
    dependsOn(tasks.named("installDist"))
    maxHeapSize = "1536m"
    workingDir = rootProject.projectDir
    systemProperty("krs.cargo.offline", gradle.startParameter.isOffline)
    inputs.files(rootProject.fileTree("examples") { exclude("**/target/**") })
    inputs.files(rootProject.fileTree("cargo/krs-build") { exclude("target/**") })
    inputs.files(rootProject.fileTree("cargo/krs-rustc") { exclude("target/**") })
    inputs.dir(rootProject.file("experiments/interop"))
    testLogging { events("passed", "failed") }
    // The Rust toolchain is selected by PATH, independently of Gradle.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("External rustc") { true }
}

// Stable users need no compiler-private libraries for the default check.
tasks.test { exclude("**/AstCargoTest*") }

tasks.register<Test>("astTest") {
    group = "verification"
    description = "Exercise both rustc sessions on the pinned Nightly."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("**/AstCargoTest*")
}

tasks.processResources {
    from(rootProject.file("stdlib")) { into("krs/stdlib") }
}
