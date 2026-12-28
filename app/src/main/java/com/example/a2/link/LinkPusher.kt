package com.example.a2.link

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// The phone's PUSH (2026-12-07). Until now the PC always had to open the connection: it asked this phone for its data every ~15 seconds, and sent its changes the same way. A PC that cannot open a
// connection to the phone — a VPN running on it blocks them (Windows answers "permission denied" at once), although the phone's UDP "I'm here" still gets through (and a connection the phone opens to the
// PC is expected to) — was left with old data and changes that never arrived. So the phone also connects to the PC, when the PC has not asked for the data itself shortly after the "I'm here" (see DesktopLinkHost):
//   1. it finds the PC (the addresses of the PCs it has talked to, then — rarely — by looking round its own network for one that answers like a ME PC with this phone's key),
//   2. posts its data (the same snapshot the PC would have asked for) to the PC's push port, signed and encrypted like every request of the link (see LinkCrypto), and
//   3. is answered with the changes made on the PC that are waiting for it. It makes them with the very code that answers the PC's own requests (applyEdit), then pushes again to say how each went and to
//      show the PC its data after them. (The PC "leases" what it hands over: it neither sends it itself nor gives it to another push until the phone has answered or a minute and a half has passed.)
// Pure JVM — no Android classes — so it is unit-tested on the development machine; the Android parts (when to push, where the data comes from) are in DesktopLinkHost.

/** The PC's answer to one request: the HTTP status and the body. */
class PushResponse(val code: Int, val body: ByteArray)

/** How the push talks to a PC. Small, so the tests can stand in for the network. */
interface PushTransport {
    /** The PC's key fingerprint from its `GET /v1/ping`; "" if it answers without one (it has no pairing); null if nothing there answers like a ME PC. */
    fun ping(host: String): String?

    /** `POST` [LINK_PUSH_PATH] with [headers] and [body]. Throws [IOException] when the PC cannot be reached. */
    fun post(host: String, headers: Map<String, String>, body: ByteArray): PushResponse

    /** True if something accepts a connection on the push port of [host] (used only to look for the PC). */
    fun listening(host: String): Boolean
}

