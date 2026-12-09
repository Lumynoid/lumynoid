package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.ChatWorkspacePort

/** No scratch trees: what the data tests need where a plain chat's scratch workspace plays no part. */
internal object NoChatWorkspaces : ChatWorkspacePort {
    override suspend fun delete(conversationId: String) = Unit

    override suspend fun sweep(liveConversationIds: suspend () -> Set<String>) = error("the data layer never sweeps")
}
