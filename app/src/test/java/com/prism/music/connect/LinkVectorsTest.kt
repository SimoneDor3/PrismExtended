package com.prism.music.connect

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/**
 * Prism Desktop, plan S0.5 (F-009 AC-001, protocol part): the link's numbers as this app works them out, written to
 * `desktop-rust/core/tests/fixtures/link/vectors.json` for the PC's Rust port to match byte for byte (`desktop-rust/core/tests/link.rs`).
 * Every input is fixed (no random numbers), so the file only changes when the Kotlin link does.
 * Gradle runs unit tests from `app/`, so the file is at `../desktop-rust/...`.
 */
class LinkVectorsTest {
    private val hex = LinkKeys::hex
    private fun unhex(s: String) = LinkKeys.unhex(s)!!

    /** [n] fixed bytes for [label]: SHA-256 of the label and a counter, chained. */
    private fun bytes(label: String, n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (out.size() < n) {
            out.write(MessageDigest.getInstance("SHA-256").digest("prism-vector|$label|${i++}".toByteArray()))
        }
        return out.toByteArray().copyOf(n)
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to json(v) })
    private fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is ByteArray -> JsonPrimitive(hex(v))
        is List<*> -> JsonArray(v.map(::json))
        else -> error("not a JSON value: $v")
    }

    /** The transcript string, as [HandoffPeer] builds it (it's private there: called by reflection, never copied). */
    private fun transcript(callerDevice: String, receiverDevice: String, callerKey: String, receiverKey: String, callerNonce: String, receiverNonce: String, callerTv: Boolean, receiverTv: Boolean): String {
        val local = object : HandoffLocal {
            override val name = "vectors"
            override val device = "vectors"
            override fun secretFor(device: String): String? = null
            override fun savePairing(device: String, name: String, secret: String) = Unit
            override fun forget(device: String) = Unit
            override fun showCode(code: String?, from: String) = Unit
            override fun snapshot(): HandoffSnapshot? = null
            override fun takeOver(s: HandoffSnapshot, from: String): String? = null
            override fun stepAside() = Unit
        }
        val m = HandoffPeer::class.java.getDeclaredMethod(
            "transcript",
            String::class.java, String::class.java, String::class.java, String::class.java, String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return m.invoke(HandoffPeer(local), callerDevice, receiverDevice, callerKey, receiverKey, callerNonce, receiverNonce, callerTv, receiverTv) as String
    }

    private fun x25519(): JsonObject {
        // RFC 7748 §5.2 (both single-step vectors), then fixed scalars and points, one with u's top bit set (it's cleared).
        val mult = mutableListOf(
            Triple(unhex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"), unhex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"), "rfc7748-5.2-1"),
            Triple(unhex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"), unhex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"), "rfc7748-5.2-2"),
        )
        for (i in 0 until 6) mult += Triple(bytes("x25519-scalar-$i", 32), bytes("x25519-u-$i", 32).also { if (i % 2 == 0) it[31] = (it[31].toInt() or 0x80).toByte() }, "fixed-$i")
        val scalarMult = mult.map { (k, u, name) -> obj("name" to name, "scalar" to k, "u" to u, "out" to X25519.scalarMult(k, u)) }

        val privates = (0 until 4).map { bytes("x25519-private-$it", 32) } + listOf(
            unhex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"),
            unhex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"),
        )
        val keys = privates.map { obj("private" to it, "public" to X25519.publicKey(it)) }

        val shared = mutableListOf<JsonObject>()
        for (a in privates.indices) for (b in privates.indices) if (a != b) {
            shared += obj("private" to privates[a], "public" to X25519.publicKey(privates[b]), "shared" to X25519.shared(privates[a], X25519.publicKey(privates[b])))
        }
        // Points of small order make an all-zero secret: refused (null).
        val zero = ByteArray(32)
        val one = ByteArray(32).also { it[0] = 1 }
        for (p in listOf(zero, one)) shared += obj("private" to privates[0], "public" to p, "shared" to X25519.shared(privates[0], p))
        assertEquals(null, X25519.shared(privates[0], zero))
        return obj("scalar_mult" to scalarMult, "keys" to keys, "shared" to shared)
    }

    private fun hkdf(): List<JsonObject> {
        val cases = listOf(
            Triple(bytes("hkdf-ikm-0", 32), ByteArray(0), "" to 32), // no salt: 32 zero bytes
            Triple(bytes("hkdf-ikm-1", 32), "prism-pair".toByteArray(), "prism-pair|x" to 32),
            Triple(bytes("hkdf-ikm-2", 32), bytes("hkdf-salt-2", 32), "prism-session|x" to 64),
            Triple(bytes("hkdf-ikm-3", 22), bytes("hkdf-salt-3", 13), "info with ünïcödé ·" to 42),
            Triple(bytes("hkdf-ikm-4", 80), bytes("hkdf-salt-4", 80), "long" to 100),
            Triple(bytes("hkdf-ikm-5", 32), bytes("hkdf-salt-5", 32), "one" to 1),
        )
        return cases.map { (ikm, salt, p) ->
            obj("ikm" to ikm, "salt" to salt, "info" to p.first, "length" to p.second, "okm" to LinkKeys.hkdf(ikm, salt, p.first, p.second))
        }
    }

    private fun transcripts(): List<JsonObject> {
        val cases = listOf(
            listOf("phone-1", "pc-1", hex(bytes("t-ck-0", 32)), hex(bytes("t-rk-0", 32)), hex(bytes("t-cn-0", 16)), hex(bytes("t-rn-0", 16)), false, true),
            listOf("9f2c3a1e-77aa-4d0e-b1a2-0c1d2e3f4a5b", "desk-ü·😀", hex(bytes("t-ck-1", 32)), hex(bytes("t-rk-1", 32)), hex(bytes("t-cn-1", 16)), hex(bytes("t-rn-1", 16)), true, false),
            listOf("a|b", "", "", "", "", "", true, true),
            listOf("x", "y", "k1", "k2", "n1", "n2", false, false),
        )
        return cases.map { c ->
            val text = transcript(c[0] as String, c[1] as String, c[2] as String, c[3] as String, c[4] as String, c[5] as String, c[6] as Boolean, c[7] as Boolean)
            obj(
                "caller_device" to c[0], "receiver_device" to c[1], "caller_key" to c[2], "receiver_key" to c[3],
                "caller_nonce" to c[4], "receiver_nonce" to c[5], "caller_tv" to c[6], "receiver_tv" to c[7], "text" to text,
            )
        }
    }

    private fun keysAndProofs(transcripts: List<String>): Triple<List<JsonObject>, List<JsonObject>, List<JsonObject>> {
        val pairing = mutableListOf<JsonObject>()
        val session = mutableListOf<JsonObject>()
        val proofs = mutableListOf<JsonObject>()
        transcripts.forEachIndexed { i, t ->
            val shared = bytes("shared-$i", 32)
            val pk = LinkKeys.pairingKey(shared, t)
            pairing += obj("shared" to shared, "transcript" to t, "key" to pk)
            val (toReceiver, toCaller) = LinkKeys.sessionKeys(shared, pk, t)
            session += obj("shared" to shared, "pairing_key" to pk, "transcript" to t, "to_receiver" to toReceiver, "to_caller" to toCaller)
            for (side in listOf("c", "s")) proofs += obj("pairing_key" to pk, "side" to side, "transcript" to t, "mac" to LinkKeys.proof(pk, side, t))
        }
        return Triple(pairing, session, proofs)
    }

    private fun passkey(): JsonObject {
        val bits = mutableListOf<JsonObject>()
        for (code in listOf("000000", "123456", "999999", "012345", "482913", "abc", "", "1048575")) {
            for (round in 0 until Passkey.ROUNDS) bits += obj("code" to code, "round" to round, "bit" to Passkey.bit(code, round))
        }
        val commits = mutableListOf<JsonObject>()
        val opens = mutableListOf<JsonObject>()
        for (i in 0 until 6) {
            val nonce = bytes("pk-nonce-$i", 16)
            val own = bytes("pk-own-$i", 32)
            val other = bytes("pk-other-$i", 32)
            val side = if (i % 2 == 0) "c" else "s"
            val bit = i % 2
            val c = Passkey.commit(nonce, side, own, other, bit)
            commits += obj("nonce" to nonce, "side" to side, "own" to own, "other" to other, "bit" to bit, "commitment" to c)
            // The other side checks it: their key first, then its own.
            fun open(commitment: String, revealed: ByteArray, s: String, theirs: ByteArray, mine: ByteArray, b: Int) {
                opens += obj("commitment" to commitment, "revealed" to revealed, "side" to s, "theirs" to theirs, "mine" to mine, "bit" to b, "opens" to Passkey.opens(commitment, revealed, s, theirs, mine, b))
            }
            open(c, nonce, side, own, other, bit) // holds
            open(c, nonce, side, own, other, 1 - bit) // the wrong bit
            open(c, bytes("pk-other-nonce-$i", 16), side, own, other, bit) // another number
            open(c, nonce, side, other, own, bit) // the keys swapped
            open(c, nonce, if (side == "c") "s" else "c", own, other, bit) // the other role
            open(c.uppercase(), nonce, side, own, other, bit) // the same digits in capitals: not the same text
        }
        return obj("rounds" to Passkey.ROUNDS, "bits" to bits, "commit" to commits, "opens" to opens)
    }

    private fun sealed(): JsonObject {
        val sendKey = bytes("sealed-send", 32)
        val receiveKey = bytes("sealed-receive", 32)
        val ch = SealedChannel(sendKey = sendKey, receiveKey = receiveKey)
        val plains = (0 until 300).map { i ->
            when (i) {
                0 -> ByteArray(0)
                1 -> "{\"t\":\"ok\"}".toByteArray()
                2 -> "ünïcödé · 😀".toByteArray()
                3 -> bytes("sealed-big", 5000)
                else -> "message $i".toByteArray()
            }
        }
        // Every message in order (the counter's second byte turns over at 256).
        val messages = plains.mapIndexed { i, p -> obj("index" to i, "plain" to p, "sealed" to ch.seal(p)) }

        // The receiving side of the same direction: in order only, once only, unaltered only.
        val sealedAt = messages.map { unhex((it["sealed"] as JsonPrimitive).content) }
        val rx = SealedChannel(sendKey = receiveKey, receiveKey = sendKey)
        val steps = mutableListOf<JsonObject>()
        fun step(what: String, s: ByteArray) { steps += obj("what" to what, "sealed" to s, "plain" to rx.open(s)) }
        step("second before first", sealedAt[1])
        step("first", sealedAt[0])
        step("first again", sealedAt[0])
        step("second altered", sealedAt[1].copyOf().also { it[3] = (it[3].toInt() xor 1).toByte() })
        step("second, tag altered", sealedAt[1].copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x80).toByte() })
        step("too short", byteArrayOf(1, 2, 3))
        step("nothing", ByteArray(0))
        step("second", sealedAt[1])
        step("third", sealedAt[2])
        return obj("send_key" to sendKey, "receive_key" to receiveKey, "messages" to messages, "open_steps" to steps)
    }

    private fun wireMessages(): List<HMsg> = listOf(
        HMsg.Hello("Simone’s Pixel", "phone-1", Handoff.VERSION, hex(bytes("w-key-0", 32)), hex(bytes("w-nonce-0", 16)), tv = false),
        HMsg.Hello("Prism · Desk \"PC\"", "pc-1", Handoff.VERSION, hex(bytes("w-key-1", 32)), hex(bytes("w-nonce-1", 16)), tv = true),
        HMsg.Challenge("Living room TV", "tv-1", hex(bytes("w-nonce-2", 16)), hex(bytes("w-key-2", 32)), tv = true),
        HMsg.Challenge("Phone", "phone-2", hex(bytes("w-nonce-3", 16)), hex(bytes("w-key-3", 32))),
        HMsg.Auth(hex(bytes("w-mac-0", 32))),
        HMsg.AuthOk(hex(bytes("w-mac-1", 32))),
        HMsg.PairRequest,
        HMsg.EnterCode,
        HMsg.Commit(hex(bytes("w-commit", 32))),
        HMsg.Reveal(hex(bytes("w-reveal", 16))),
        HMsg.Paired,
        HMsg.Ok,
        HMsg.Denied("That code didn't match. Try again."),
        HMsg.Denied("Desk isn't paired with Pixel any more.", unpaired = true),
        HMsg.SignIn(linkedMapOf("cookie" to "s:SAPISID=abc; SID=\"q\\\"", "visitor" to "v:é😀\n"), "simone@example.com"),
        HMsg.BringBegin(123_456_789_012L, hex(bytes("w-sha", 32)), 3),
        HMsg.BringChunk(0, java.util.Base64.getEncoder().encodeToString(bytes("w-chunk", 300))),
        HMsg.BringGot(2),
        HMsg.BringEnd,
    )

    /** Lines that are or aren't messages, and what this app makes of each (encoded again; null: not a message). */
    private fun decodeCases(): List<JsonObject> = listOf(
        """{"t":"hello","name":"Old phone","device":"old-1","version":1}""",
        """{"t":"hello","name":"N","device":"d"}""",
        """{"t":"auth","mac":"ab","extra":1,"more":{"x":[1,2]}}""",
        """{"t":"denied","reason":"x"}""",
        """{"t":"ok"}""",
        """{"t":"paired"}""",
        """{"t":"nope"}""",
        """{"t":"auth"}""",
        """{"name":"x","device":"y"}""",
        """not a message""",
        """[]""",
        "",
    ).map { line -> obj("line" to line, "decoded" to HWire.decode(line)?.let(HWire::encode)) }

    /** The same messages as sealed lines ("e:" and Base64), as [HLink] really sends them. */
    private fun sealedLines(sendKey: ByteArray, receiveKey: ByteArray, messages: List<HMsg>): List<String> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            server.accept().use { far ->
                HLink(client).use { link ->
                    link.channel = SealedChannel(sendKey = sendKey, receiveKey = receiveKey)
                    for (m in messages) assertTrue(link.send(m))
                }
                return far.getInputStream().bufferedReader(Charsets.UTF_8).readLines()
            }
        }
    }

    private fun wire(): JsonObject {
        val messages = wireMessages()
        val plain = messages.map { HWire.encode(it) }
        val sendKey = bytes("wire-send", 32)
        val receiveKey = bytes("wire-receive", 32)
        val lines = sealedLines(sendKey, receiveKey, messages)
        assertEquals(messages.size, lines.size)
        return obj(
            "plain_max_line" to HLink.PLAIN_MAX_LINE,
            "sealed_max_line" to HLink.SEALED_MAX_LINE,
            "plain" to plain,
            "decode" to decodeCases(),
            "sealed" to obj(
                "send_key" to sendKey,
                "receive_key" to receiveKey,
                "lines" to lines.mapIndexed { i, line -> obj("line" to line, "plain" to plain[i]) },
            ),
        )
    }

    @Test fun f009Ac001WritesTheLinkVectors() {
        val transcripts = transcripts()
        val (pairing, session, proofs) = keysAndProofs(transcripts.map { (it["text"] as JsonPrimitive).content })
        val all = obj(
            "about" to "Written by app/src/test/java/com/prism/music/connect/LinkVectorsTest.kt (plan S0.5). Bytes are lowercase hex. Do not edit by hand.",
            "version" to Handoff.VERSION,
            "x25519" to x25519(),
            "hkdf" to hkdf(),
            "transcript" to transcripts,
            "pairing_key" to pairing,
            "session_keys" to session,
            "proof" to proofs,
            "passkey" to passkey(),
            "sealed" to sealed(),
            "wire" to wire(),
        )
        val file = File("../desktop-rust/core/tests/fixtures/link/vectors.json")
        file.parentFile!!.mkdirs()
        file.writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), all) + "\n")

        // Read back: what's written is what the PC is held to.
        val back = Json.parseToJsonElement(file.readText()) as JsonObject
        assertNotNull(back["wire"])
        assertEquals(all, back)
    }
}
