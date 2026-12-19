package me.rerere.rikkihub.data.creator.storage

import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.db.fts.createMessageFtsTables

/** Room 开库回调里只能使用正在打开的连接，不能通过 DAO 再次开库。 */
internal fun SupportSQLiteDatabase.removeLegacyCreatorData() {
    val owner = CreatorAssistantDefinition.ID.toString()
    val tables = listOf("ConversationEntity", "conversation_folder", "memory_file", "board_assistant_binding")
    val probe = tables.joinToString(" UNION ALL ") { "SELECT 1 FROM $it WHERE assistant_id = ?" }
    if (!query("$probe LIMIT 1", Array(tables.size) { owner }).use { it.moveToFirst() }) return

    val chats = "SELECT id FROM ConversationEntity WHERE assistant_id = ?"
    val owned = "conversation_id IN ($chats)"
    val args = arrayOf(owner)
    beginTransaction()
    try {
        if (query("$chats LIMIT 1", args).use { it.moveToFirst() }) {
            // 老备份的暂存库打开时未初始化全文索引。
            createMessageFtsTables(this)
            execSQL("DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid WHERE $owned)", args)
            execSQL("DELETE FROM message_fts_rowid WHERE $owned", args)
            execSQL("DELETE FROM favorites WHERE type = 'node' AND substr(ref_key, 6, 36) IN ($chats)", args)

            // 与 WorkArchive.forget 保持一致，保留独立成果以及其他记录共用的内容块。
            execSQL("DELETE FROM work_task WHERE $owned", args)
            execSQL("DELETE FROM work_reference WHERE $owned", args)
            execSQL("UPDATE work_version SET conversation_id = '' WHERE kind = 'DOCUMENT' AND $owned", args)
            execSQL(
                "DELETE FROM work_block WHERE sha256 IN (SELECT sha256 FROM work_version WHERE $owned) " +
                    "AND NOT EXISTS (SELECT 1 FROM work_version v WHERE v.sha256 = work_block.sha256 " +
                    "AND v.conversation_id NOT IN ($chats))",
                arrayOf(owner, owner),
            )
            execSQL("DELETE FROM work_version WHERE $owned", args)
        }
        for (table in tables) execSQL("DELETE FROM $table WHERE assistant_id = ?", args)
        setTransactionSuccessful()
    } finally {
        endTransaction()
    }
}
