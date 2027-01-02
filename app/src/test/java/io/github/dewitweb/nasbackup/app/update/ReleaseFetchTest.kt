// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest

/** Release JSON, trusted fetching (hosts, redirects, statuses, limits) and the bounded, checked download. */
@RunWith(AndroidJUnit4::class)
class ReleaseFetchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun asset(name: String = "nas-backup-0.2.0-2.apk", tag: String = "v0.2.0", size: Long = 4, digest: String? = null) =
        JSONObject().put("name", name).put("size", size)
            .put("browser_download_url", "${UpdateSource.DOWNLOAD_PREFIX}$tag/$name")
            .apply { if (digest != null) put("digest", digest) }

    private fun release(vararg assets: JSONObject, tag: String = "v0.2.0", draft: Boolean = false, pre: Boolean = false) =
        JSONObject().put("tag_name", tag).put("draft", draft).put("prerelease", pre)
            .put("html_url", "${UpdateSource.RELEASES_PAGE}/tag/$tag")
            .put("assets", JSONArray().apply { assets.forEach { put(it) } }).toString()

    @Test
    fun `a published release with one well-named APK gives its version code and digest`() {
        val sha = "AB".repeat(32)
        val parsed = ReleaseParser.parse(release(asset(digest = "sha256:$sha"), JSONObject().put("name", "notes.txt")))
        val found = (parsed as ReleaseParse.Found).release
        assertEquals(2L, found.versionCode)
        assertEquals("0.2.0", found.versionName)
        assertEquals(4L, found.assetSize)
        assertEquals(sha.lowercase(), found.sha256)
        assertEquals("${UpdateSource.RELEASES_PAGE}/tag/v0.2.0", found.releaseUrl)
    }

    @Test
    fun `drafts, pre-releases, zero or two APKs and bad fields are refused`() {
        assertEquals(ReleaseParse.NotPublished, ReleaseParser.parse(release(asset(), draft = true)))
        assertEquals(ReleaseParse.NotPublished, ReleaseParser.parse(release(asset(), pre = true)))
        assertEquals(ReleaseParse.NoApk, ReleaseParser.parse(release()))
        assertEquals(ReleaseParse.AmbiguousApk, ReleaseParser.parse(release(asset(), asset("nas-backup-0.2.0-3.apk"))))
        assertTrue(ReleaseParser.parse("{not json") is ReleaseParse.Malformed)
        val bad = listOf(
            asset("photo-manager.apk"),
            asset("nas-backup-0.2.0-0.apk"),
            asset("nas-backup-0.2.0-9999999999.apk"),
            asset("nas-backup-0.2.0-2.apk", size = 0),
            asset("nas-backup-0.2.0-2.apk", size = ReleaseParser.MAX_APK_BYTES + 1),
            asset(digest = "sha256:1234"),
            asset(digest = "md5:" + "a".repeat(32)),
            asset().put("browser_download_url", "https://evil.example/nas-backup-0.2.0-2.apk"),
            asset().put("browser_download_url", "${UpdateSource.DOWNLOAD_PREFIX}v0.1.0/nas-backup-0.2.0-2.apk"),
        )
        bad.forEach { assertTrue(it.toString(), ReleaseParser.parse(release(it)) is ReleaseParse.Malformed) }
        assertTrue(ReleaseParser.parse(release(asset(tag = "../x"), tag = "../x")) is ReleaseParse.Malformed)
    }

    @Test
    fun `the photo-manager file name is accepted, but not mixed with the nas-backup one or similar names`() {
        val found = (ReleaseParser.parse(release(asset("photo-manager-0.3.0-4.apk", tag = "v0.3.0"), tag = "v0.3.0")) as ReleaseParse.Found).release
        assertEquals(4L, found.versionCode)
        assertEquals("0.3.0", found.versionName)
        assertEquals("${UpdateSource.DOWNLOAD_PREFIX}v0.3.0/photo-manager-0.3.0-4.apk", found.assetUrl)
        assertEquals(ReleaseParse.AmbiguousApk, ReleaseParser.parse(release(asset(), asset("photo-manager-0.2.0-2.apk"))))
        listOf("photomanager-0.3.0-4.apk", "xphoto-manager-0.3.0-4.apk", "Photo-Manager-0.3.0-4.apk").forEach {
            assertTrue(it, ReleaseParser.parse(release(asset(it))) is ReleaseParse.Malformed)
        }
    }

    /** Scripted answers per URL; records every request with its headers. */
    private class FakeTransport(private val answers: Map<String, () -> HttpResponse>) : HttpTransport {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()

        override fun get(url: URL, headers: Map<String, String>): HttpResponse {
            requests += url.toString() to headers
            return answers[url.toString()]?.invoke() ?: error("unexpected $url")
        }
    }

    private fun ok(body: ByteArray, headers: Map<String, String> = emptyMap()) =
        HttpResponse(200, { headers[it] }, ByteArrayInputStream(body))

    private fun ok(body: String) = ok(body.toByteArray())

    private fun redirect(to: String) = HttpResponse(302, { if (it == "Location") to else null }, ByteArrayInputStream(ByteArray(0)))

    private fun status(code: Int, headers: Map<String, String> = emptyMap()) = HttpResponse(code, { headers[it] }, ByteArrayInputStream(ByteArray(0)))

    private fun problem(block: () -> Unit): UpdateProblem {
        try {
            block()
        } catch (e: UpdateException) {
            return e.problem
        }
        fail("no UpdateException")
        error("unreachable")
    }

    @Test
    fun `the check sends no credentials and reports available, up to date and each failure precisely`() {
        val json = release(asset())
        val transport = FakeTransport(mapOf(UpdateSource.LATEST_URL to { ok(json) }))
        assertTrue(UpdateChecker(TrustedFetcher(transport)) { 1 }.check() is CheckResult.Available)
        assertTrue(UpdateChecker(TrustedFetcher(transport)) { 2 }.check() is CheckResult.UpToDate)
        transport.requests.forEach { (_, headers) -> assertFalse(headers.keys.any { it.equals("Authorization", ignoreCase = true) }) }

        fun check(answer: () -> HttpResponse) = UpdateChecker(TrustedFetcher(FakeTransport(mapOf(UpdateSource.LATEST_URL to answer)))) { 1 }.check()
        assertEquals(CheckResult.Failed(UpdateProblem.RATE_LIMITED), check { status(403, mapOf("x-ratelimit-remaining" to "0")) })
        assertEquals(CheckResult.Failed(UpdateProblem.RATE_LIMITED), check { status(429) })
        assertEquals(CheckResult.Failed(UpdateProblem.UNAVAILABLE), check { status(403) })
        assertEquals(CheckResult.Failed(UpdateProblem.NO_RELEASE), check { status(404) })
        assertEquals(CheckResult.Failed(UpdateProblem.UNAVAILABLE), check { status(503) })
        assertEquals(CheckResult.Failed(UpdateProblem.OFFLINE), check { throw UnknownHostException("api.github.com") })
        assertEquals(CheckResult.Failed(UpdateProblem.TIMEOUT), check { throw SocketTimeoutException() })
        assertEquals(CheckResult.Failed(UpdateProblem.NO_RELEASE), check { ok(release(asset(), pre = true)) })
        assertEquals(CheckResult.Failed(UpdateProblem.NO_APK), check { ok(release()) })
        assertEquals(CheckResult.Failed(UpdateProblem.AMBIGUOUS_APK), check { ok(release(asset(), asset("nas-backup-0.2.0-3.apk"))) })
        assertEquals(CheckResult.Failed(UpdateProblem.MALFORMED), check { ok("[]") })
        assertEquals(CheckResult.Failed(UpdateProblem.TOO_LARGE), check { ok(ByteArray(UpdateChecker.MAX_JSON_BYTES + 1) { ' '.code.toByte() }) })
    }

    @Test
    fun `redirects are followed only to trusted HTTPS hosts and at most five times`() {
        val start = "https://github.com/a"
        fun open(answers: Map<String, () -> HttpResponse>) = TrustedFetcher(FakeTransport(answers)).open(start, UpdateSource.DOWNLOAD_HOSTS)

        val chain = (0 until TrustedFetcher.MAX_REDIRECTS).associate { i ->
            val from = if (i == 0) start else "https://objects.githubusercontent.com/$i"
            from to { redirect("https://objects.githubusercontent.com/${i + 1}") }
        } + ("https://objects.githubusercontent.com/${TrustedFetcher.MAX_REDIRECTS}" to { ok("x") })
        assertEquals(200, open(chain).code)

        val tooMany = chain + ("https://objects.githubusercontent.com/${TrustedFetcher.MAX_REDIRECTS}" to { redirect("/again") })
        assertEquals(UpdateProblem.UNTRUSTED_REDIRECT, problem { open(tooMany + ("https://objects.githubusercontent.com/again" to { ok("x") })) })

        listOf(
            "http://objects.githubusercontent.com/x",
            "https://evil.example/x",
            "https://github.com.evil.example/x",
            "https://user@github.com/x",
            "https://github.com:8443/x",
        ).forEach { target ->
            assertEquals(target, UpdateProblem.UNTRUSTED_REDIRECT, problem { open(mapOf(start to { redirect(target) })) })
        }
        assertEquals(UpdateProblem.UNTRUSTED_REDIRECT, problem { TrustedFetcher(FakeTransport(emptyMap())).open("https://evil.example/", UpdateSource.API_HOSTS) })
    }

    private fun downloadRelease(bytes: ByteArray, size: Long = bytes.size.toLong(), sha: String? = null) = ReleaseInfo(
        2, "0.2.0", "v0.2.0", UpdateSource.RELEASES_PAGE, "${UpdateSource.DOWNLOAD_PREFIX}v0.2.0/nas-backup-0.2.0-2.apk", size, sha,
    )

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun downloader(body: () -> HttpResponse) =
        ApkDownloader(TrustedFetcher(FakeTransport(mapOf("${UpdateSource.DOWNLOAD_PREFIX}v0.2.0/nas-backup-0.2.0-2.apk" to body))), tmp.root.resolve("update"))

    @Test
    fun `a download is kept only when size and digest match, and failures leave no file`() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val good = downloader { ok(bytes) }.download(downloadRelease(bytes, sha = sha(bytes)))
        assertArrayEquals(bytes, good.readBytes())
        assertEquals(setOf("update.apk"), tmp.root.resolve("update").list()!!.toSet())

        fun failed(expected: UpdateProblem, release: ReleaseInfo, body: () -> HttpResponse) {
            val d = downloader(body)
            assertEquals(expected, problem { d.download(release) })
            assertTrue(tmp.root.resolve("update").list().orEmpty().isEmpty())
        }
        failed(UpdateProblem.HASH_MISMATCH, downloadRelease(bytes, sha = sha(byteArrayOf(9)))) { ok(bytes) }
        failed(UpdateProblem.SIZE_MISMATCH, downloadRelease(bytes, size = 5)) { ok(bytes) }
        failed(UpdateProblem.TOO_LARGE, downloadRelease(bytes, size = 3)) { ok(bytes) }
        failed(UpdateProblem.TOO_LARGE, downloadRelease(bytes)) { ok(bytes, mapOf("Content-Length" to "999")) }
        failed(UpdateProblem.TIMEOUT, downloadRelease(bytes)) {
            HttpResponse(200, { null }, object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException()
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException()
            })
        }
        val untrusted = downloadRelease(bytes).copy(assetUrl = "https://github.com/other/repo/releases/download/v1/nas-backup-0.2.0-2.apk")
        assertEquals(UpdateProblem.UNTRUSTED_REDIRECT, problem { downloader { ok(bytes) }.download(untrusted) })
    }

    @Test
    fun `a cancelled download removes its partial file`() {
        val bytes = ByteArray(200_000) { 7 }
        val d = downloader { ok(bytes) }
        var reads = 0
        try {
            d.download(downloadRelease(bytes)) { if (++reads > 1) throw IOException("cancelled") }
            fail("not cancelled")
        } catch (_: IOException) {
        }
        assertTrue(tmp.root.resolve("update").list().orEmpty().isEmpty())
    }
}
