package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A board. A conversation board ([ownerConversationId] set) dies with its conversation; a
 * persistent board outlives every assistant and conversation it was bound to.
 */
@Entity(
    tableName = "board",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["owner_conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("owner_conversation_id")],
)
data class BoardEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("name")
    val name: String,
    /** `PERSISTENT` or `CONVERSATION` ([me.rerere.rikkihub.data.board.BoardKind]). */
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("owner_conversation_id")
    val ownerConversationId: String? = null,
    @ColumnInfo("head_revision_id")
    val headRevisionId: String? = null,
    /** JSON [me.rerere.rikkihub.data.board.BoardSettings]. */
    @ColumnInfo("settings", defaultValue = "'{}'")
    val settings: String = "{}",
    /** JSON [me.rerere.rikkihub.data.board.BoardLayout]. */
    @ColumnInfo("layout", defaultValue = "'{}'")
    val layout: String = "{}",
    @ColumnInfo("locked", defaultValue = "0")
    val locked: Boolean = false,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

/** The board new and existing conversations of an assistant use unless they bind their own. */
@Entity(
    tableName = "board_assistant_binding",
    foreignKeys = [
        ForeignKey(
            entity = BoardEntity::class,
            parentColumns = ["id"],
            childColumns = ["board_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("board_id")],
)
data class BoardAssistantBindingEntity(
    @PrimaryKey
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("board_id")
    val boardId: String,
)

@Entity(
    tableName = "board_conversation_binding",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = BoardEntity::class,
            parentColumns = ["id"],
            childColumns = ["board_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("board_id")],
)
data class BoardConversationBindingEntity(
    @PrimaryKey
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("board_id")
    val boardId: String,
)

/**
 * Where a conversation picked up a board: [baseRevisionId] is the head at that moment, shown
 * until the conversation writes its own revision. [seenHeadRevisionId] is the head the user last
 * synced or dismissed, so "updated elsewhere" is offered once per new head.
 */
@Entity(
    tableName = "board_session",
    primaryKeys = ["board_id", "conversation_id"],
    foreignKeys = [
        ForeignKey(
            entity = BoardEntity::class,
            parentColumns = ["id"],
            childColumns = ["board_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversation_id")],
)
data class BoardSessionEntity(
    @ColumnInfo("board_id")
    val boardId: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("base_revision_id")
    val baseRevisionId: String?,
    @ColumnInfo("seen_head_revision_id")
    val seenHeadRevisionId: String?,
)

/**
 * A full snapshot of a board. [conversationId] + [anchorMessageId] tie it to the reply (or user
 * message) it belongs to; both null for edits made outside any conversation. Not a foreign key:
 * a persistent board keeps its history after the conversation is deleted.
 */
@Entity(
    tableName = "board_revision",
    foreignKeys = [
        ForeignKey(
            entity = BoardEntity::class,
            parentColumns = ["id"],
            childColumns = ["board_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["board_id", "conversation_id"]),
        Index(value = ["board_id", "created_at"]),
    ],
)
data class BoardRevisionEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("board_id")
    val boardId: String,
    @ColumnInfo("parent_revision_id")
    val parentRevisionId: String?,
    @ColumnInfo("conversation_id")
    val conversationId: String?,
    @ColumnInfo("anchor_message_id")
    val anchorMessageId: String?,
    @ColumnInfo("created_at")
    val createdAt: Long,
    /** [me.rerere.rikkihub.data.board.BoardRevisionSource] name. */
    @ColumnInfo("source")
    val source: String,
    /** JSON list of [me.rerere.rikkihub.data.board.BoardPanel]. */
    @ColumnInfo("panels")
    val panels: String,
    @ColumnInfo("theme", defaultValue = "'{}'")
    val theme: String = "{}",
    @ColumnInfo("state", defaultValue = "'{}'")
    val state: String = "{}",
    /** Notes the writer left for the main model, joined by newlines. */
    @ColumnInfo("note", defaultValue = "''")
    val note: String = "",
)

/** A panel body (or dock view), shared by every revision that did not change it. */
@Entity(
    tableName = "board_blob",
    primaryKeys = ["board_id", "hash"],
    foreignKeys = [
        ForeignKey(
            entity = BoardEntity::class,
            parentColumns = ["id"],
            childColumns = ["board_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class BoardBlobEntity(
    @ColumnInfo("board_id")
    val boardId: String,
    @ColumnInfo("hash")
    val hash: String,
    @ColumnInfo("content")
    val content: String,
)

/**
 * A conversation's board steward: what of the chat and the board it has been fed so far. Steward data
 * dies with its conversation (hard delete only; a soft-deleted chat keeps its steward).
 */
@Entity(
    tableName = "board_steward",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class BoardStewardEntity(
    @PrimaryKey
    @ColumnInfo("conversation_id")
    val conversationId: String,
    /** JSON of the `agy` steward's session (ACP id, prompt hash, server name, host key); empty for API stewards. */
    @ColumnInfo("cli_session", defaultValue = "''")
    val cliSession: String = "",
    /** JSON list of [me.rerere.rikkihub.data.board.StewardFeed.FedMessage]: the whole chat path at the last feed. */
    @ColumnInfo("fed_path", defaultValue = "'[]'")
    val fedPath: String = "[]",
    @ColumnInfo("fed_board_id")
    val fedBoardId: String? = null,
    /** The conversation's revision of [fedBoardId] at the last feed. */
    @ColumnInfo("fed_revision_id")
    val fedRevisionId: String? = null,
    /** JSON [me.rerere.rikkihub.data.board.StewardFeed.Flags] at the last feed. */
    @ColumnInfo("fed_flags", defaultValue = "'{}'")
    val fedFlags: String = "{}",
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    /** A feed is claimed before model execution. Only a complete final reply acknowledges the path. */
    @ColumnInfo("turn_complete", defaultValue = "1")
    val turnComplete: Boolean = true,
)

/** The steward's history, append-only in [seq] order. */
@Entity(
    tableName = "board_steward_message",
    primaryKeys = ["conversation_id", "seq"],
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("status")],
)
data class BoardStewardMessageEntity(
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("seq")
    val seq: Long,
    /** `FEED`, `USER`, `STEWARD` or `CHECKPOINT`. */
    @ColumnInfo("kind")
    val kind: String,
    /** STEWARD rows: `RUNNING`, `DONE`, `PARTIAL`, `FAILED`, `STOPPED` or `INTERRUPTED`. */
    @ColumnInfo("status")
    val status: String? = null,
    /** The turn the row belongs to: the seq of the turn's first user row. */
    @ColumnInfo("turn_seq")
    val turnSeq: Long? = null,
    /** CHECKPOINT rows: the history before this seq is summarized (or cleared). */
    @ColumnInfo("cut_seq")
    val cutSeq: Long? = null,
    /** JSON [me.rerere.ai.ui.UIMessage]; a FEED row is one chunk of a feed. */
    @ColumnInfo("message")
    val message: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
    /** A completed, host-anchored review. Never included in the model's conversation history. */
    @ColumnInfo("report")
    val report: String? = null,
)

/** A request waiting for the steward's next turn; deleted when a turn claims it. */
@Entity(
    tableName = "board_steward_inbox",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversation_id")],
)
data class BoardStewardInboxEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    /** `MAIN_TOOL`, `BUTTON` or `STEWARD_VIEW`. */
    @ColumnInfo("source")
    val source: String,
    @ColumnInfo("text")
    val text: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
    /** The request's original destination. DB56 requests have no recorded target. */
    @ColumnInfo("target")
    val target: String? = null,
    /** File names under this request's private directory. */
    @ColumnInfo("images")
    val images: String? = null,
)

/** A letter from the steward to the main chat, frozen into the next user message that is sent. */
@Entity(
    tableName = "board_steward_mail",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversation_id")],
)
data class BoardStewardMailEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    /** The board the letter is about; it is delivered only while this is still the conversation's board. */
    @ColumnInfo("board_id")
    val boardId: String,
    @ColumnInfo("text")
    val text: String,
    /** Null until delivered; the user message that carried it, or [DISCARDED]. */
    @ColumnInfo("delivered_message_id")
    val deliveredMessageId: String? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("sender", defaultValue = "'TRINE'")
    val sender: String = "TRINE",
    @ColumnInfo("target")
    val target: String? = null,
) {
    fun refersToReport(reportId: String): Boolean = id == reportId || id.startsWith("$reportId:")

    companion object {
        const val DISCARDED = "discarded"
    }
}
