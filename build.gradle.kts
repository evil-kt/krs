plugins {
    base
    kotlin("jvm") version "2.5.0" apply false
}

tasks.check { dependsOn(":compiler:check", ":experiments:check") }
