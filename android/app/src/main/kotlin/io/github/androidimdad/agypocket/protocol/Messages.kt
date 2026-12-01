@file:OptIn(ExperimentalSerializationApi::class)

package io.github.androidimdad.agypocket.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Phone-link messages from protocol/PROTOCOL.md, section 1 (protocol version 1).
 *
 * Field names on the wire are snake_case. Optional fields carry defaults so a
 * daemon that omits them still decodes; unknown fields are ignored by [ProtocolJson].
 */
const val PROTOCOL_VERSION: Int = 1

// ---------------------------------------------------------------------------
// Shared shapes
// ---------------------------------------------------------------------------

@Serializable
enum class SessionState {
    @SerialName("starting") STARTING,
    @SerialName("idle") IDLE,
    @SerialName("working") WORKING,
    @SerialName("card") CARD,
    @SerialName("interrupted") INTERRUPTED,
    @SerialName("exit_pending") EXIT_PENDING,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
enum class CardKind {
    @SerialName("command") COMMAND,
    @SerialName("file") FILE,
    @SerialName("question") QUESTION,
    @SerialName("trust") TRUST,
    @SerialName("approval") APPROVAL,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
data class CardOption(
    val index: Int,
    val label: String,
    val highlighted: Boolean = false,
    @SerialName("write_in") val writeIn: Boolean = false,
)

@Serializable
data class Card(
    val id: String,
    val kind: CardKind = CardKind.UNKNOWN,
    val title: String = "",
    val question: String = "",
    /** What the card is about in one line (the command, the file path, the folder). */
    val summary: String? = null,
    val detail: List<String> = emptyList(),
    val options: List<CardOption> = emptyList(),
    @SerialName("write_in") val writeIn: Boolean = false,
    @SerialName("answer_open") val answerOpen: Boolean = false,
    @SerialName("answer_text") val answerText: String? = null,
)

@Serializable
data class Session(
    val id: String,
    val cwd: String = "",
    val project: String = "",
    @SerialName("started_at") val startedAt: Long = 0,
    val state: SessionState = SessionState.UNKNOWN,
    val card: Card? = null,
)

@Serializable
data class Cursor(
    val row: Int = 0,
    val col: Int = 0,
    val visible: Boolean = false,
)

/** One styled run of a screen line. Omitted fields mean "terminal default" / false. */
@Serializable
data class ScreenRun(
    val t: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fg: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bg: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val b: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val d: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val i: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val u: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val inv: Boolean = false,
)

/** Error codes from PROTOCOL.md. Kept as strings so unknown future codes still decode. */
object ErrorCodes {
    const val BAD_TOKEN = "bad_token"
    const val TOKEN_USED = "token_used"
    const val TOKEN_EXPIRED = "token_expired"
    const val AUTH_FAILED = "auth_failed"
    const val REVOKED = "revoked"
    const val RATE_LIMITED = "rate_limited"
    const val VERSION = "version"
    const val NOT_AUTHENTICATED = "not_authenticated"
    const val BAD_REQUEST = "bad_request"
    const val UNKNOWN_SESSION = "unknown_session"

    /** The input named a card that is no longer open, or that was already answered. */
    const val CARD_STALE = "card_stale"

    /** A card answer without `card_id`: an option, or text while a write-in card is open. */
    const val CARD_REQUIRED = "card_required"

    /** Text found an agy panel holding the keyboard that did not close, so nothing was typed. */
    const val PANEL_OPEN = "panel_open"

