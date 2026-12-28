package com.example.a2

import com.example.a2.link.DesktopLinkHost
import com.example.a2.link.LINK_PUSH_PATH
import com.example.a2.link.LinkCrypto
import com.example.a2.link.LinkPush
import com.example.a2.link.LinkPushReply
import com.example.a2.link.LinkPushResult
import com.example.a2.link.LinkPushedChange
import com.example.a2.link.LinkPusher
import com.example.a2.link.LinkSnapshot
import com.example.a2.link.PhoneSubnet
import com.example.a2.link.PushFailure
import com.example.a2.link.PushOutcome
import com.example.a2.link.PushResponse
import com.example.a2.link.PushStatus
import com.example.a2.link.PushTransport
import com.example.a2.link.SocketPushTransport
import com.example.a2.link.pcIsPulling
import com.example.a2.link.pushIsTooSoon
import com.example.a2.link.pushStatusLine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The phone's push to the PC (LinkPusher): who it pushes to, what it sends, how it makes the changes the PC hands over and answers for them, and when it gives up or looks for the PC. The PC here is a fake
 * that checks and opens everything with the real crypto, the way the real one does (the real PC's code is run against this one in the desktop project's interop test).
 */
class LinkPusherTest {
    private val key = LinkCrypto.normalizePairingKey("ABCD-EFGH-JKLM-NPQR-STUV")!!
    private val keys = LinkCrypto.deriveKeys(key)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var now = 1_800_000_000_000L
    private val snapshot = LinkSnapshot(generatedAtMillis = now, todayEpochDay = 20_000, deviceName = "Test Phone")
    private val wifi = listOf(PhoneSubnet("192.168.0.23", 24))
    private val okReply = """{"ok":true}"""

    /** A PC as the push sees it: something ME-like listens at each host in [up]; [strangers] hold a PC with another key; [silent] accept a connection but are not ME. */
    private inner class FakePc : PushTransport {
        val up = mutableSetOf<String>()
        val strangers = mutableSetOf<String>()
        val silent = mutableSetOf<String>()
        // The look round the network asks from many threads at once, so what is recorded must be safe to add to from all of them.
        val pings: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val probes: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val pushes = mutableListOf<LinkPush>()
        var handOver: (LinkPush) -> LinkPushReply = { LinkPushReply() }
        var status = 200
        var garble = false

        override fun ping(host: String): String? {
            pings += host
            return when (host) {
                in up -> LinkCrypto.keyId(keys)
                in strangers -> "0123456789abcdef"
                else -> null
            }
        }

        override fun listening(host: String): Boolean {
            probes += host
            return host in up || host in strangers || host in silent
        }

        override fun post(host: String, headers: Map<String, String>, body: ByteArray): PushResponse {
            posts += host
            if (host !in up) throw IOException("No answer")
            val time = headers.getValue("X-A2-Time").toLong()
            val nonce = headers.getValue("X-A2-Nonce")
            assertTrue("signed with the pairing key", LinkCrypto.verify(keys, "POST", LINK_PUSH_PATH, time, nonce, headers.getValue("X-A2-Auth")))
            val push = json.decodeFromString<LinkPush>(String(LinkCrypto.decryptRequest(keys, "POST", LINK_PUSH_PATH, time, nonce, body), Charsets.UTF_8))
            pushes += push
            if (status != 200) return PushResponse(status, ByteArray(0))
            val sealed = LinkCrypto.encryptResponse(keys, LINK_PUSH_PATH, nonce, json.encodeToString(handOver(push)).toByteArray())
            return PushResponse(200, if (garble) sealed.copyOf(sealed.size - 3) else sealed)
        }
    }

    private fun pusher(
        pc: FakePc,
        known: List<String> = listOf("192.168.0.15"),
        networks: List<PhoneSubnet> = wifi,
        applied: MutableList<Pair<String, String>> = mutableListOf(),
        reached: MutableList<String> = mutableListOf(),
        pairingKey: String = key,
        apply: suspend (String, String) -> String? = { _, _ -> okReply },
    ) = LinkPusher(
        pairingKey = { pairingKey },
        knownPcs = { known },
        networks = { networks },
        snapshot = { snapshot },
        applyEdit = { path, body -> applied += path to body; apply(path, body) },
        transport = pc,
        clock = { now },
        onPcReached = { reached += it },
    )