/** The real thing: HTTP/1.1 over a plain socket (Android's own HTTP client would refuse plain "http" unless the app allowed it everywhere; everything private here is encrypted anyway, see LinkCrypto). */
class SocketPushTransport(
    private val port: Int = LINK_PUSH_PORT,
    private val connectMillis: Int = 2_000,
    private val readMillis: Int = 15_000,
    private val probeMillis: Int = 300,
) : PushTransport {
    override fun ping(host: String): String? = try {
        val response = request(host, "GET", "/v1/ping", emptyMap(), null, connectMillis)
        if (response.code != 200) null else {
            val text = String(response.body, Charsets.UTF_8)
            if ("\"mimi-pc\"" !in text) null else Regex("\"kid\"\\s*:\\s*\"([0-9a-f]+)\"").find(text)?.groupValues?.get(1) ?: ""
        }
    } catch (_: IOException) {
        null
    }

    override fun post(host: String, headers: Map<String, String>, body: ByteArray): PushResponse =
        request(host, "POST", LINK_PUSH_PATH, headers, body, connectMillis)

    override fun listening(host: String): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), probeMillis) }
        true
    } catch (_: IOException) {
        false
    }

    private fun request(host: String, method: String, path: String, headers: Map<String, String>, body: ByteArray?, connectTimeout: Int): PushResponse {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), connectTimeout) // [host] is a numeric address: nothing is looked up
            socket.soTimeout = readMillis
            val head = StringBuilder("$method $path HTTP/1.1\r\nHost: $host:$port\r\n")
            headers.forEach { (name, value) -> head.append(name).append(": ").append(value).append("\r\n") }
            if (body != null) head.append("Content-Length: ").append(body.size).append("\r\n")
            head.append("Connection: close\r\n\r\n")
            val out = socket.getOutputStream()
            out.write(head.toString().toByteArray())
            if (body != null) out.write(body)
            out.flush()
            return readResponse(socket.getInputStream())
        }
    }

    private fun readResponse(input: java.io.InputStream): PushResponse {
        val head = StringBuilder()
        var last4 = 0
        while (head.length < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b < 0) throw IOException("The PC closed the connection")
            head.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        if (last4 != 0x0D0A0D0A) throw IOException("The PC's answer was not understood")
        val lines = head.toString().split("\r\n")
        val code = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("The PC's answer was not understood")
        val length = lines.drop(1).firstOrNull { it.startsWith("content-length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toIntOrNull()
        val body = if (length != null) {
            if (length !in 0..MAX_BODY_BYTES) throw IOException("The PC's answer was too big")
            ByteArray(length).also { buffer ->
                var read = 0
                while (read < length) {
                    val n = input.read(buffer, read, length - read)
                    if (n < 0) throw IOException("The PC closed the connection")
                    read += n
                }
            }
        } else {
            input.readBytes()
        }
        return PushResponse(code, body)
    }

    private companion object {
        const val MAX_HEAD_BYTES = 8192
        const val MAX_BODY_BYTES = 4 * 1024 * 1024
    }
}

enum class PushFailure {
    /** The phone has no pairing key. */
    NO_KEY,

    /** No PC this phone knows is on a network it is on now, and none was found. */
    NO_PC,

    /** The PC didn't answer (off, asleep, or its ME isn't open). */
    UNREACHABLE,

    /** The PC refused it: wrong pairing key, or the two clocks differ by more than two minutes. */
    REJECTED,

    /** The PC is pausing requests after several wrong ones. */
    PAUSED,

    /** The PC answered, but not in a way this phone understands. */
    BAD_REPLY,
}

/** How a push went. */
sealed interface PushOutcome {
    /** The PC took the data. [made] changes made on the PC were made here, [refused] were not (the phone said no, as it would to the PC itself), over [rounds] trips to the PC. */
    data class Pushed(val atMillis: Long, val made: Int, val refused: Int, val rounds: Int) : PushOutcome

    data class Failed(val why: PushFailure, val message: String) : PushOutcome
}

class LinkPusher(
    private val pairingKey: () -> String,
    /** The addresses of the PCs this phone has talked to (see [KnownPcs]). */
    private val knownPcs: () -> List<String>,
    private val networks: () -> List<PhoneSubnet> = ::phoneSubnets,
    /** The phone's data as it is now. */
    private val snapshot: suspend () -> LinkSnapshot,
    /** Makes one change the PC handed over, exactly as if the PC had sent it to this phone's link server: the request's path and plain JSON body in; the plain JSON of a [LinkEditReply] out, or null if the path is unknown. */
    private val applyEdit: suspend (path: String, body: String) -> String?,
    private val transport: PushTransport = SocketPushTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Told the address of a PC that took a push: it is where to push next time (and who to tell the phone is here). */
    private val onPcReached: (host: String) -> Unit = {},
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var lastScanAt = 0L

    /** One push, with the trips that follow it while the PC has changes to hand over. Never throws (except for being cancelled). */
    suspend fun push(): PushOutcome {
        val keys = LinkCrypto.normalizePairingKey(pairingKey())?.let(LinkCrypto::deriveKeys)
            ?: return PushOutcome.Failed(PushFailure.NO_KEY, "There is no pairing key.")
        val kid = LinkCrypto.keyId(keys)
        val home = networks()
        val known = knownPcs().filter { pc -> home.any { it.contains(pc) } } // only a PC on a network this phone is on now
        var failure: PushOutcome.Failed? = null

        for (host in known) {
            when (val outcome = pushTo(host, keys, kid)) {
                is PushOutcome.Pushed -> return outcome.also { onPcReached(host) }
                is PushOutcome.Failed -> {
                    if (outcome.why == PushFailure.REJECTED || outcome.why == PushFailure.PAUSED) return outcome // it IS this phone's PC and it says no: other addresses can't help
                    if (failure == null) failure = outcome
                }
            }
        }

        // None of the known addresses took it (the router may have given the PC another): look round the network, but not often.
        val now = clock()
        if (home.isNotEmpty() && now - lastScanAt >= SCAN_MIN_GAP_MILLIS) {
            lastScanAt = now
            for (host in findPcs(home, kid).filter { it !in known }) {
                when (val outcome = pushTo(host, keys, kid)) {
                    is PushOutcome.Pushed -> return outcome.also { onPcReached(host) }
                    is PushOutcome.Failed -> if (failure == null) failure = outcome
                }
            }
        }
        return failure ?: PushOutcome.Failed(PushFailure.NO_PC, "No PC with this phone's key was found on the network.")
    }

    private suspend fun pushTo(host: String, keys: LinkCrypto.Keys, kid: String): PushOutcome {
        // Only the PC that holds this phone's key is sent anything: another PC (or another program) is not even shown a wrong signature.
        if (transport.ping(host) != kid) return PushOutcome.Failed(PushFailure.UNREACHABLE, "No PC with this phone's key answered at that address.")
        var results = emptyList<LinkPushResult>()
        var made = 0
        var refused = 0
        var rounds = 0
        while (true) {
            rounds++
            val reply = when (val posted = post(host, keys, LinkPush(snapshot(), results))) {
                is Posted.Ok -> posted.reply
                is Posted.Failed -> return posted.failure
            }
            // Changes still unmade when the rounds run out are simply left: the PC hands them over again at the next push.
            if (reply.changes.isEmpty() || rounds >= MAX_ROUNDS) return PushOutcome.Pushed(clock(), made, refused, rounds)
            results = reply.changes.take(MAX_CHANGES_PER_ROUND).map { applyOne(it) }
            made += results.count { it.ok }
            refused += results.count { !it.ok }
        }
    }

    private suspend fun applyOne(change: LinkPushedChange): LinkPushResult {
        val replyJson = try {
            applyEdit(change.path, change.body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return LinkPushResult(change.id, false, "The phone couldn't apply that change.")
        } ?: return LinkPushResult(change.id, false, "The ME app on the phone is too old for that. Install the updated app on the phone, then try again.")
        val reply = try {
            json.decodeFromString<LinkEditReply>(replyJson)
        } catch (_: Exception) {
            return LinkPushResult(change.id, false, "The phone couldn't apply that change.")
        }
        return LinkPushResult(change.id, reply.ok, reply.message)
    }

    private sealed interface Posted {
        class Ok(val reply: LinkPushReply) : Posted
        class Failed(val failure: PushOutcome.Failed) : Posted
    }

    private fun post(host: String, keys: LinkCrypto.Keys, push: LinkPush): Posted {
        val time = clock()
        val nonce = LinkCrypto.newNonce()
        val body = LinkCrypto.encryptRequest(keys, "POST", LINK_PUSH_PATH, time, nonce, json.encodeToString(push).toByteArray())
        val headers = mapOf(
            "X-A2-Time" to time.toString(),
            "X-A2-Nonce" to nonce,
            "X-A2-Auth" to LinkCrypto.sign(keys, "POST", LINK_PUSH_PATH, time, nonce),
            "Content-Type" to "application/octet-stream",
        )
        val response = try {
            transport.post(host, headers, body)
        } catch (_: IOException) {
            return Posted.Failed(PushOutcome.Failed(PushFailure.UNREACHABLE, "The PC didn't answer."))
        }
        return when (response.code) {
            200 -> try {
                Posted.Ok(json.decodeFromString<LinkPushReply>(String(LinkCrypto.decryptResponse(keys, LINK_PUSH_PATH, nonce, response.body), Charsets.UTF_8)))
            } catch (_: Exception) {
                Posted.Failed(PushOutcome.Failed(PushFailure.BAD_REPLY, "The PC's answer couldn't be verified."))
            }
            401 -> Posted.Failed(PushOutcome.Failed(PushFailure.REJECTED, "The PC refused it — wrong pairing key, or the phone's clock and the PC's differ by more than 2 minutes."))
            429 -> Posted.Failed(PushOutcome.Failed(PushFailure.PAUSED, "The PC is pausing requests after several wrong ones. Try again in a minute."))
            else -> Posted.Failed(PushOutcome.Failed(PushFailure.BAD_REPLY, "Unexpected answer from the PC (HTTP ${response.code})."))
        }
    }

    /** The devices on the networks this phone is on that take a connection on the push port AND show this phone's key fingerprint. */
    private fun findPcs(home: List<PhoneSubnet>, kid: String): List<String> {
        val hosts = home.flatMap { it.otherHosts() }.distinct()
        if (hosts.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(SCAN_THREADS)
        try {
            val open = hosts.map { host -> pool.submit(Callable { host.takeIf(transport::listening) }) }.mapNotNull { it.get() }
            return open.filter { transport.ping(it) == kid }
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        /** Trips to the PC in one push: the first, and then one for each batch of changes it hands over (it hands over 25 at a time). */
        const val MAX_ROUNDS = 6

        /** More than the PC ever hands over in one reply; the rest of a larger one is ignored (the PC gives it again). */
        const val MAX_CHANGES_PER_ROUND = 50

        /** The whole network is looked through for the PC at most this often. */
        const val SCAN_MIN_GAP_MILLIS = 10 * 60_000L

        private const val SCAN_THREADS = 32
    }
}
