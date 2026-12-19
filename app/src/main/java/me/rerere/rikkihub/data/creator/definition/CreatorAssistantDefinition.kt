package me.rerere.rikkihub.data.creator.definition

import kotlin.uuid.Uuid

object CreatorAssistantDefinition {
    /** 旧版固定助手的保留标识。改过名的仍属于旧助手，用户自己创建的同名助手不受影响。 */
    val ID: Uuid = Uuid.parse("c0ae7a11-7a3d-4b2e-9f1a-2c4e5d6b7a90")

    const val DEFINITION_VERSION: Int = 4

    fun isCreator(assistantId: Uuid?): Boolean = assistantId == ID

    /** 配置工具的固定名称，其余带 creator_ 前缀的名称仍可由用户自由使用。 */
    object ToolIds {
        const val LIST_OBJECTS = "creator_list_objects"
        const val READ_OBJECT = "creator_read_object"
        const val DESCRIBE = "creator_describe"
        const val PREVIEW_CHANGE = "creator_preview_change"
        const val GET_CHANGE_STATUS = "creator_get_change_status"
        const val PROPOSE_UNDO = "creator_propose_undo"
        const val CLI_CONTEXT = "creator_cli_context"
        const val TEST_PROVIDER = "creator_test_provider"

        val ALL: List<String> = listOf(
            LIST_OBJECTS,
            READ_OBJECT,
            DESCRIBE,
            PREVIEW_CHANGE,
            GET_CHANGE_STATUS,
            PROPOSE_UNDO,
            TEST_PROVIDER,
            CLI_CONTEXT,
        )
    }
}

object CreatorToolNamespace {
    fun isCreatorWireName(name: String): Boolean = name in CreatorAssistantDefinition.ToolIds.ALL
}
