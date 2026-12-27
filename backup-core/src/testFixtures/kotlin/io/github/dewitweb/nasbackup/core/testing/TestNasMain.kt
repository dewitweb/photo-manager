// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch

/**
 * Runs [TestSftpServer] on a fixed port for manual testing (e.g. from the Android emulator via 10.0.2.2).
 * Usage: `./gradlew :backup-core:runTestNas` (optional args: `<root dir> <port>`).
 */
fun main(args: Array<String>) {
    val root: Path = Paths.get(args.getOrNull(0) ?: "build/test-nas/root").toAbsolutePath()
    val port = args.getOrNull(1)?.toInt() ?: 2222
    Files.createDirectories(root)
    val keyDir = Files.createDirectories(root.parent.resolve("keys"))
    val server = TestSftpServer(root, keyDir, port = port)
    println("Test NAS running on port ${server.port}")
    println("  root:        $root")
    println("  user:        ${TestSftpServer.USER}")
    println("  password:    ${TestSftpServer.PASSWORD}")
    println("  fingerprint: ${server.fingerprint}")
    println("From the Android emulator use address 10.0.2.2:${server.port}. Press Ctrl+C to stop.")
    Runtime.getRuntime().addShutdownHook(Thread { server.close() })
    CountDownLatch(1).await()
}
