// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.sshj)
    implementation(libs.bouncycastle.prov)
    implementation(libs.bouncycastle.pkix)

    // Fake NAS, test files and an embedded SFTP server, shared with the app's tests.
    testFixturesImplementation(libs.sshd.sftp)
    testFixturesImplementation(libs.sshd.core)
    testFixturesImplementation(libs.sshj)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sshd.sftp)
    testImplementation(libs.sshd.core)
    testImplementation(libs.slf4j.simple)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
}

// Manual testing: a local SFTP "NAS" on port 2222 (reachable from the Android emulator as 10.0.2.2:2222).
tasks.register<JavaExec>("runTestNas") {
    group = "verification"
    description = "Runs an embedded SFTP server for manual testing of the app."
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("io.github.dewitweb.nasbackup.core.testing.TestNasMainKt")
    workingDir = layout.buildDirectory.dir("test-nas").get().asFile.also { it.mkdirs() }
    args = listOf("root", "2222")
}

// Manual test of the NAS trash on a real NAS: collects the program, so that it runs in a terminal with a hidden password.
// Then run: java -cp "backup-core/build/nas-trash-test/lib/*" io.github.dewitweb.nasbackup.core.testing.NasTrashTestMainKt
tasks.register<Sync>("nasTrashTest") {
    group = "verification"
    description = "Prepares the NAS trash test program in build/nas-trash-test/lib."
    from(tasks.jar, tasks.named("testFixturesJar"), configurations["testFixturesRuntimeClasspath"])
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into(layout.buildDirectory.dir("nas-trash-test/lib"))
}