    /** A panel action named a panel that is no longer on screen (or a key it does not list); nothing was typed. */
    const val PANEL_STALE = "panel_stale"
}

// ---------------------------------------------------------------------------
// Phone to Mac
// ---------------------------------------------------------------------------

@Serializable
sealed interface ClientMessage

@Serializable
@SerialName("pair")
data class PairRequest(
    val v: Int,
    val token: String,
    @SerialName("device_name") val deviceName: String,
) : ClientMessage {
    override fun toString(): String = "PairRequest(v=$v, token=<redacted>, deviceName=$deviceName)"
}

@Serializable
@SerialName("hello")
data class Hello(
    val v: Int,
    @SerialName("device_id") val deviceId: String,
    val secret: String,
    /** Epoch of the last `welcome` seen; omitted (with [ack]) before the first one. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val epoch: String? = null,
    /** Highest event `seq` handled in [epoch]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ack: Long? = null,
) : ClientMessage {
    override fun toString(): String =
        "Hello(v=$v, deviceId=$deviceId, secret=<redacted>, epoch=$epoch, ack=$ack)"
}

@Serializable
@SerialName("ack")
data class Ack(val seq: Long) : ClientMessage

/**
 * Asks for the session's screen mirror, and with [chat] for its chat view too. A daemon
 * from before M4 ignores [chat] and sends screens only.
 */
@Serializable
@SerialName("subscribe")
data class Subscribe(
    @SerialName("session_id") val sessionId: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val chat: Boolean = false,
) : ClientMessage

@Serializable
@SerialName("unsubscribe")
data class Unsubscribe(@SerialName("session_id") val sessionId: String) : ClientMessage

/** Asks the Mac to forget this phone (the phone's "Forget"); answered with [Unpaired]. */
@Serializable
@SerialName("unpair")
data object Unpair : ClientMessage

@Serializable
@SerialName("input")
data class InputMessage(
    @SerialName("session_id") val sessionId: String,
    val input: Input,
) : ClientMessage

@Serializable
enum class Key {
    @SerialName("enter") ENTER,
    @SerialName("esc") ESC,
    @SerialName("up") UP,
    @SerialName("down") DOWN,
    @SerialName("left") LEFT,
    @SerialName("right") RIGHT,
    @SerialName("tab") TAB,
    @SerialName("shift-tab") SHIFT_TAB,
    @SerialName("backspace") BACKSPACE,
    @SerialName("ctrl-c") CTRL_C,

    /** Page Up and Down scroll a panel; sent only to a Mac with [FEATURE_PANEL]. */
    @SerialName("page-up") PAGE_UP,
    @SerialName("page-down") PAGE_DOWN,
}

/** The `input` object of an [InputMessage], discriminated by `kind`. */
@Serializable
@JsonClassDiscriminator("kind")
sealed interface Input {
    /**
     * Answers option [index] of card [cardId]. The id is required: the Mac applies the
     * answer only while that card is open and unanswered, and refuses it without one.
     */
    @Serializable
    @SerialName("option")
    data class Option(
        val index: Int,
        @SerialName("card_id") val cardId: String,
    ) : Input

    /**
     * Types [text]. Text that answers a card's write-in box needs [cardId] and is gated
     * like an option; text while no write-in card is open has none.
     */
    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
        val submit: Boolean,
        @SerialName("card_id") @EncodeDefault(EncodeDefault.Mode.NEVER) val cardId: String? = null,
    ) : Input

    @Serializable
    @SerialName("key")
    data class KeyPress(val key: Key) : Input

    /**
     * Presses [action], one of the actions panel [panelId] lists; the Mac types its key only
     * while that panel is still on screen. Sent only to a Mac with [FEATURE_PANEL].
     */
    @Serializable
    @SerialName("panel_action")
    data class PanelAction(
        val action: String,
        @SerialName("panel_id") val panelId: String,
    ) : Input
}

// ---------------------------------------------------------------------------
// Mac to phone
// ---------------------------------------------------------------------------

@Serializable
sealed interface ServerMessage

/** A queued event: carries a per-epoch [seq] and is acknowledged with [Ack]. */
interface Event {
    val seq: Long
    val sessionId: String
}

@Serializable
@SerialName("paired")
data class Paired(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_secret") val deviceSecret: String,
    @SerialName("mac_id") val macId: String,
    @SerialName("mac_name") val macName: String,
) : ServerMessage {
    override fun toString(): String =
        "Paired(deviceId=$deviceId, deviceSecret=<redacted>, macId=$macId, macName=$macName)"
}

@Serializable
@SerialName("welcome")
data class Welcome(
    val v: Int = PROTOCOL_VERSION,
    @SerialName("mac_id") val macId: String,
    @SerialName("mac_name") val macName: String,
    /** The Mac's current `ip:port` addresses; empty from a daemon before M2. */
    val addrs: List<String> = emptyList(),
    val epoch: String,
    @SerialName("last_seq") val lastSeq: Long = 0,
    val sessions: List<Session> = emptyList(),
    /**
     * Optional parts of the protocol the daemon speaks ([FEATURE_CHAT], [FEATURE_PANEL],
     * [FEATURE_COMMANDS]); empty from a daemon before M4.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val features: List<String> = emptyList(),
    /** agy's built-in slash commands, for the reply box's `/` list; empty from a Mac without [FEATURE_COMMANDS]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commands: List<SlashCommand> = emptyList(),
) : ServerMessage

/** The `features` entry of a daemon that sends the chat view. */
const val FEATURE_CHAT: String = "chat"

/** The `features` entry of a daemon that sends panels and takes the page keys. */
const val FEATURE_PANEL: String = "panel"

/** The `features` entry of a daemon whose `welcome` lists agy's slash commands. */
const val FEATURE_COMMANDS: String = "commands"

/** One of agy's built-in slash commands: [name] and [aliases] without the slash. */
@Serializable
data class SlashCommand(
    val name: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val aliases: List<String> = emptyList(),
    val description: String = "",
)

/** Reply to [Unpair]: the Mac forgot this phone and closes the connection. */
@Serializable
@SerialName("unpaired")
data object Unpaired : ServerMessage

@Serializable
@SerialName("error")
data class ErrorMessage(
    val code: String,
    val message: String? = null,
    /** For `card_stale`: the session and card the refused input named. */
    @SerialName("session_id") @EncodeDefault(EncodeDefault.Mode.NEVER) val sessionId: String? = null,
    @SerialName("card_id") @EncodeDefault(EncodeDefault.Mode.NEVER) val cardId: String? = null,
) : ServerMessage

@Serializable
@SerialName("session_started")
data class SessionStarted(
    override val seq: Long,
    val session: Session,
    /** A running session registered again after the daemon restarted (same id, current card). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val resumed: Boolean = false,
) : ServerMessage, Event {
    override val sessionId: String get() = session.id
}

@Serializable
@SerialName("state")
data class StateChanged(
    override val seq: Long,
    @SerialName("session_id") override val sessionId: String,
    val state: SessionState = SessionState.UNKNOWN,
) : ServerMessage, Event

@Serializable
@SerialName("card")
data class CardOpened(
    override val seq: Long,
    @SerialName("session_id") override val sessionId: String,
    val card: Card,
) : ServerMessage, Event

@Serializable
@SerialName("card_resolved")
data class CardResolved(
    override val seq: Long,
    @SerialName("session_id") override val sessionId: String,
    @SerialName("card_id") val cardId: String,
) : ServerMessage, Event

@Serializable
@SerialName("finished")
data class Finished(
    override val seq: Long,
    @SerialName("session_id") override val sessionId: String,
) : ServerMessage, Event

@Serializable
@SerialName("session_ended")
data class SessionEnded(
    override val seq: Long,
    @SerialName("session_id") override val sessionId: String,
    @SerialName("exit_code") val exitCode: Int? = null,
) : ServerMessage, Event

/** `(1–27 of 30 lines)`: the panel shows lines [first] to [last] of [total]. */
@Serializable
data class PanelScroll(val first: Int, val last: Int, val total: Int)

/** One of a panel's keys: [id] is agy's name for it (`y`, `shift+a`, `enter`), [label] what it does. */
@Serializable
data class PanelAction(val id: String, val label: String = "")

/**
 * A panel that holds agy's keyboard (`/usage`, the `/model` picker, the `/artifact`
 * review): its [id] (new whenever its keys change), its [title] (empty when it has none),
 * its [rows] as plain text, agy's key [hint] row, where it is scrolled to when it scrolls,
 * its own keys as [actions] in agy's order, and what Esc does ([closeLabel]).
 */
@Serializable
data class Panel(
    val id: String = "",
    val title: String = "",
    val rows: List<String> = emptyList(),
    val hint: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val scroll: PanelScroll? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val actions: List<PanelAction> = emptyList(),
    @SerialName("close_label") @EncodeDefault(EncodeDefault.Mode.NEVER) val closeLabel: String? = null,
)

/** The session's [panel] opened or changed, or it closed ([panel] null). Not queued, no `seq`. */
@Serializable
@SerialName("panel")
data class PanelMessage(
    @SerialName("session_id") val sessionId: String,
    val panel: Panel? = null,
) : ServerMessage

/** A screen mirror frame. Not queued, no `seq`. */
@Serializable
@SerialName("screen")
data class Screen(
    @SerialName("session_id") val sessionId: String,
    val cols: Int,
    val rows: Int,
    val cursor: Cursor = Cursor(),
    @SerialName("alt_screen") val altScreen: Boolean = false,
    val lines: List<List<ScreenRun>> = emptyList(),
) : ServerMessage
