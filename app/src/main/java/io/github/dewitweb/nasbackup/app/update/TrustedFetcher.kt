// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection

/** Why checking, downloading, verifying or installing an update stopped. Shown to the user; nothing is retried silently. */
enum class UpdateProblem {
    OFFLINE, TIMEOUT, RATE_LIMITED, UNAVAILABLE, NO_RELEASE, MALFORMED, NO_APK, AMBIGUOUS_APK, UNTRUSTED_REDIRECT,
    TOO_LARGE, SIZE_MISMATCH, HASH_MISMATCH, STORAGE, UNREADABLE_APK, WRONG_PACKAGE, VERSION_MISMATCH, NOT_NEWER,
    INCOMPATIBLE, SIGNER_MISMATCH, DEBUG_BUILD, INSTALL_FAILED, INSTALL_ABORTED, INSTALL_BLOCKED, INSTALL_STORAGE,

    /** Android still has an install session of this app; backups and other work wait until it has ended. */
    INSTALL_PENDING,
}

class UpdateException(val problem: UpdateProblem, cause: Throwable? = null) : IOException(problem.name, cause)

/** One HTTP answer; redirects are not followed by the transport. */
class HttpResponse(
    val code: Int,
    private val header: (String) -> String?,
    val body: InputStream,
    private val onClose: () -> Unit = {},
) : Closeable {
    fun header(name: String): String? = header.invoke(name)

    override fun close() {
        try {
            body.close()
        } finally {
            onClose()
        }
    }
}

/** Plain GET without following redirects; replaced in tests. */
fun interface HttpTransport {
    fun get(url: URL, headers: Map<String, String>): HttpResponse
}

/** HTTPS only, no cookies, no credentials, no automatic redirects. */
class HttpsTransport(private val connectTimeoutMs: Int = 15_000, private val readTimeoutMs: Int = 30_000) : HttpTransport {
    override fun get(url: URL, headers: Map<String, String>): HttpResponse {
        val connection = url.openConnection() as? HttpsURLConnection ?: throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        headers.forEach(connection::setRequestProperty)
        val code = connection.responseCode
        val body = (if (code >= HttpURLConnection.HTTP_BAD_REQUEST) connection.errorStream else connection.inputStream)
            ?: ByteArrayInputStream(ByteArray(0))
        return HttpResponse(code, connection::getHeaderField, body, connection::disconnect)
    }
}

/**
 * Fetches only from [UpdateSource] hosts: every URL, also each redirect target, must be HTTPS on an allowed host on the
 * default port, without user info. At most [MAX_REDIRECTS] redirects. No authorization header is ever sent, so none
 * can be forwarded. Failures become an [UpdateException] with a precise [UpdateProblem].
 */
class TrustedFetcher(private val transport: HttpTransport) {
    fun open(url: String, hosts: Set<String>): HttpResponse {
        var current = trusted(url, hosts)
        repeat(MAX_REDIRECTS + 1) {
            val response = try {
                transport.get(current.toURL(), HEADERS)
            } catch (e: UpdateException) {
                throw e
            } catch (e: IOException) {
                throw UpdateException(networkProblem(e), e)
            }
            val code = response.code
            when {
                code in 200..299 -> return response
                code in REDIRECTS -> {
                    val location = response.header("Location")
                    response.close()
                    if (location.isNullOrBlank()) throw UpdateException(UpdateProblem.UNAVAILABLE)
                    current = try {
                        trusted(current.resolve(location).toString(), hosts)
                    } catch (_: IllegalArgumentException) {
                        throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
                    }
                }
                else -> {
                    val problem = statusProblem(code, response.header("x-ratelimit-remaining"))
                    response.close()
                    throw UpdateException(problem)
                }
            }
        }
        throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
    }

    companion object {
        const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val HEADERS = mapOf(
            "Accept" to "application/vnd.github+json, application/octet-stream",
            "X-GitHub-Api-Version" to "2022-11-28",
            "User-Agent" to "nas-backup-android-updater",
        )

        fun trusted(url: String, hosts: Set<String>): URI {
            val uri = try {
                URI(url)
            } catch (_: URISyntaxException) {
                throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
            }
            val ok = uri.scheme == "https" && uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port == 443) && uri.host?.lowercase() in hosts
            if (!ok) throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
            return uri
        }

        fun statusProblem(code: Int, rateRemaining: String?): UpdateProblem = when {
            code == 429 || (code == 403 && rateRemaining == "0") -> UpdateProblem.RATE_LIMITED
            code == 404 -> UpdateProblem.NO_RELEASE
            else -> UpdateProblem.UNAVAILABLE
        }

        fun networkProblem(e: IOException): UpdateProblem = when (e) {
            is SocketTimeoutException -> UpdateProblem.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> UpdateProblem.OFFLINE
            else -> UpdateProblem.UNAVAILABLE
        }

        /** Reads at most [max] bytes; more is [UpdateProblem.TOO_LARGE]. */
        fun readBounded(input: InputStream, max: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = try {
                    input.read(buffer)
                } catch (e: IOException) {
                    throw UpdateException(networkProblem(e), e)
                }
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) throw UpdateException(UpdateProblem.TOO_LARGE)
                out.write(buffer, 0, n)
            }
        }
    }
}