    private fun change(id: String, path: String = "/v1/event") = LinkPushedChange(id, path, """{"title":"$id","dateEpochDay":20760}""")

    // ---- a push ----

    @Test fun aPushGivesThePcTheSnapshotAndRemembersWhereItWorked() {
        val pc = FakePc().apply { up += "192.168.0.15" }
        val reached = mutableListOf<String>()
        val outcome = runBlocking { pusher(pc, reached = reached).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Pushed)
        outcome as PushOutcome.Pushed
        assertEquals(1, outcome.rounds)
        assertEquals(0, outcome.made)
        assertEquals(now, outcome.atMillis)
        assertEquals("Test Phone", pc.pushes.single().snapshot.deviceName)
        assertTrue(pc.pushes.single().results.isEmpty())
        assertEquals(listOf("192.168.0.15"), reached)
    }

    @Test fun theChangesThePcHandsOverAreMadeInOrderAndAnsweredInTheNextPush() {
        val pc = FakePc().apply {
            up += "192.168.0.15"
            handOver = { push -> if (push.results.isEmpty()) LinkPushReply(listOf(change("c1"), change("c2", "/v1/task"))) else LinkPushReply() }
        }
        val applied = mutableListOf<Pair<String, String>>()
        val outcome = runBlocking { pusher(pc, applied = applied).push() } as PushOutcome.Pushed
        assertEquals(listOf("/v1/event", "/v1/task"), applied.map { it.first })
        assertEquals("exactly the body the PC sent", """{"title":"c1","dateEpochDay":20760}""", applied[0].second)
        assertEquals(2, outcome.rounds)
        assertEquals(2, outcome.made)
        assertEquals(listOf(LinkPushResult("c1", true), LinkPushResult("c2", true)), pc.pushes[1].results)
        assertEquals("the second push shows the phone's data after the changes", 2, pc.pushes.size)
    }

