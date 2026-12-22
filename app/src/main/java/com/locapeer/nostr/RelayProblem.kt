package com.locapeer.nostr

import java.io.EOFException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Why a relay is not connected, as far as this device can tell. */
enum class RelayDownReason {
    /** This device has no network. */
    OFFLINE,
    /** The relay's host name did not resolve: a wrong address, or a DNS filter. */
    NOT_FOUND,
    /** No answer in time: the relay is down, or the network drops its traffic. */
    TIMED_OUT,
    /** The server answered with a 429 or 5xx status. */
    BUSY,
    /** The server answered with another 4xx status. */
    REFUSED,
    /** The TLS handshake or certificate check failed. */
    TLS,
    /** The relay ended the connection. */
    CLOSED,
    /** Anything else. */
    FAILED,
}

/**
 * The last thing that went wrong with a relay that is not connected. [httpCode] is set for
 * [RelayDownReason.BUSY] and [RelayDownReason.REFUSED]; [detail] is the relay's own words when it
 * closed the connection; [retryAtMs] is the wall-clock time of the next attempt, if one is set.
 */
data class RelayProblem(
    val reason: RelayDownReason,
    val httpCode: Int? = null,
    val detail: String? = null,
    val retryAtMs: Long? = null,
)

/** Longest relay-supplied close reason shown to the user. */
private const val MAX_CLOSE_DETAIL_CHARS = 80

/** Classifies a failed connection from its exception and the HTTP status, if the server sent one. */
internal fun relayFailure(error: Throwable, httpCode: Int?): RelayProblem {
    if (httpCode != null && httpCode >= 400) {
        val busy = httpCode == 429 || httpCode >= 500
        return RelayProblem(if (busy) RelayDownReason.BUSY else RelayDownReason.REFUSED, httpCode)
    }
    // OkHttp can wrap the real cause, so take the first recognised exception in the chain.
    val reason = generateSequence(error) { it.cause }.take(5).firstNotNullOfOrNull {
        when (it) {
            is UnknownHostException -> RelayDownReason.NOT_FOUND
            is SocketTimeoutException -> RelayDownReason.TIMED_OUT
            // Not every SSLException: Android also reports a plain connection reset as one.
            is SSLHandshakeException, is SSLPeerUnverifiedException -> RelayDownReason.TLS
            is EOFException -> RelayDownReason.CLOSED
            else -> null
        }
    }
    return RelayProblem(reason ?: RelayDownReason.FAILED)
}

/** The relay closed the connection. [closeReason] is untrusted text, so it is cleaned and cut. */
internal fun relayClosed(closeReason: String): RelayProblem {
    val detail = closeReason
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .trim()
        .take(MAX_CLOSE_DETAIL_CHARS)
    return RelayProblem(RelayDownReason.CLOSED, detail = detail.ifEmpty { null })
}
