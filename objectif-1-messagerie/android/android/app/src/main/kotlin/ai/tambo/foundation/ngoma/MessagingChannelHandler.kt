package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.Conversation
import ai.tambo.foundation.ngoma.models.Message
import ai.tambo.foundation.ngoma.models.Reaction
import ai.tambo.foundation.ngoma.models.User
import ai.tambo.tmodeler.field.operation.eq
import ai.tambo.tmodeler.field.operation.unaryPlus
import ai.tambo.tmodeler.scheduler.TGate
import ai.tambo.tmodeler.scheduler.TmsScope
import ai.tambo.tmodeler.ms.ext.all
import ai.tambo.tmodeler.ms.ext.build
import ai.tambo.tmodeler.ms.ext.delete
import ai.tambo.tmodeler.ms.ext.filter
import ai.tambo.tmodeler.ms.ext.get
import ai.tambo.tmodeler.ms.ext.lazy
import ai.tambo.tmodeler.ms.ext.save
import ai.tambo.tmodeler.ms.ext.update
import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MessagingChannelHandler(
    private val context: Context,
    private val activityProvider: () -> Activity?,
    messenger: BinaryMessenger
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    private val channel = MethodChannel(messenger, "com.ngoma/messaging")
    private val events = EventChannel(messenger, "com.ngoma/messaging/events")
    private val notifChannel = MethodChannel(messenger, "com.ngoma/messagingNotifications")
    private val notifEvents = EventChannel(messenger, "com.ngoma/messagingNotifications/events")

    @Volatile
    private var eventSink: EventChannel.EventSink? = null

    @Volatile
    private var notifSink: EventChannel.EventSink? = null

    private val attachmentIdSeq = AtomicInteger(1000)
    private val draftAttachments = ConcurrentHashMap<Long, DraftAttachment>()
    private val hiddenForUser = ConcurrentHashMap<Long, MutableSet<Long>>()
    private var lastQuery = QueryState()
    private var conversationOffset = 0
    private val messageOffsets = ConcurrentHashMap<Long, Int>()

    private data class QueryState(
        val service: String? = null,
        val kind: String? = null,
        val search: String? = null,
        val archived: Boolean = false,
        val unreadOnly: Boolean = false
    )

    private data class DraftAttachment(
        val id: Long,
        val conversationId: Long,
        val sourceUri: String,
        val type: String,
        val label: String,
        val mimeType: String?,
        val sizeBytes: Long?,
        val durationMs: Int?,
        val waveform: List<Double>
    ) {
        fun toMap(): Map<String, Any?> {
            val isRemote = sourceUri.startsWith("http://") || sourceUri.startsWith("https://")
            val mediaType = if (type == "voice") "audio" else type
            val media = mapOf(
                "type" to mediaType,
                "url" to if (isRemote) sourceUri else null,
                "path" to if (isRemote) null else sourceUri,
                "label" to label
            )
            return mapOf(
                "id" to id.toInt(),
                "type" to type,
                "label" to label,
                "preview" to if (type == "image") media else null,
                "media" to media,
                "mimeType" to mimeType,
                "sizeBytes" to sizeBytes,
                "durationMs" to durationMs,
                "waveform" to waveform,
                "uploadState" to "ready",
                "uploadProgress" to 1.0
            )
        }
    }

    init {
        channel.setMethodCallHandler(this)
        events.setStreamHandler(this)
        notifChannel.setMethodCallHandler(::onNotificationCall)
        notifEvents.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                notifSink = events
            }

            override fun onCancel(arguments: Any?) {
                notifSink = null
            }
        })
        ensureNotificationChannel()
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    fun emitSignal(signal: String) {
        TGate.main {
            eventSink?.success(signal)
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getCapabilities" -> {
                result.success(
                    mapOf(
                        "features" to ALL_FEATURES,
                        "reactions" to REACTION_KEYS,
                        "editWindowSeconds" to 900,
                        "maxAttachmentBytes" to 25 * 1024 * 1024,
                        "maxTextLength" to 4000
                    )
                )
            }
            "loadConversations" -> {
                val q = QueryState(
                    service = call.argument<String>("service"),
                    kind = call.argument<String>("kind"),
                    search = call.argument<String>("search"),
                    archived = call.argument<Boolean>("archived") ?: false,
                    unreadOnly = call.argument<Boolean>("unreadOnly") ?: false
                )
                lastQuery = q
                conversationOffset = 0
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main {
                            result.success(mapOf("items" to emptyList<Any>(), "hasMore" to false))
                        }
                        return@data
                    }
                    val page = queryConversationsPage(me, q, offset = 0)
                    TGate.main { result.success(page) }
                }
            }
            "loadMoreConversations" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main {
                            result.success(mapOf("items" to emptyList<Any>(), "hasMore" to false))
                        }
                        return@data
                    }
                    val page = queryConversationsPage(me, lastQuery, offset = conversationOffset)
                    TGate.main { result.success(page) }
                }
            }
            "loadMessages" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val conv = Conversation.tms.get(convId)
                    if (conv == null) {
                        TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                        return@data
                    }
                    val allMsgs = visibleMessages(conv, me)
                    val start = (allMsgs.size - PAGE_SIZE).coerceAtLeast(0)
                    messageOffsets[convId] = start
                    val items = allMsgs.subList(start, allMsgs.size).map { messageMap(it, me) }
                    TGate.main {
                        result.success(mapOf("items" to items, "hasMore" to (start > 0)))
                    }
                }
            }
            "loadMoreMessages" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val conv = Conversation.tms.get(convId)
                    if (conv == null) {
                        TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                        return@data
                    }
                    val allMsgs = visibleMessages(conv, me)
                    val end = (messageOffsets[convId] ?: allMsgs.size).coerceIn(0, allMsgs.size)
                    val start = (end - PAGE_SIZE).coerceAtLeast(0)
                    messageOffsets[convId] = start
                    val items = allMsgs.subList(start, end).map { messageMap(it, me) }
                    TGate.main {
                        result.success(mapOf("items" to items, "hasMore" to (start > 0)))
                    }
                }
            }
            "prepareAttachment" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val sourceUri = call.argument<String>("sourceUri")?.trim().orEmpty()
                val type = call.argument<String>("type")?.trim().orEmpty()
                val label = call.argument<String>("label")?.trim().orEmpty()
                if (sourceUri.isEmpty() || label.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Pièce jointe invalide.", null)
                    return
                }
                val id = attachmentIdSeq.incrementAndGet().toLong()
                val draft = DraftAttachment(
                    id = id,
                    conversationId = convId,
                    sourceUri = sourceUri,
                    type = type,
                    label = label,
                    mimeType = call.argument<String>("mimeType"),
                    sizeBytes = call.argument<Number>("sizeBytes")?.toLong(),
                    durationMs = call.argument<Number>("durationMs")?.toInt(),
                    waveform = (call.argument<List<*>>("waveform") ?: emptyList<Any>())
                        .mapNotNull { (it as? Number)?.toDouble() }
                )
                draftAttachments[id] = draft
                emitSignal("attachment:$id")
                result.success(draft.toMap())
            }
            "discardAttachment" -> {
                val attachmentId = (call.argument<Number>("attachmentId")?.toLong()) ?: 0L
                draftAttachments.remove(attachmentId)
                emitSignal("attachment:$attachmentId")
                result.success(null)
            }
            "sendMessage" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val text = (call.argument<String>("text") ?: "").trim()
                val clientMessageId = call.argument<Number>("clientMessageId")?.toLong()
                val replyToId = call.argument<Number>("replyToId")?.toLong()
                val attachmentIds = (call.argument<List<*>>("attachmentIds") ?: emptyList<Any>())
                    .mapNotNull { (it as? Number)?.toLong() }

                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val conv = Conversation.tms.get(convId)
                    if (conv == null) {
                        TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                        return@data
                    }
                    if (conv.isBlocked_) {
                        TGate.main { result.error("MESSAGING_BLOCKED", "Conversation bloquée.", null) }
                        return@data
                    }
                    if (!conv.canSend_) {
                        TGate.main { result.error("MESSAGING_SEND_FORBIDDEN", "Envoi non autorisé.", null) }
                        return@data
                    }

                    if (clientMessageId != null && clientMessageId != 0L) {
                        val existing = visibleMessages(conv, me)
                            .firstOrNull { it.clientMessageId_ == clientMessageId }
                        if (existing != null) {
                            val map = messageMap(existing, me)
                            TGate.main { result.success(map) }
                            return@data
                        }
                    }

                    if (text.isEmpty() && attachmentIds.isEmpty()) {
                        TGate.main { result.error("VALIDATION_FAILED", "Message vide.", null) }
                        return@data
                    }

                    val replyTarget = if (replyToId != null && replyToId > 0L) {
                        val target = Message.tms.get(replyToId)
                        if (target == null || !target.conversation.available() || target.conversation_._id_ != convId) {
                            TGate.main { result.error("MESSAGING_MESSAGE_NOT_FOUND", "Message cité introuvable.", null) }
                            return@data
                        }
                        target
                    } else null

                    val firstDraft = attachmentIds.firstNotNullOfOrNull { draftAttachments.remove(it) }
                    val now = NGomaTm.nowLocalDateTime()
                    val msg = Message().apply {
                        content_ = text
                        conversation_ = conv
                        sender_ = me
                        if (replyTarget != null) replyTo_ = replyTarget
                        type_ = "text"
                        if (firstDraft != null) {
                            mediaType_ = firstDraft.type
                            mediaPath_ = firstDraft.sourceUri
                            mediaLabel_ = firstDraft.label
                            if (File(firstDraft.sourceUri).exists()) {
                                NGomaTm.setMessageMediaFile(this, firstDraft.sourceUri)
                            }
                        }
                        clientMessageId_ = clientMessageId ?: 0L
                        delivery_ = "sent"
                        createdAt_ = now
                        updatedAt_ = now
                    }.also { it.save() }

                    conv.updatedAt_ = now
                    conv.draft_ = ""
                    conv.unreadCount_ = 0L
                    conv.isMarkedUnread_ = false
                    conv.update()

                    val payload = messageMap(msg, me)
                    TGate.main {
                        eventSink?.success("messages:$convId")
                        eventSink?.success("conversations")
                        result.success(payload)
                    }
                }
            }
            "editMessage" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val msgId = (call.argument<Number>("messageId")?.toLong()) ?: 0L
                val text = (call.argument<String>("text") ?: "").trim()
                if (text.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Le texte ne peut pas être vide.", null)
                    return
                }
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val msg = Message.tms.get(msgId)
                    if (msg == null || !msg.conversation.available() || msg.conversation_._id_ != convId) {
                        TGate.main { result.error("MESSAGING_MESSAGE_NOT_FOUND", "Message introuvable.", null) }
                        return@data
                    }
                    if (!msg.sender.available() || msg.sender_._id_ != me._id_) {
                        TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut modifier ce message.", null) }
                        return@data
                    }
                    if (msg.isDeleted_) {
                        TGate.main { result.error("FORBIDDEN", "Message déjà supprimé.", null) }
                        return@data
                    }
                    msg.content_ = text
                    msg.isEdited_ = true
                    msg.updatedAt_ = NGomaTm.nowLocalDateTime()
                    msg.update()

                    val payload = messageMap(msg, me)
                    TGate.main {
                        eventSink?.success("messages:$convId")
                        eventSink?.success("conversations")
                        result.success(payload)
                    }
                }
            }
            "deleteMessage" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val msgId = (call.argument<Number>("messageId")?.toLong()) ?: 0L
                val forEveryone = call.argument<Boolean>("forEveryone") ?: false
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val msg = Message.tms.get(msgId)
                    if (msg == null || !msg.conversation.available() || msg.conversation_._id_ != convId) {
                        TGate.main { result.error("MESSAGING_MESSAGE_NOT_FOUND", "Message introuvable.", null) }
                        return@data
                    }
                    if (forEveryone) {
                        if (!msg.sender.available() || msg.sender_._id_ != me._id_) {
                            TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut supprimer ce message pour tous.", null) }
                            return@data
                        }
                        msg.content_ = ""
                        msg.isDeleted_ = true
                        msg.mediaPath_ = ""
                        msg.mediaType_ = ""
                        msg.mediaLabel_ = ""
                        msg.updatedAt_ = NGomaTm.nowLocalDateTime()
                        msg.update()

                        val r = Reaction.tms.lambda
                        Reaction.tms.with(r).lazy().filter(r.message eq msg).build().forEach { it.delete() }
                    } else {
                        hiddenForUser.getOrPut(me._id_) { ConcurrentHashMap.newKeySet() }.add(msgId)
                    }
                    TGate.main {
                        eventSink?.success("messages:$convId")
                        eventSink?.success("conversations")
                        result.success(null)
                    }
                }
            }
            "reactToMessage" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val msgId = (call.argument<Number>("messageId")?.toLong()) ?: 0L
                val key = call.argument<String>("key")?.trim()?.takeIf { it.isNotEmpty() }

                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val msg = Message.tms.get(msgId)
                    if (msg == null || !msg.conversation.available() || msg.conversation_._id_ != convId) {
                        TGate.main { result.error("MESSAGING_MESSAGE_NOT_FOUND", "Message introuvable.", null) }
                        return@data
                    }
                    if (msg.isDeleted_ || msg.type_ == "system") {
                        TGate.main { result.error("FORBIDDEN", "Réaction impossible sur ce message.", null) }
                        return@data
                    }

                    val r = Reaction.tms.lambda
                    val existingByMsg = Reaction.tms.with(r).lazy().filter(r.message eq msg).build()
                    val mine = existingByMsg.filter { it.user.available() && it.user_._id_ == me._id_ }

                    if (key == null) {
                        mine.forEach { it.delete() }
                    } else if (mine.isNotEmpty()) {
                        val first = mine.first()
                        first.emoji_ = key
                        first.update()
                        mine.drop(1).forEach { it.delete() }
                    } else {
                        Reaction().apply {
                            emoji_ = key
                            message_ = msg
                            user_ = me
                            createdAt_ = NGomaTm.nowLocalDateTime()
                        }.save()
                    }

                    val payload = messageMap(msg, me)
                    TGate.main {
                        eventSink?.success("messages:$convId")
                        result.success(payload)
                    }
                }
            }
            "forwardMessage" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val msgId = (call.argument<Number>("messageId")?.toLong()) ?: 0L
                val targets = (call.argument<List<*>>("targetConversationIds") ?: emptyList<Any>())
                    .mapNotNull { (it as? Number)?.toLong() }

                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val src = Message.tms.get(msgId)
                    if (src == null || src.isDeleted_ || targets.isEmpty()) {
                        TGate.main { result.error("VALIDATION_FAILED", "Transfert invalide.", null) }
                        return@data
                    }
                    val now = NGomaTm.nowLocalDateTime()
                    targets.forEach { targetId ->
                        val targetConv = Conversation.tms.get(targetId) ?: return@forEach
                        if (!targetConv.canSend_ || targetConv.isBlocked_) return@forEach
                        Message().apply {
                            content_ = src.content_
                            conversation_ = targetConv
                            sender_ = me
                            type_ = "text"
                            mediaType_ = src.mediaType_
                            mediaPath_ = src.mediaPath_
                            mediaLabel_ = src.mediaLabel_
                            isForwarded_ = true
                            delivery_ = "sent"
                            createdAt_ = now
                            updatedAt_ = now
                        }.save()
                        targetConv.updatedAt_ = now
                        targetConv.update()
                    }
                    TGate.main {
                        targets.forEach { eventSink?.success("messages:$it") }
                        eventSink?.success("conversations")
                        result.success(null)
                    }
                }
            }
            "markConversationRead" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                TGate.data {
                    val conv = Conversation.tms.get(convId)
                    if (conv != null) {
                        conv.unreadCount_ = 0L
                        conv.isMarkedUnread_ = false
                        conv.update()
                    }
                    TGate.main {
                        eventSink?.success("unread")
                        eventSink?.success("conversations")
                        result.success(null)
                    }
                }
            }
            "markConversationUnread" -> updateConversationFlag(call, result) { conv, _ ->
                conv.isMarkedUnread_ = true
                listOf("unread", "conversations")
            }
            "setMuted" -> updateConversationFlag(call, result) { conv, v ->
                conv.isMuted_ = v
                listOf("conversations")
            }
            "setArchived" -> updateConversationFlag(call, result) { conv, v ->
                conv.isArchived_ = v
                listOf("conversations")
            }
            "setPinned" -> updateConversationFlag(call, result) { conv, v ->
                conv.isPinned_ = v
                listOf("conversations")
            }
            "setBlocked" -> updateConversationFlag(call, result) { conv, v ->
                conv.isBlocked_ = v
                conv.canSend_ = !v
                listOf("conversations", "messages:${conv._id_}")
            }
            "saveDraft" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val text = (call.argument<String>("text") ?: "").trim()
                TGate.data {
                    val conv = Conversation.tms.get(convId)
                    if (conv != null && conv.draft_ != text) {
                        conv.draft_ = text
                        conv.update()
                    }
                    TGate.main {
                        eventSink?.success("conversations")
                        result.success(null)
                    }
                }
            }
            "getUnreadCount" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.success(0) }
                        return@data
                    }
                    val total = userConversations(me)
                        .filter { !it.isArchived_ }
                        .sumOf {
                            if (it.unreadCount_ > 0L) it.unreadCount_.toInt()
                            else if (it.isMarkedUnread_) 1
                            else 0
                        }
                    TGate.main { result.success(total) }
                }
            }
            "getUnreadCountsByKind" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val counts = mutableMapOf("direct" to 0, "group" to 0, "channel" to 0)
                    if (me != null) {
                        userConversations(me)
                            .filter { !it.isArchived_ && !it.isMuted_ }
                            .forEach { c ->
                                val add = if (c.unreadCount_ > 0L) c.unreadCount_.toInt()
                                else if (c.isMarkedUnread_) 1 else 0
                                counts[c.kind_] = (counts[c.kind_] ?: 0) + add
                            }
                    }
                    TGate.main { result.success(counts) }
                }
            }
            "searchRecipients" -> {
                val q = (call.argument<String>("query") ?: "").trim().lowercase()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val items = User.tms.all()
                        .filter { me == null || it._id_ != me._id_ }
                        .filter { u ->
                            q.isEmpty() ||
                                u.displayName_.lowercase().contains(q) ||
                                u.username_.lowercase().contains(q) ||
                                u.bio_.lowercase().contains(q) ||
                                u.city_.lowercase().contains(q)
                        }
                        .map { u ->
                            mapOf(
                                "id" to u._id_.toInt(),
                                "displayName" to u.displayName_.ifBlank { u.username_ },
                                "subtitle" to u.bio_.ifBlank { u.city_.ifBlank { "Membre NGoma" } },
                                "avatar" to u.avatarPath_.takeIf { it.isNotBlank() }?.let {
                                    mapOf("type" to "image", "path" to it)
                                }
                            )
                        }
                    TGate.main {
                        result.success(mapOf("items" to items, "hasMore" to false))
                    }
                }
            }
            "openDirectConversation" -> {
                val recipientId = (call.argument<Number>("recipientId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val recipient = User.tms.get(recipientId)
                    if (recipient == null) {
                        TGate.main { result.error("MESSAGING_RECIPIENT_NOT_FOUND", "Destinataire introuvable.", null) }
                        return@data
                    }
                    val existing = userConversations(me).firstOrNull { conv ->
                        conv.kind_ == "direct" &&
                            conv.participants.exists() &&
                            conv.participants_.any { it._id_ == recipient._id_ }
                    }
                    val conv = existing ?: Conversation().apply {
                        title_ = recipient.displayName_.ifBlank { recipient.username_ }
                        subtitle_ = recipient.bio_.ifBlank { "Membre NGoma" }
                        kind_ = "direct"
                        service_ = "account"
                        participants_ = listOf(me, recipient)
                        canSend_ = true
                        updatedAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    val payload = conversationMap(conv, me)
                    TGate.main {
                        if (existing == null) eventSink?.success("conversations")
                        result.success(payload)
                    }
                }
            }
            "openConversation" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val conv = Conversation.tms.get(convId)
                    if (conv == null) {
                        TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                        return@data
                    }
                    val payload = conversationMap(conv, me)
                    TGate.main { result.success(payload) }
                }
            }
            "resolveConversation" -> {
                val reference = (call.argument<String>("reference") ?: "").trim()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val existing = userConversations(me).firstOrNull {
                        it.contextLabel_ == reference || it.title_ == reference
                    }
                    val conv = existing ?: Conversation().apply {
                        val parts = reference.split("-")
                        service_ = parts.firstOrNull()?.takeIf { it in SERVICES } ?: "other"
                        kind_ = "direct"
                        title_ = reference
                        subtitle_ = "Conversation"
                        contextLabel_ = reference
                        participants_ = listOf(me)
                        canSend_ = true
                        updatedAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    val payload = conversationMap(conv, me)
                    TGate.main {
                        if (existing == null) eventSink?.success("conversations")
                        result.success(payload)
                    }
                }
            }
            "searchMessages" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val q = (call.argument<String>("query") ?: "").trim().lowercase()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val conv = Conversation.tms.get(convId)
                    if (conv == null) {
                        TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                        return@data
                    }
                    val items = if (q.isEmpty()) emptyList() else {
                        visibleMessages(conv, me)
                            .filter { !it.isDeleted_ && (it.content_.lowercase().contains(q) || it.mediaLabel_.lowercase().contains(q)) }
                            .reversed()
                            .map { messageMap(it, me) }
                    }
                    TGate.main { result.success(mapOf("items" to items, "hasMore" to false)) }
                }
            }
            "loadPeerStatus" -> {
                result.success(
                    mapOf(
                        "isTyping" to false,
                        "typingLabel" to null,
                        "isOnline" to true,
                        "lastSeenAt" to null
                    )
                )
            }
            "setTyping", "reportConversation" -> result.success(null)
            "getUnreadForSubject" -> result.success(0)
            "loadOutbox", "loadMoreOutbox" -> {
                result.success(mapOf("items" to emptyList<Any>(), "hasMore" to false))
            }
            "loadActiveCall" -> result.success(null)
            "startCall", "acceptCall", "declineCall", "endCall", "setCallMuted",
            "setCallCameraEnabled", "setCallSpeakerEnabled" -> {
                result.error("MESSAGING_CALL_FORBIDDEN", "Appels indisponibles hors ligne.", null)
            }
            else -> result.notImplemented()
        }
    }

    private fun updateConversationFlag(
        call: MethodCall,
        result: MethodChannel.Result,
        mutate: (Conversation, Boolean) -> List<String>
    ) {
        val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
        val value = call.argument<Boolean>("value") ?: false
        TGate.data {
            val me = NGomaTm.currentUserOrNull()
            val conv = Conversation.tms.get(convId)
            if (conv == null) {
                TGate.main { result.error("MESSAGING_CONVERSATION_NOT_FOUND", "Conversation introuvable.", null) }
                return@data
            }
            val signals = mutate(conv, value)
            conv.update()
            val payload = conversationMap(conv, me)
            TGate.main {
                signals.forEach { eventSink?.success(it) }
                result.success(payload)
            }
        }
    }

    context(_: TmsScope)
    private fun userConversations(me: User): List<Conversation> {
        return Conversation.tms.all().filter { conv ->
            val parts = if (conv.participants.exists()) conv.participants_ else emptyList()
            parts.isEmpty() || parts.any { it._id_ == me._id_ }
        }
    }

    context(_: TmsScope)
    private fun queryConversationsPage(me: User, q: QueryState, offset: Int): Map<String, Any?> {
        val term = q.search?.trim()?.lowercase().orEmpty()
        val filtered = userConversations(me)
            .filter { conv ->
                if (conv.isArchived_ != q.archived) return@filter false
                if (q.unreadOnly && conv.unreadCount_ <= 0L && !conv.isMarkedUnread_) return@filter false
                if (!q.service.isNullOrBlank() && conv.service_ != q.service) return@filter false
                if (!q.kind.isNullOrBlank() && conv.kind_ != q.kind) return@filter false
                if (term.isEmpty()) return@filter true
                val title = resolvedTitle(conv, me).lowercase()
                if (title.contains(term) || conv.contextLabel_.lowercase().contains(term)) return@filter true
                visibleMessages(conv, me).any { !it.isDeleted_ && it.content_.lowercase().contains(term) }
            }
            .sortedWith(
                compareByDescending<Conversation> { it.isPinned_ }
                    .thenByDescending { NGomaTm.toEpochMillis(it.updatedAt_) }
                    .thenByDescending { it._id_ }
            )

        val safeOffset = offset.coerceIn(0, filtered.size)
        val end = (safeOffset + PAGE_SIZE).coerceAtMost(filtered.size)
        conversationOffset = end
        val items = filtered.subList(safeOffset, end).map { conversationMap(it, me) }
        return mapOf("items" to items, "hasMore" to (end < filtered.size))
    }

    context(_: TmsScope)
    private fun visibleMessages(conv: Conversation, me: User?): List<Message> {
        val m = Message.tms.lambda
        val hidden = me?.let { hiddenForUser[it._id_] } ?: emptySet()
        return Message.tms.with(m).lazy()
            .filter(m.conversation eq conv)
            .order(+m._id)
            .build()
            .filter { it._id_ !in hidden }
    }

    context(_: TmsScope)
    private fun resolvedTitle(conv: Conversation, me: User?): String {
        if (conv.kind_ == "direct" && conv.participants.exists() && me != null) {
            val peer = conv.participants_.firstOrNull { it._id_ != me._id_ }
            if (peer != null) return peer.displayName_.ifBlank { peer.username_ }
        }
        return conv.title_.ifBlank { "Conversation" }
    }

    context(_: TmsScope)
    private fun conversationMap(conv: Conversation, me: User?): Map<String, Any?> {
        val peer = if (conv.kind_ == "direct" && conv.participants.exists() && me != null) {
            conv.participants_.firstOrNull { it._id_ != me._id_ }
        } else null
        val msgs = visibleMessages(conv, me)
        val last = msgs.lastOrNull()
        val lastMine = last != null && me != null && last.sender.available() && last.sender_._id_ == me._id_
        val lastPreview = when {
            last == null -> null
            last.isDeleted_ -> "Message supprimé"
            last.content_.isNotBlank() -> last.content_
            last.mediaType_.isNotBlank() -> when (last.mediaType_) {
                "image" -> "Photo"
                "video" -> "Vidéo"
                "voice" -> "Message vocal"
                "audio" -> "Audio"
                else -> last.mediaLabel_.ifBlank { "Fichier" }
            }
            else -> ""
        }
        val lastAt = last?.createdAt_ ?: conv.updatedAt_

        return mapOf(
            "id" to conv._id_.toInt(),
            "service" to conv.service_,
            "kind" to conv.kind_,
            "peerId" to peer?._id_?.toInt(),
            "title" to resolvedTitle(conv, me),
            "subtitle" to (peer?.bio_?.ifBlank { "Membre NGoma" } ?: conv.subtitle_),
            "avatar" to peer?.avatarPath_?.takeIf { it.isNotBlank() }?.let {
                mapOf("type" to "image", "path" to it)
            },
            "contextLabel" to conv.contextLabel_.ifBlank { null },
            "lastMessage" to lastPreview,
            "lastMessageAt" to NGomaTm.toIsoUtc(lastAt),
            "lastMessageIsMine" to lastMine,
            "lastMessageDelivery" to if (lastMine) last?.delivery_ else null,
            "unreadCount" to conv.unreadCount_.toInt(),
            "isMarkedUnread" to conv.isMarkedUnread_,
            "isMuted" to conv.isMuted_,
            "isArchived" to conv.isArchived_,
            "isPinned" to conv.isPinned_,
            "isBlocked" to conv.isBlocked_,
            "draft" to conv.draft_.ifBlank { null },
            "canSend" to (conv.canSend_ && !conv.isBlocked_),
            "callMethods" to emptyList<String>(),
            "features" to if (conv.isBlocked_) BLOCKED_FEATURES else ALL_FEATURES
        )
    }

    context(_: TmsScope)
    private fun messageMap(msg: Message, me: User?): Map<String, Any?> {
        val isMine = me != null && msg.sender.available() && msg.sender_._id_ == me._id_
        val senderLabel = when {
            isMine -> "Moi"
            msg.sender.available() -> msg.sender_.displayName_.ifBlank { msg.sender_.username_ }
            else -> "Utilisateur"
        }

        val r = Reaction.tms.lambda
        val reactionRows = Reaction.tms.with(r).lazy().filter(r.message eq msg).build()
        val counts = linkedMapOf<String, Int>()
        val mineSet = hashSetOf<String>()
        reactionRows.forEach { row ->
            val key = row.emoji_
            if (key.isNotBlank()) {
                counts[key] = (counts[key] ?: 0) + 1
                if (me != null && row.user.available() && row.user_._id_ == me._id_) {
                    mineSet.add(key)
                }
            }
        }
        val reactions = counts.entries.map { (key, count) ->
            mapOf("key" to key, "count" to count, "isMine" to (key in mineSet))
        }

        val quoted = if (msg.replyTo.available()) msg.replyTo_ else null
        val quoteMap = quoted?.let { q ->
            val qMine = me != null && q.sender.available() && q.sender_._id_ == me._id_
            val qSender = if (qMine) "Vous" else if (q.sender.available()) q.sender_.displayName_ else "Utilisateur"
            val qPreview = when {
                q.isDeleted_ -> "Message supprimé"
                q.content_.isNotBlank() -> q.content_
                q.mediaLabel_.isNotBlank() -> q.mediaLabel_
                else -> "Média"
            }
            mapOf(
                "id" to q._id_.toInt(),
                "senderLabel" to qSender,
                "preview" to qPreview,
                "type" to q.mediaType_.ifBlank { null }
            )
        }

        val attachments = if (msg.mediaPath_.isNotBlank() && !msg.isDeleted_) {
            val isRemote = msg.mediaPath_.startsWith("http://") || msg.mediaPath_.startsWith("https://")
            val mediaType = if (msg.mediaType_ == "voice") "audio" else msg.mediaType_.ifBlank { "file" }
            val media = mapOf(
                "type" to mediaType,
                "url" to if (isRemote) msg.mediaPath_ else null,
                "path" to if (isRemote) null else msg.mediaPath_,
                "label" to msg.mediaLabel_.ifBlank { "Fichier" }
            )
            listOf(
                mapOf(
                    "id" to msg._id_.toInt(),
                    "type" to msg.mediaType_.ifBlank { "file" },
                    "label" to msg.mediaLabel_.ifBlank { "Fichier" },
                    "preview" to if (mediaType == "image") media else null,
                    "media" to media,
                    "uploadState" to "ready",
                    "uploadProgress" to 1.0
                )
            )
        } else emptyList()

        return mapOf(
            "id" to msg._id_.toInt(),
            "clientMessageId" to msg.clientMessageId_.takeIf { it != 0L }?.toInt(),
            "conversationId" to if (msg.conversation.available()) msg.conversation_._id_.toInt() else 0,
            "content" to msg.content_,
            "type" to msg.type_,
            "senderLabel" to senderLabel,
            "isMine" to isMine,
            "createdAt" to NGomaTm.toIsoUtc(msg.createdAt_),
            "editedAt" to if (msg.isEdited_) NGomaTm.toIsoUtc(msg.updatedAt_) else null,
            "isDeleted" to msg.isDeleted_,
            "isForwarded" to msg.isForwarded_,
            "delivery" to msg.delivery_,
            "replyToId" to quoted?._id_?.toInt(),
            "replyTo" to quoteMap,
            "reactions" to reactions,
            "canEdit" to (isMine && !msg.isDeleted_ && msg.content_.isNotBlank()),
            "canDeleteForEveryone" to (isMine && !msg.isDeleted_),
            "attachments" to attachments
        )
    }

    private fun onNotificationCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "allowed" -> {
                val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                } else true
                result.success(granted)
            }
            "requestPermission" -> {
                val activity = activityProvider()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activity != null) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4001)
                    }
                    result.success(granted)
                } else {
                    result.success(true)
                }
            }
            "show" -> {
                val convId = (call.argument<Number>("conversationId")?.toInt()) ?: 0
                val title = call.argument<String>("title") ?: "NGoma"
                val lines = call.argument<List<*>>("messages").orEmpty()
                val lastText = (lines.lastOrNull() as? Map<*, *>)?.get("text") as? String ?: ""
                runCatching {
                    val intent = Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("conversationId", convId)
                    }
                    val pi = PendingIntent.getActivity(
                        context,
                        convId,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val notification = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_stat_message)
                        .setContentTitle(title)
                        .setContentText(lastText)
                        .setContentIntent(pi)
                        .setAutoCancel(true)
                        .build()
                    NotificationManagerCompat.from(context).notify(convId, notification)
                    result.success(true)
                }.onFailure {
                    result.success(false)
                }
            }
            "cancel" -> {
                val convId = (call.argument<Number>("conversationId")?.toInt()) ?: 0
                runCatching { NotificationManagerCompat.from(context).cancel(convId) }
                result.success(null)
            }
            "drainActions" -> result.success(emptyList<Map<String, Any?>>())
            "launchConversation" -> {
                val convId = activityProvider()?.intent?.getIntExtra("conversationId", -1)?.takeIf { it > 0 }
                result.success(convId)
            }
            else -> result.notImplemented()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "Messages NGoma",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            mgr.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val PAGE_SIZE = 20
        private const val NOTIF_CHANNEL_ID = "ngoma_messages"
        private val SERVICES = setOf("shop", "love", "stay", "go", "events", "support", "account", "other")
        private val REACTION_KEYS = listOf("like", "heart", "laugh", "wow", "sad", "fire")
        private val ALL_FEATURES = listOf(
            "newConversation", "reply", "react", "edit", "deleteForMe",
            "deleteForEveryone", "forward", "pin", "markUnread", "mute",
            "archive", "block", "report", "search", "drafts",
            "attachments", "voiceNote", "copy", "readReceipts"
        )
        private val BLOCKED_FEATURES = listOf(
            "copy", "deleteForMe", "archive", "block", "report", "search"
        )
    }
}
