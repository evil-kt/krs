plugins { kotlin("jvm") }

kotlin { jvmToolchain(21) }

dependencies {
    testImplementation(project(":compiler"))
    testImplementation("dev.evilkt.kcore:jvm")
    testImplementation("dev.evilkt.kcore:compiler")
    testImplementation("dev.evilkt.kcore:type")
    testImplementation(kotlin("compiler-embeddable"))
    testImplementation(kotlin("test"))
    testImplementation("com.google.code.gson:gson:2.15.0")
}

tasks.test {
    maxHeapSize = "1536m"
    workingDir = projectDir
    val results = layout.buildDirectory.dir("results/krs")
    systemProperty("krs.results", results.get().asFile.absolutePath)
    inputs.files("interop", "inference", "cycles")
    inputs.dir("lifetimes")
    outputs.dir(results)
    // Each run verifies the actual rustc and rustfmt selected by the caller.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Local Rust toolchain is external to Gradle") { true }
    testLogging { events("passed", "failed") }
}
