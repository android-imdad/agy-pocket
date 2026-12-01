package io.github.androidimdad.agypocket

import io.github.androidimdad.agypocket.data.MacRecord
import io.github.androidimdad.agypocket.data.SealedSecret
import io.github.androidimdad.agypocket.data.StoredState
import io.github.androidimdad.agypocket.protocol.ChatAppend
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ChatMessageSerializer
import io.github.androidimdad.agypocket.protocol.ChatSnapshot
import io.github.androidimdad.agypocket.protocol.ChatUpdate
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import io.github.androidimdad.agypocket.ui.MacsRoute
import io.github.androidimdad.agypocket.ui.PairRoute
import io.github.androidimdad.agypocket.ui.SessionRoute
import io.github.androidimdad.agypocket.ui.SessionsRoute
import io.github.androidimdad.agypocket.update.ReleaseCheck
import io.github.androidimdad.agypocket.update.SemVer
import io.github.androidimdad.agypocket.update.UpdatePrefs
import io.github.androidimdad.agypocket.update.UpdateResult
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.io.File
import kotlin.reflect.KClass
import kotlin.reflect.typeOf

/**
 * Not a unit test: the `r8SerializationCheck` Gradle task shrinks the app's release
 * classes and this probe with the release build's R8 and rules, then runs this `main`
 * on the JVM against the result. It exercises the app's kotlinx.serialization paths:
 *
 * - every phone-link example in protocol/PROTOCOL.md (argument 1, section 1), decoded and
 *   re-encoded, with every message type the app knows seen at least once, and every chat
 *   message kind (including the bare "More message shapes") decoded into its own type;
 * - the stored Macs and the update settings, round-tripped;
 * - the GitHub release reply and release list reply;
 * - the navigation routes' serializers, found by reflection the way Navigation's
 *   typed routes find them (`serializer(KType)` and `KClass.serializer()`).
 *
 * Any failure throws, and the task fails.
 */
object R8SerializationProbe {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @JvmStatic
    fun main(args: Array<String>) {
        protocol(File(args.single()))
        storedState()
        updates()
        routes()
        println("R8 serialization probe: ok")
    }

    private fun protocol(doc: File) {
        // Section 1 is the phone link; section 2 (the local link) reuses some type names.
        val phoneLink = doc.readText().substringBefore("\n## 2.")
        // A block holds one (possibly multi-line) object, or one object per line.
        val examples = Regex("```json\\n(.*?)\\n```", RegexOption.DOT_MATCHES_ALL)
            .findAll(phoneLink)
            .flatMap { block ->
                val body = block.groupValues[1]
                if (runCatching { Json.parseToJsonElement(body) }.isSuccess) {
                    sequenceOf(body)
                } else {
                    body.lines().asSequence().filter { it.trimStart().startsWith("{") }
                }
            }
            .toList()
        val seen = mutableSetOf<String>()
        val chatKinds = mutableSetOf<String>()
        for (text in examples) {
            val obj = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: continue
            val type = (obj["type"] as? JsonPrimitive)?.content
            if (type == null) {
                // The chat view's "More message shapes": bare messages, no `type`.
                if ("kind" in obj) {
                    val message = ProtocolJson.json.decodeFromString(ChatMessageSerializer, text)
                    chatKinds += chatKind(message)
                    val again = ProtocolJson.json.encodeToString(ChatMessageSerializer, message)
                    check(ProtocolJson.json.decodeFromString(ChatMessageSerializer, again) == message) { "round trip $text" }
                }
                continue
            }
            when (type) {
                in ProtocolJson.serverTypes -> {
                    val message = checkNotNull(ProtocolJson.decodeServer(text)) { "decode $type" }
                    check(ProtocolJson.decodeServer(ProtocolJson.encodeServer(message)) == message) { "round trip $type" }
                    val chat = when (message) {
                        is ChatSnapshot -> message.messages
                        is ChatAppend -> message.messages
                        is ChatUpdate -> listOf(message.message)
                        else -> emptyList()
                    }
                    chat.forEach { chatKinds += chatKind(it) }
                    seen += type
                }
                in CLIENT_TYPES -> {
                    val message = ProtocolJson.decodeClient(text)
                    check(ProtocolJson.decodeClient(ProtocolJson.encode(message)) == message) { "round trip $type" }
                    seen += type
                }
            }
        }
        val missing = (ProtocolJson.serverTypes + CLIENT_TYPES) - seen
        check(missing.isEmpty()) { "PROTOCOL.md examples never exercised: $missing" }
        // Every chat message in the examples decodes into its own type, none as Unknown.
        val missingKinds = setOf("user", "agent", "tool", "notice", "gap", "divider") - chatKinds
        check(missingKinds.isEmpty() && "unknown" !in chatKinds) { "PROTOCOL.md chat kinds: $chatKinds, missing $missingKinds" }
    }

