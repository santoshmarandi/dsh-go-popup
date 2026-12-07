package io.github.ccch1mneyyy.dsh_app.popup

/** Snapshot pushed from Flutter's active session (DeepSeek or Antigravity) to the native pop-up chat. */
internal data class PopupChatSnapshot(
    val sessionId: String?,
    val title: String,
    val modelLabel: String,
    val running: Boolean,
    val stopping: Boolean,
    val statusLine: String,
    val error: String?,
    val hasBackgroundTask: Boolean,
    val previewTitle: String?,
    val previewBytes: ByteArray?,
    val messages: List<PopupMessage>,
    val approval: PopupApproval?,
    val question: PopupQuestion?,
    val appForeground: Boolean,
    val connected: Boolean,
) {
    data class PopupMessage(
        val key: String,
        val isUser: Boolean,
        val text: String,
        val streaming: Boolean,
    )

    data class PopupApproval(
        val eventId: String,
        val title: String,
        val detail: String,
    )

    data class PopupQuestion(
        val eventId: String,
        val prompt: String,
        val choices: List<String>,
    )

    companion object {
        fun empty(appForeground: Boolean = true) = PopupChatSnapshot(
            sessionId = null,
            title = "DSH Chat",
            modelLabel = "",
            running = false,
            stopping = false,
            statusLine = "",
            error = null,
            hasBackgroundTask = false,
            previewTitle = null,
            previewBytes = null,
            messages = emptyList(),
            approval = null,
            question = null,
            appForeground = appForeground,
            connected = false,
        )

        fun fromMap(raw: Map<*, *>): PopupChatSnapshot {
            val msgs = (raw["messages"] as? List<*>).orEmpty().mapNotNull { item ->
                val m = item as? Map<*, *> ?: return@mapNotNull null
                val text = (m["text"] as? String)?.trim().orEmpty()
                if (text.isEmpty()) return@mapNotNull null
                PopupMessage(
                    key = (m["key"] as? String) ?: text.hashCode().toString(),
                    isUser = m["user"] == true,
                    text = text,
                    streaming = m["streaming"] == true,
                )
            }
            val approval = (raw["approval"] as? Map<*, *>)?.let { m ->
                val id = m["eventId"] as? String ?: return@let null
                PopupApproval(
                    eventId = id,
                    title = (m["title"] as? String)?.ifBlank { "Approval needed" } ?: "Approval needed",
                    detail = (m["detail"] as? String).orEmpty(),
                )
            }
            val question = (raw["question"] as? Map<*, *>)?.let { m ->
                val id = m["eventId"] as? String ?: return@let null
                val choices = (m["choices"] as? List<*>).orEmpty().mapNotNull { it as? String }
                PopupQuestion(
                    eventId = id,
                    prompt = (m["prompt"] as? String).orEmpty(),
                    choices = choices,
                )
            }
            return PopupChatSnapshot(
                sessionId = raw["sessionId"] as? String,
                title = (raw["title"] as? String)?.ifBlank { "DSH Chat" } ?: "DSH Chat",
                modelLabel = (raw["modelLabel"] as? String).orEmpty(),
                running = raw["running"] == true,
                stopping = raw["stopping"] == true,
                statusLine = (raw["statusLine"] as? String).orEmpty(),
                error = (raw["error"] as? String)?.takeIf { it.isNotBlank() },
                hasBackgroundTask = raw["hasBackgroundTask"] == true,
                previewTitle = (raw["previewTitle"] as? String)?.takeIf { it.isNotBlank() },
                previewBytes = raw["previewBytes"] as? ByteArray,
                messages = msgs,
                approval = approval,
                question = question,
                appForeground = raw["appForeground"] == true,
                connected = raw["connected"] == true,
            )
        }
    }
}