    @Test fun aChangeThePhoneRefusesIsAnsweredWithItsReason() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { if (it.results.isEmpty()) LinkPushReply(listOf(change("c1"))) else LinkPushReply() } }
        val outcome = runBlocking { pusher(pc, apply = { _, _ -> """{"ok":false,"message":"This event was changed on the phone later."}""" }).push() } as PushOutcome.Pushed
        assertEquals(1, outcome.refused)
        assertEquals(0, outcome.made)
        assertEquals(listOf(LinkPushResult("c1", false, "This event was changed on the phone later.")), pc.pushes[1].results)
    }

    @Test fun aChangeThisAppDoesNotKnowIsAnsweredAsTooOldForIt() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { if (it.results.isEmpty()) LinkPushReply(listOf(change("c1", "/v1/something-new"))) else LinkPushReply() } }
        runBlocking { pusher(pc, apply = { _, _ -> null }).push() }
        val answer = pc.pushes[1].results.single()
        assertFalse(answer.ok)
        assertTrue(answer.message.orEmpty(), "too old" in answer.message.orEmpty())
    }

    @Test fun aChangeThatMakesThePhoneFailIsAnsweredAndTheRestAreStillMade() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { if (it.results.isEmpty()) LinkPushReply(listOf(change("c1"), change("c2"))) else LinkPushReply() } }
        var calls = 0
        runBlocking { pusher(pc, apply = { _, _ -> if (calls++ == 0) error("database is locked") else okReply }).push() }
        val results = pc.pushes[1].results
        assertEquals(listOf(false, true), results.map { it.ok })
        assertEquals("The phone couldn't apply that change.", results[0].message)
    }

    @Test fun aReplyTheAppCannotReadIsAnsweredAsFailedToo() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { if (it.results.isEmpty()) LinkPushReply(listOf(change("c1"))) else LinkPushReply() } }
        runBlocking { pusher(pc, apply = { _, _ -> "not json" }).push() }
        assertFalse(pc.pushes[1].results.single().ok)
    }

    @Test fun beingCancelledIsNotSwallowed() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { LinkPushReply(listOf(change("c1"))) } }
        try {
            runBlocking { pusher(pc, apply = { _, _ -> throw CancellationException("stop") }).push() }
            fail("the cancellation should have gone on")
        } catch (_: CancellationException) {
            // as it should
        }
    }

    @Test fun thePushStopsAfterTheLastTripAndLeavesWhatIsLeftForNextTime() {
        val pc = FakePc().apply { up += "192.168.0.15"; handOver = { LinkPushReply(listOf(change("again${it.results.size}"))) } } // never runs out
        val applied = mutableListOf<Pair<String, String>>()
        val outcome = runBlocking { pusher(pc, applied = applied).push() } as PushOutcome.Pushed
        assertEquals(LinkPusher.MAX_ROUNDS, outcome.rounds)
        assertEquals("the change handed over with the last answer is left for the next push", LinkPusher.MAX_ROUNDS - 1, applied.size)
    }

    // ---- who it pushes to ----

    @Test fun aPcOnAnotherNetworkThanTheOnesThePhoneIsOnIsLeftAlone() {
        val pc = FakePc().apply { up += "10.0.0.5" }
        val outcome = runBlocking { pusher(pc, known = listOf("10.0.0.5")).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Failed && outcome.why == PushFailure.NO_PC)
        assertTrue("it was never even asked", pc.pings.isEmpty() && pc.posts.isEmpty())
    }

    @Test fun aPcWithAnotherKeyIsNotSentAnythingAndTheNextKnownAddressIsTried() {
        val pc = FakePc().apply { strangers += "192.168.0.15"; up += "192.168.0.16" }
        val reached = mutableListOf<String>()
        val outcome = runBlocking { pusher(pc, known = listOf("192.168.0.15", "192.168.0.16"), reached = reached).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Pushed)
        assertEquals("nothing was posted to the stranger", listOf("192.168.0.16"), pc.posts)
        assertEquals(listOf("192.168.0.16"), reached)
    }

    @Test fun aPcThatRefusesTheKeyEndsThePushAtOnceWithoutTryingOthersOrLooking() {
        val pc = FakePc().apply { up += listOf("192.168.0.15", "192.168.0.16"); status = 401 }
        val outcome = runBlocking { pusher(pc, known = listOf("192.168.0.15", "192.168.0.16")).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Failed && outcome.why == PushFailure.REJECTED)
        assertTrue("clock" in (outcome as PushOutcome.Failed).message)
        assertEquals(listOf("192.168.0.15"), pc.posts)
        assertTrue("no search of the network", pc.probes.isEmpty())
    }

    @Test fun aPcThatIsPausingRequestsEndsItToo() {
        val pc = FakePc().apply { up += "192.168.0.15"; status = 429 }
        val outcome = runBlocking { pusher(pc).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Failed && outcome.why == PushFailure.PAUSED)
    }

    @Test fun anAnswerThatCannotBeVerifiedIsReportedAndNotTrusted() {
        val pc = FakePc().apply { up += "192.168.0.15"; garble = true; handOver = { LinkPushReply(listOf(change("c1"))) } }
        val applied = mutableListOf<Pair<String, String>>()
        val outcome = runBlocking { pusher(pc, applied = applied).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Failed && outcome.why == PushFailure.BAD_REPLY)
        assertTrue("nothing from a reply that does not check out is made", applied.isEmpty())
    }

    @Test fun withoutAKeyOrANetworkItSaysSoPolitely() {
        val pc = FakePc().apply { up += "192.168.0.15" }
        val noKey = runBlocking { pusher(pc, pairingKey = "").push() }
        assertTrue(noKey.toString(), noKey is PushOutcome.Failed && noKey.why == PushFailure.NO_KEY)
        val noWifi = runBlocking { pusher(pc, networks = emptyList()).push() }
        assertTrue(noWifi.toString(), noWifi is PushOutcome.Failed && noWifi.why == PushFailure.NO_PC)
        assertTrue(pc.posts.isEmpty())
    }

    // ---- looking for the PC ----

    @Test fun aPcThatMovedIsLookedForOnTheNetworkAndOnlyOnceInAWhile() {
        val pc = FakePc().apply { up += "192.168.0.40"; silent += "192.168.0.99" } // the PC has a new address; another device has the port open too
        val reached = mutableListOf<String>()
        val pusher = pusher(pc, known = listOf("192.168.0.15"), reached = reached)

        val first = runBlocking { pusher.push() }
        assertTrue(first.toString(), first is PushOutcome.Pushed)
        assertEquals("it is remembered, so next time it is the known address", listOf("192.168.0.40"), reached)
        assertEquals("every other address of the network was tried, the phone's own not", 253, pc.probes.size)
        assertFalse("192.168.0.23" in pc.probes)
        assertEquals("only the PC with this phone's key was sent anything, not the other device with the port open", listOf("192.168.0.40"), pc.posts.distinct())

        pc.up.clear() // the PC goes off
        val probesBefore = pc.probes.size
        val second = runBlocking { pusher.push() }
        assertTrue(second.toString(), second is PushOutcome.Failed && second.why == PushFailure.UNREACHABLE)
        assertEquals("no second search so soon", probesBefore, pc.probes.size)

        pc.up += "192.168.0.41"
        now += LinkPusher.SCAN_MIN_GAP_MILLIS
        val third = runBlocking { pusher.push() }
        assertTrue("after the wait it looks again and finds it", third is PushOutcome.Pushed)
    }

    @Test fun whenNothingIsFoundTheReasonIsThatNoPcAnswered() {
        val pc = FakePc()
        val outcome = runBlocking { pusher(pc).push() }
        assertTrue(outcome.toString(), outcome is PushOutcome.Failed && outcome.why == PushFailure.UNREACHABLE) // the known address was tried and gave no answer
        val none = runBlocking { pusher(pc, known = emptyList()).push() }
        assertTrue(none.toString(), none is PushOutcome.Failed && none.why == PushFailure.NO_PC)
    }

    @Test fun theOtherDevicesOfANetworkAreItsAddressesWithoutThePhonesOwn() {
        val small = PhoneSubnet("192.168.0.23", 24).otherHosts()
        assertEquals(253, small.size)
        assertEquals("192.168.0.1", small.first())
        assertEquals("192.168.0.254", small.last())
        assertFalse("192.168.0.23" in small)
        // A bigger network gives only the 254 round the phone's own, and a tiny one its own few.
        val big = PhoneSubnet("10.1.2.3", 16).otherHosts()
        assertEquals(253, big.size)
        assertTrue(big.all { it.startsWith("10.1.2.") })
        assertEquals(listOf("192.168.0.6"), PhoneSubnet("192.168.0.5", 30).otherHosts())
        assertTrue(PhoneSubnet("192.168.0.5", 32).otherHosts().isEmpty())
        assertTrue(PhoneSubnet("not an address", 24).otherHosts().isEmpty())
        assertTrue(PhoneSubnet("192.168.0.5", 0).otherHosts().isEmpty())
    }

    // ---- what the Desktop link page says ----

    @Test fun thePageSaysInOneSentenceHowTheLastPushWent() {
        assertEquals("Sent your data to your PC at 12:30.", pushStatusLine(PushStatus(1, ok = true), "12:30"))
        assertEquals("Sent your data to your PC at 12:30, and made 1 change it had waiting.", pushStatusLine(PushStatus(1, ok = true, made = 1), "12:30"))
        assertEquals("Sent your data to your PC at 12:30, and made 3 changes it had waiting.", pushStatusLine(PushStatus(1, ok = true, made = 3), "12:30"))
        assertEquals("Sent your data to your PC at 12:30, and made 2 of the 3 changes it had waiting.", pushStatusLine(PushStatus(1, ok = true, made = 2, refused = 1), "12:30"))
        assertEquals("Couldn't send your data to your PC at 12:30. The PC didn't answer.", pushStatusLine(PushStatus(1, ok = false, note = "The PC didn't answer."), "12:30"))
        assertEquals("Couldn't send your data to your PC at 12:30.", pushStatusLine(PushStatus(1, ok = false), "12:30"))
    }

    // ---- when the phone pushes at all ----

    @Test fun aPcThatAskedForTheDataLatelyIsLeftToAskAndOneThatNeverHasOrNotLatelyIsPushedTo() {
        assertFalse("the PC never asked: it can't reach the phone", pcIsPulling(null, now))
        assertTrue(pcIsPulling(now - 1_000, now))
        assertTrue("right at the edge still counts", pcIsPulling(now - DesktopLinkHost.RECENT_PULL_MILLIS, now))
        assertFalse(pcIsPulling(now - DesktopLinkHost.RECENT_PULL_MILLIS - 1, now))
        assertFalse("an ask from the future (the clock was set back) is not a recent one", pcIsPulling(now + 5_000, now))
    }

    @Test fun pushesCloseTogetherAreOneButAClockSetBackOrTheFirstOneNeverBlocks() {
        assertFalse("none yet", pushIsTooSoon(0L, now))
        assertTrue(pushIsTooSoon(now, now))
        assertTrue(pushIsTooSoon(now - DesktopLinkHost.MIN_PUSH_GAP_MILLIS + 1, now))
        assertFalse("after the gap", pushIsTooSoon(now - DesktopLinkHost.MIN_PUSH_GAP_MILLIS, now))
        assertFalse("a clock set back does not hold pushes off for ever", pushIsTooSoon(now + 60_000, now))
    }

    // ---- the plain socket ----

    /** Answers one connection with [reply], and keeps what it was sent. */
    private class OneShotServer(private val reply: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0)
        val port get() = server.localPort
        val head = StringBuilder()
        val body = ByteArrayOutputStream()
        private val thread = Thread {
            server.accept().use { s ->
                val input = s.getInputStream()
                var last4 = 0
                while (true) {
                    val b = input.read()
                    if (b < 0) return@use
                    head.append(b.toChar())
                    last4 = (last4 shl 8) or b
                    if (last4 == 0x0D0A0D0A) break
                }
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                repeat(length) { body.write(input.read()) }
                s.getOutputStream().apply { write(reply); flush() }
            }
        }.also { it.start() }

        fun finish() = thread.join(5_000)
        override fun close() = server.close()
    }

    private fun http(code: String, body: String) = "HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray()

    @Test fun aPingIsReadForTheFingerprintAndOnlyAMimiPcCounts() {
        OneShotServer(http("200 OK", """{"app":"mimi-pc","protocol":1,"kid":"0123456789abcdef"}""")).use { server ->
            assertEquals("0123456789abcdef", SocketPushTransport(port = server.port).ping("127.0.0.1"))
            server.finish()
            assertTrue(server.head.startsWith("GET /v1/ping HTTP/1.1"))
        }
        OneShotServer(http("200 OK", """{"app":"mimi-pc","protocol":1}""")).use { server ->
            assertEquals("a PC with no pairing shows no fingerprint", "", SocketPushTransport(port = server.port).ping("127.0.0.1"))
        }
        OneShotServer(http("200 OK", """{"app":"a2","protocol":1,"kid":"0123456789abcdef"}""")).use { server ->
            assertNull("another phone's link server is not a PC", SocketPushTransport(port = server.port).ping("127.0.0.1"))
        }
        OneShotServer(http("404 Not Found", "nothing")).use { server ->
            assertNull(SocketPushTransport(port = server.port).ping("127.0.0.1"))
        }
        val closed = ServerSocket(0).use { it.localPort }
        assertNull("nothing there", SocketPushTransport(port = closed).ping("127.0.0.1"))
    }

    @Test fun aPostSendsTheHeadersAndTheBodyExactlyAndReturnsTheAnswer() {
        OneShotServer(http("200 OK", "pong")).use { server ->
            val response = SocketPushTransport(port = server.port).post("127.0.0.1", mapOf("X-A2-Time" to "5", "X-A2-Nonce" to "abc"), byteArrayOf(1, 2, 3, 4))
            server.finish()
            assertEquals(200, response.code)
            assertEquals("pong", String(response.body))
            assertTrue(server.head.startsWith("POST /v1/push HTTP/1.1\r\n"))
            assertTrue("X-A2-Time: 5\r\n" in server.head && "X-A2-Nonce: abc\r\n" in server.head && "Content-Length: 4\r\n" in server.head)
            assertEquals(listOf<Byte>(1, 2, 3, 4), server.body.toByteArray().toList())
        }
    }

    @Test fun aPostToANonAnswerIsAnIoErrorAndNotAnAnswer() {
        val closed = ServerSocket(0).use { it.localPort }
        try {
            SocketPushTransport(port = closed).post("127.0.0.1", emptyMap(), byteArrayOf(1))
            fail("nothing listens there")
        } catch (_: IOException) {
            // as it should
        }
    }

    @Test fun thePortIsListeningOnlyWhileSomethingAcceptsOnIt() {
        ServerSocket(0).use { open ->
            assertTrue(SocketPushTransport(port = open.localPort).listening("127.0.0.1"))
        }
        val closed = ServerSocket(0).use { it.localPort }
        assertFalse(SocketPushTransport(port = closed).listening("127.0.0.1"))
    }
}