    private fun chatKind(message: ChatMessage): String = when (message) {
        is ChatMessage.User -> "user"
        is ChatMessage.Agent -> "agent"
        is ChatMessage.Tool -> "tool"
        is ChatMessage.Notice -> "notice"
        is ChatMessage.Gap -> "gap"
        is ChatMessage.Divider -> "divider"
        is ChatMessage.Unknown -> "unknown"
    }

    private fun storedState() {
        val state = StoredState(
            macs = listOf(
                MacRecord(
                    macId = "m_1",
                    macName = "Studio Mac",
                    addrs = listOf("192.168.1.20:47347", "100.101.102.103:47347"),
                    pin = "pin",
                    deviceId = "d_1",
                    deviceSecret = SealedSecret("Y3Q", "aXY"),
                    lastGoodAddr = "192.168.1.20:47347",
                    epoch = "e_1",
                    ack = 41,
                    blockedCode = null,
                ),
            ),
        )
        val text = json.encodeToString(StoredState.serializer(), state)
        check("\"mac_id\":\"m_1\"" in text && "\"device_secret\"" in text) { "stored field names: $text" }
        check(json.decodeFromString(StoredState.serializer(), text) == state) { "stored state round trip" }
    }

    private fun updates() {
        val prefs = UpdatePrefs(autoCheck = false, lastCheckAt = 5, availableVersion = "0.2.0")
        val text = json.encodeToString(UpdatePrefs.serializer(), prefs)
        check("\"auto_check\":false" in text) { "update settings field names: $text" }
        check(json.decodeFromString(UpdatePrefs.serializer(), text) == prefs) { "update settings round trip" }
        val reply = """{"tag_name":"v9.0.0","html_url":"${ReleaseCheck.RELEASES_PAGE_PREFIX}tag/v9.0.0","draft":false,"prerelease":false}"""
        val result = ReleaseCheck.evaluate(SemVer(0, 1, 0), 200, reply)
        check(result is UpdateResult.Available && result.release.version == SemVer(9, 0, 0)) { "release reply: $result" }
        val list = """[{"tag_name":"v9.0.0-rc.1","html_url":"${ReleaseCheck.RELEASES_PAGE_PREFIX}tag/v9.0.0-rc.1",""" +
            """"draft":false,"prerelease":true,"name":"x"},""" +
            """{"tag_name":"v8.0.0","html_url":"${ReleaseCheck.RELEASES_PAGE_PREFIX}tag/v8.0.0"}]"""
        val newest = ReleaseCheck.evaluateList(SemVer(0, 1, 0, listOf("rc", "1")), 200, list)
        check(newest is UpdateResult.Available && newest.release.version == SemVer(9, 0, 0, listOf("rc", "1"))) {
            "release list reply: $newest"
        }
    }

    @OptIn(InternalSerializationApi::class)
    private fun routes() {
        fun <T : Any> roundTrip(serializer: KSerializer<T>, value: T) {
            val text = json.encodeToString(serializer, value)
            check(json.decodeFromString(serializer, text) == value) { "route round trip $value" }
        }

        @Suppress("UNCHECKED_CAST")
        fun <T : Any> byType(value: T, kClass: KClass<T>, typed: KSerializer<Any?>) {
            roundTrip(typed as KSerializer<T>, value)
            roundTrip(kClass.serializer(), value)
        }
        byType(SessionRoute("m_1", "s_1"), SessionRoute::class, serializer(typeOf<SessionRoute>()))
        byType(SessionsRoute("m_1"), SessionsRoute::class, serializer(typeOf<SessionsRoute>()))
        byType(MacsRoute, MacsRoute::class, serializer(typeOf<MacsRoute>()))
        byType(PairRoute, PairRoute::class, serializer(typeOf<PairRoute>()))
    }

    private val CLIENT_TYPES = setOf("pair", "hello", "ack", "subscribe", "unsubscribe", "unpair", "input")
}
