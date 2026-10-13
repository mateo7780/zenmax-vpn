package com.zenmax.vpn.service

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import androidx.annotation.RequiresApi
import com.zenmax.vpn.log.LogCollector
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.Func
import io.nekohasekai.libbox.LocalDNSTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ZenLocalResolver — platform DNS transport for libbox.
 *
 * ROOT-CAUSE FIX for the SIGABRT ~125ms after the first DNS packet (Builds 1.0.7-1.0.9):
 * libbox only registers its Android platform DNS transport if
 * PlatformInterface.localDNSTransport() returns non-null
 * (sing-box experimental/libbox/config.go: baseContext → `if localTransport != nil`).
 * When null, `dns local` falls back to Go's pure-Go system resolver which reads
 * /etc/resolv.conf — that file does NOT exist on Android → the first inbound DNS
 * query hits a dead resolver path and libbox panics (SIGABRT).
 *
 * SFA (sing-box-for-android) ships exactly this class (bg/LocalResolver.kt) using
 * android.net.DnsResolver. We mirror it verbatim, adapted for ZenMax logging.
 *
 * raw() = true on Android 10+ → DNS messages are exchanged as raw wire-format
 * bytes via DnsResolver.rawQuery (preserves all record types, DNSSEC, etc.).
 * Below Android 10 (minSdk 26 covers 8.0/8.1) raw query is unavailable, so
 * raw() = false and libbox calls lookup() with getaddrinfo semantics.
 */
object ZenLocalResolver : LocalDNSTransport {

    private const val TAG = "ZenLocalResolver"

    /** Current default network: seeded at service start, refreshed by
     * LibboxRunner's network monitor on changes. */
    @Volatile
    var defaultNetwork: Network? = null

    /**
     * A3 bounds: every platform query waits at most ~2s (runBlocking sits on
     * the Go binder thread — unbounded stalls freeze the core), and queries
     * may retry once (was FLAG_NO_RETRY: one loss = SERVFAIL cascade on
     * lossy IR networks).
     */
    private const val QUERY_TIMEOUT_MS = 2_000L

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = defaultNetwork ?: run {
            LogCollector.e(TAG, "exchange: missing default network — returning SERVFAIL-style errno")
            ctx.errnoCode(200 /* EAI_FAIL-ish: report failure without crashing */)
            return
        }
        // The single gate for ctx reports: callbacks report only after
        // winning this CAS, and the timeout path below errors only after
        // winning it — a late answer after a timeout can never double-report.
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val signal = CancellationSignal()
        // Statement (not `return`): withTimeoutOrNull yields Unit? which a
        // Unit function cannot return.
        runBlocking {
            withTimeoutOrNull(QUERY_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    // Double-resume guard: DnsResolver may call onAnswer twice
                    // (or answer+error race) — second resume must be a no-op,
                    // never a FATAL crash. (tryResume is internal in our
                    // coroutines version, so an AtomicBoolean does the job.)
                    fun completeEx(e: Throwable) { if (done.compareAndSet(false, true)) continuation.resumeWithException(e) }
                    fun report(ok: () -> Unit) {
                        if (done.compareAndSet(false, true)) {
                            try { ok() } catch (_: Exception) {}
                            continuation.resume(Unit)
                        }
                    }
                    ctx.onCancel(Func {
                        signal.cancel()
                        completeEx(java.util.concurrent.CancellationException())
                    })
                    val callback = object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) {
                            report {
                                if (rcode == 0) {
                                    ctx.rawSuccess(answer)
                                } else {
                                    ctx.errorCode(rcode)
                                }
                            }
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            when (val cause = error.cause) {
                                is ErrnoException -> {
                                    report { ctx.errnoCode(cause.errno) }
                                    return
                                }
                            }
                            completeEx(error)
                        }
                    }
                    DnsResolver.getInstance().rawQuery(
                        network,
                        message,
                        DnsResolver.FLAG_EMPTY,
                        Dispatchers.IO.asExecutor(),
                        signal,
                        callback,
                    )
                }
            }
        }
        if (done.compareAndSet(false, true)) {
            try { signal.cancel() } catch (_: Exception) {}
            LogCollector.w(TAG, "exchange: platform query timed out after ${QUERY_TIMEOUT_MS}ms — SERVFAIL")
            try { ctx.errorCode(2 /* SERVFAIL */) } catch (_: Exception) {}
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val net = defaultNetwork ?: run {
            LogCollector.e(TAG, "lookup: missing default network")
            ctx.errorCode(3 /* NXDOMAIN */)
            return
        }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val signal = CancellationSignal()
        // Statement (not `return`): withTimeoutOrNull yields Unit?.
        runBlocking {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                withTimeoutOrNull(QUERY_TIMEOUT_MS) {
                    suspendCancellableCoroutine { continuation ->
                        fun completeEx2(e: Throwable) { if (done.compareAndSet(false, true)) continuation.resumeWithException(e) }
                        fun report2(ok: () -> Unit) {
                            if (done.compareAndSet(false, true)) {
                                try { ok() } catch (_: Exception) {}
                                continuation.resume(Unit)
                            }
                        }
                        ctx.onCancel(Func {
                            signal.cancel()
                            completeEx2(java.util.concurrent.CancellationException())
                        })
                        val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                            @Suppress("ThrowableNotThrown")
                            override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                                report2 {
                                    if (rcode == 0) {
                                        ctx.success(
                                            answer.mapNotNull { it?.hostAddress }.joinToString("\n"),
                                        )
                                    } else {
                                        ctx.errorCode(rcode)
                                    }
                                }
                            }

                            override fun onError(error: DnsResolver.DnsException) {
                                when (val cause = error.cause) {
                                    is ErrnoException -> {
                                        report2 { ctx.errnoCode(cause.errno) }
                                        return
                                    }
                                }
                                completeEx2(error)
                            }
                        }
                        val type = when {
                            network.endsWith("4") -> DnsResolver.TYPE_A
                            network.endsWith("6") -> DnsResolver.TYPE_AAAA
                            else -> null
                        }
                        if (type != null) {
                            DnsResolver.getInstance().query(
                                net,
                                domain,
                                type,
                                DnsResolver.FLAG_EMPTY,
                                Dispatchers.IO.asExecutor(),
                                signal,
                                callback,
                            )
                        } else {
                            DnsResolver.getInstance().query(
                                net,
                                domain,
                                DnsResolver.FLAG_EMPTY,
                                Dispatchers.IO.asExecutor(),
                                signal,
                                callback,
                            )
                        }
                    }
                }
                if (done.compareAndSet(false, true)) {
                    try { signal.cancel() } catch (_: Exception) {}
                    LogCollector.w(TAG, "lookup: $domain timed out after ${QUERY_TIMEOUT_MS}ms — SERVFAIL")
                    try { ctx.errorCode(2 /* SERVFAIL */) } catch (_: Exception) {}
                }
            } else {
                // Android 8.x/9 — no DnsResolver, use getAllByName on the network
                val answer = try {
                    net.getAllByName(domain)
                } catch (e: UnknownHostException) {
                    ctx.errorCode(3 /* NXDOMAIN */)
                    return@runBlocking
                }
                ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
            }
        }
    }
}
