package com.xiao.feng.features.items.chat

import android.content.Context
import android.content.Intent

/**
 * Folder id and Intent extras helpers shared by container launch and startActivity interception
 * for [ConversationAggregation].
 */
object ConversationAggregationIntent {

    const val CONTAINER_UI_NAME = "com.tencent.mm.ui.conversation.ConvBoxServiceConversationUI"

    private object WeChatIntentExtra {
        const val CONTACT_USER = "Contact_User"
        const val CONTACT_CHAT_ROOM_ID = "Contact_ChatRoomId"
        const val ROOM_NAME = "room_name"
        const val CHAT_USER = "Chat_User"

        val ALL = listOf(
            CONTACT_USER,
            CONTACT_CHAT_ROOM_ID,
            ROOM_NAME,
            CHAT_USER
        )
    }

    fun isFolderId(value: String): Boolean = value.startsWith(ConversationAggregation.FOLDER_PREFIX)

    fun newFolderId(): String = "${ConversationAggregation.FOLDER_PREFIX}${System.currentTimeMillis()}"

    fun readFolderIdFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        return WeChatIntentExtra.ALL
            .asSequence()
            .mapNotNull { intent.getStringExtra(it) }
            .firstOrNull(::isFolderId)
    }

    fun isContainerIntent(intent: Intent): Boolean = intent.component?.className == CONTAINER_UI_NAME

    fun applyFolderContainerIntent(intent: Intent, folderId: String) {
        intent.putExtra(WeChatIntentExtra.CONTACT_USER, folderId)
        intent.putExtra(WeChatIntentExtra.CONTACT_CHAT_ROOM_ID, folderId)
        intent.putExtra(WeChatIntentExtra.ROOM_NAME, folderId)
    }

    fun createContainerIntent(context: Context, folderId: String): Intent =
        Intent().apply {
            setClassName(context, CONTAINER_UI_NAME)
            applyFolderContainerIntent(this, folderId)
        }
}
