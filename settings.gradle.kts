pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories { mavenCentral() }
}

rootProject.name = "krs"
include(":compiler", ":experiments")

includeBuild(providers.gradleProperty("kcoreDir").getOrElse("../kCore")) {
    dependencySubstitution {
        substitute(module("dev.evilkt.kcore:k2")).using(project(":compiler:k2"))
        substitute(module("dev.evilkt.kcore:jvm")).using(project(":compiler:jvm"))
        substitute(module("dev.evilkt.kcore:compiler")).using(project(":compiler"))
        substitute(module("dev.evilkt.kcore:type")).using(project(":type"))
    }
}
