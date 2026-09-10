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

    /** Current default network, refreshed by LibboxRunner's network monitor. */
    @Volatile
    var defaultNetwork: Network? = null

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = defaultNetwork ?: run {
            LogCollector.e(TAG, "exchange: missing default network — returning SERVFAIL-style errno")
            ctx.errnoCode(200 /* EAI_FAIL-ish: report failure without crashing */)
            return
        }
        return runBlocking {
            suspendCancellableCoroutine { continuation ->
                // Double-resume guard: DnsResolver may call onAnswer twice
                // (or answer+error race) — second resume must be a no-op,
                // never a FATAL crash. (tryResume is internal in our
                // coroutines version, so an AtomicBoolean does the job.)
                val done = java.util.concurrent.atomic.AtomicBoolean(false)
                fun complete(v: Unit) { if (done.compareAndSet(false, true)) continuation.resume(v) }
                fun completeEx(e: Throwable) { if (done.compareAndSet(false, true)) continuation.resumeWithException(e) }
                val signal = CancellationSignal()
                ctx.onCancel(Func {
                    signal.cancel()
                    completeEx(java.util.concurrent.CancellationException())
                })
                val callback = object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (rcode == 0) {
                            ctx.rawSuccess(answer)
                        } else {
                            ctx.errorCode(rcode)
                        }
                        complete(Unit)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        when (val cause = error.cause) {
                            is ErrnoException -> {
                                ctx.errnoCode(cause.errno)
                                complete(Unit)
                                return
                            }
                        }
                        completeEx(error)
                    }
                }
                DnsResolver.getInstance().rawQuery(
                    network,
                    message,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback,
                )
            }
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val net = defaultNetwork ?: run {
            LogCollector.e(TAG, "lookup: missing default network")
            ctx.errorCode(3 /* NXDOMAIN */)
            return
        }
        return runBlocking {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                suspendCancellableCoroutine { continuation ->
                    val done2 = java.util.concurrent.atomic.AtomicBoolean(false)
                    fun complete2(v: Unit) { if (done2.compareAndSet(false, true)) continuation.resume(v) }
                    fun completeEx2(e: Throwable) { if (done2.compareAndSet(false, true)) continuation.resumeWithException(e) }
                    val signal = CancellationSignal()
                    ctx.onCancel(Func {
                        signal.cancel()
                        completeEx2(java.util.concurrent.CancellationException())
                    })
                    val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                        @Suppress("ThrowableNotThrown")
                        override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                            if (rcode == 0) {
                                ctx.success(
                                    answer.mapNotNull { it?.hostAddress }.joinToString("\n"),
                                )
                            } else {
                                ctx.errorCode(rcode)
                            }
                            complete2(Unit)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            when (val cause = error.cause) {
                                is ErrnoException -> {
                                    ctx.errnoCode(cause.errno)
                                    complete2(Unit)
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
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            callback,
                        )
                    } else {
                        DnsResolver.getInstance().query(
                            net,
                            domain,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            callback,
                        )
                    }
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
