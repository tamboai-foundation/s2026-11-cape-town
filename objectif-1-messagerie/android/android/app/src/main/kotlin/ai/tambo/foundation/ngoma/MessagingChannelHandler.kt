package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.Conversation
import ai.tambo.foundation.ngoma.models.ConversationMember
import ai.tambo.foundation.ngoma.models.Message
import ai.tambo.foundation.ngoma.models.Reaction
import ai.tambo.foundation.ngoma.models.User
import ai.tambo.tmodeler.field.operation.eq
import ai.tambo.tmodeler.field.operation.gt
import ai.tambo.tmodeler.field.operation.into
import ai.tambo.tmodeler.field.operation.like
import ai.tambo.tmodeler.field.operation.unaryMinus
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
import kotlinx.datetime.LocalDateTime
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
                    val allMsgs = visibleMessages(conv, me, memberOf(me, conv))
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
                    val allMsgs = visibleMessages(conv, me, memberOf(me, conv))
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
                val directMediaPath = (call.argument<String>("mediaPath") ?: "").trim()
                val directMediaType = (call.argument<String>("mediaType") ?: "file").trim()
                val directMediaLabel = (call.argument<String>("mediaLabel") ?: "").trim()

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
                    val myMember = ensureMember(me, conv)
                    if (myMember.isBlocked_) {
                        TGate.main { result.error("MESSAGING_BLOCKED", "Conversation bloquée.", null) }
                        return@data
                    }
                    if (!conv.canSend_) {
                        TGate.main { result.error("MESSAGING_SEND_FORBIDDEN", "Envoi non autorisé.", null) }
                        return@data
                    }

                    if (clientMessageId != null && clientMessageId != 0L) {
                        val existing = visibleMessages(conv, me, myMember)
                            .firstOrNull { it.clientMessageId_ == clientMessageId }
                        if (existing != null) {
                            val map = messageMap(existing, me)
                            TGate.main { result.success(map) }
                            return@data
                        }
                    }

                    if (text.isEmpty() && attachmentIds.isEmpty() && directMediaPath.isEmpty()) {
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
                    val rawMediaPath = firstDraft?.sourceUri ?: directMediaPath
                    val persistedMediaPath = if (rawMediaPath.isNotEmpty()) {
                        NGomaTm.persistLocalMedia(rawMediaPath, "messages")
                    } else ""
                    val now = NGomaTm.nowLocalDateTime()
                    val msg = Message().apply {
                        content_ = text
                        conversation_ = conv
                        sender_ = me
                        if (replyTarget != null) replyTo_ = replyTarget
                        type_ = "text"
                        if (firstDraft != null) {
                            mediaType_ = firstDraft.type
                            mediaPath_ = persistedMediaPath
                            mediaLabel_ = firstDraft.label
                            if (File(persistedMediaPath).exists()) {
                                NGomaTm.setMessageMediaFile(this, persistedMediaPath)
                            }
                        } else if (persistedMediaPath.isNotEmpty()) {
                            mediaType_ = directMediaType.ifEmpty { "file" }
                            mediaPath_ = persistedMediaPath
                            mediaLabel_ = directMediaLabel.ifEmpty { File(persistedMediaPath).name }
                            if (File(persistedMediaPath).exists()) {
                                NGomaTm.setMessageMediaFile(this, persistedMediaPath)
                            }
                        }
                        clientMessageId_ = clientMessageId ?: 0L
                        delivery_ = "sent"
                        createdAt_ = now
                        updatedAt_ = now
                    }.also { it.save() }

                    if (conv.participants.exists() && conv.participants_.none { it._id_ == me._id_ }) {
                        conv.participants_ = conv.participants_ + me
                    }
                    conv.draft_ = ""
                    applyMessageActivity(me, conv, now)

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
                        if (!targetConv.canSend_) return@forEach
                        val targetMember = ensureMember(me, targetConv)
                        if (targetMember.isBlocked_) return@forEach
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
                        applyMessageActivity(me, targetConv, now)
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
                    val me = NGomaTm.currentUserOrNull()
                    val conv = Conversation.tms.get(convId)
                    val member = if (me != null && conv != null) memberOf(me, conv) else null
                    if (member != null) {
                        member.unreadCount_ = 0L
                        member.isMarkedUnread_ = false
                        member.update()
                    }
                    TGate.main {
                        eventSink?.success("unread")
                        eventSink?.success("conversations")
                        result.success(null)
                    }
                }
            }
            "markConversationUnread" -> updateMemberFlag(call, result) { member, _ ->
                member.isMarkedUnread_ = true
                listOf("unread", "conversations")
            }
            "setMuted" -> updateMemberFlag(call, result) { member, v ->
                member.isMuted_ = v
                listOf("conversations")
            }
            "setArchived" -> updateMemberFlag(call, result) { member, v ->
                member.isArchived_ = v
                listOf("conversations")
            }
            "setPinned" -> updateMemberFlag(call, result) { member, v ->
                member.isPinned_ = v
                listOf("conversations")
            }
            "setBlocked" -> updateMemberFlag(call, result) { member, v ->
                member.isBlocked_ = v
                listOf("conversations", "messages:${member.conversation_._id_}")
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
            "deleteConversation" -> {
                val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
                val forEveryone = call.argument<Boolean>("forEveryone") ?: false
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
                    val member = memberOf(me, conv)
                    if (member == null) {
                        TGate.main { result.error("FORBIDDEN", "Conversation non accessible.", null) }
                        return@data
                    }
                    if (forEveryone) {
                        val allowed = conv.kind_ == "direct" || member.role_ == "owner"
                        if (!allowed) {
                            TGate.main { result.error("FORBIDDEN", "Suppression réservée au propriétaire.", null) }
                            return@data
                        }
                        deleteConversationCascade(conv)
                    } else {
                        member.isDeleted_ = true
                        member.deletedAtMs_ = NGomaTm.toEpochMillis(NGomaTm.nowLocalDateTime())
                        member.unreadCount_ = 0L
                        member.isPinned_ = false
                        member.isArchived_ = false
                        member.isMarkedUnread_ = false
                        member.update()
                        if (membersOf(conv).all { it.isDeleted_ }) {
                            deleteConversationCascade(conv)
                        }
                    }
                    TGate.main {
                        eventSink?.success("conversations")
                        eventSink?.success("unread")
                        eventSink?.success("messages:$convId")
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
                    val total = membersOf(me, archived = false).sumOf {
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
                        membersOf(me, archived = false)
                            .filter { !it.isMuted_ }
                            .forEach { member ->
                                val add = if (member.unreadCount_ > 0L) member.unreadCount_.toInt()
                                else if (member.isMarkedUnread_) 1 else 0
                                counts[member.convKind_] = (counts[member.convKind_] ?: 0) + add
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

                    val cm = ConversationMember.tms.lambda
                    val existingMember = ConversationMember.tms.with(cm).lazy()
                        .filter((cm.user eq me) and (cm.convKind eq "direct"))
                        .build()
                        .firstOrNull { row ->
                            row.conversation.available() &&
                                row.conversation_.participants.exists() &&
                                row.conversation_.participants_.any { it._id_ == recipient._id_ }
                        }
                    val existingConv = existingMember?.let { row ->
                        if (row.conversation.available()) row.conversation_ else null
                    }
                    val now = NGomaTm.nowLocalDateTime()
                    val nowMs = NGomaTm.toEpochMillis(now)

                    val conv = existingConv ?: Conversation().apply {
                        title_ = recipient.displayName_.ifBlank { recipient.username_ }
                        subtitle_ = recipient.bio_.ifBlank { "Membre NGoma" }
                        kind_ = "direct"
                        service_ = "account"
                        participants_ = listOf(me, recipient)
                        canSend_ = true
                        updatedAt_ = now
                    }.also { it.save() }

                    val myMember = existingMember ?: ensureMember(me, conv)
                    myMember.convKind_ = conv.kind_
                    myMember.convService_ = conv.service_
                    val mineReactivated = myMember.isDeleted_ || myMember.isArchived_ ||
                        myMember.lastActivityAtMs_ == 0L
                    if (mineReactivated) {
                        myMember.isDeleted_ = false
                        myMember.isArchived_ = false
                        myMember.lastActivityAtMs_ = nowMs
                    }
                    myMember.update()

                    val recipientMember = memberOf(recipient, conv) ?: ensureMember(recipient, conv)
                    val recipientReactivated = recipientMember.isDeleted_ ||
                        recipientMember.isArchived_ || recipientMember.lastActivityAtMs_ == 0L
                    if (recipientReactivated) {
                        recipientMember.isDeleted_ = false
                        recipientMember.isArchived_ = false
                        recipientMember.lastActivityAtMs_ = nowMs
                        recipientMember.update()
                    }

                    val payload = conversationMap(conv, me, myMember)
                    TGate.main {
                        if (existingConv == null || mineReactivated || recipientReactivated) {
                            eventSink?.success("conversations")
                        }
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
                    val member = if (me != null) memberOf(me, conv) else null
                    val payload = conversationMap(conv, me, member)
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
                    val cm = ConversationMember.tms.lambda
                    val existingMember = ConversationMember.tms.with(cm).lazy()
                        .filter(cm.user eq me)
                        .build()
                        .firstOrNull { row ->
                            row.conversation.available() &&
                                (row.conversation_.contextLabel_ == reference ||
                                    row.conversation_.title_ == reference)
                        }
                    val existingConv = existingMember?.let { row ->
                        if (row.conversation.available()) row.conversation_ else null
                    }
                    val now = NGomaTm.nowLocalDateTime()
                    val conv = existingConv ?: Conversation().apply {
                        val parts = reference.split("-")
                        service_ = parts.firstOrNull()?.takeIf { it in SERVICES } ?: "other"
                        kind_ = "direct"
                        title_ = reference
                        subtitle_ = "Conversation"
                        contextLabel_ = reference
                        participants_ = listOf(me)
                        canSend_ = true
                        updatedAt_ = now
                    }.also { it.save() }

                    val member = existingMember ?: ensureMember(me, conv)
                    val reactivated = existingMember != null && (
                        member.isDeleted_ || member.isArchived_ || member.lastActivityAtMs_ == 0L
                        )
                    if (reactivated) {
                        member.isDeleted_ = false
                        member.isArchived_ = false
                        member.lastActivityAtMs_ = NGomaTm.toEpochMillis(now)
                        member.update()
                    }

                    val payload = conversationMap(conv, me, member)
                    TGate.main {
                        if (existingConv == null || reactivated) eventSink?.success("conversations")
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
                        visibleMessages(conv, me, memberOf(me, conv))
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

    private fun updateMemberFlag(
        call: MethodCall,
        result: MethodChannel.Result,
        mutate: (ConversationMember, Boolean) -> List<String>
    ) {
        val convId = (call.argument<Number>("conversationId")?.toLong()) ?: 0L
        val value = call.argument<Boolean>("value") ?: false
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
            val member = memberOf(me, conv)
            if (member == null) {
                TGate.main { result.error("FORBIDDEN", "Conversation non accessible.", null) }
                return@data
            }
            val signals = mutate(member, value)
            member.update()
            val payload = conversationMap(conv, me, member)
            TGate.main {
                signals.forEach { eventSink?.success(it) }
                result.success(payload)
            }
        }
    }

    context(_: TmsScope)
    private fun memberOf(user: User?, conv: Conversation): ConversationMember? {
        if (user == null) return null
        val cm = ConversationMember.tms.lambda
        return ConversationMember.tms.with(cm).lazy()
            .filter((cm.user eq user) and (cm.conversation eq conv))
            .build()
            .firstOrNull()
    }

    context(_: TmsScope)
    private fun membersOf(conv: Conversation): List<ConversationMember> {
        val cm = ConversationMember.tms.lambda
        return ConversationMember.tms.with(cm).lazy()
            .filter(cm.conversation eq conv)
            .build()
    }

    context(_: TmsScope)
    private fun membersOf(user: User, archived: Boolean? = null): List<ConversationMember> {
        val cm = ConversationMember.tms.lambda
        val base = (cm.user eq user) and (cm.isDeleted eq false)
        val condition = if (archived == null) base else base and (cm.isArchived eq archived)
        return ConversationMember.tms.with(cm).lazy()
            .filter(condition)
            .build()
    }

    context(_: TmsScope)
    private fun ensureMember(user: User, conv: Conversation, role: String = "member"): ConversationMember {
        memberOf(user, conv)?.let { return it }
        val now = NGomaTm.nowLocalDateTime()
        return ConversationMember().apply {
            conversation_ = conv
            user_ = user
            role_ = role
            convKind_ = conv.kind_
            convService_ = conv.service_
            joinedAt_ = now
            lastActivityAtMs_ = NGomaTm.toEpochMillis(conv.updatedAt_)
        }.also { it.save() }
    }

    context(_: TmsScope)
    private fun applyMessageActivity(me: User, conv: Conversation, now: LocalDateTime) {
        val nowMs = NGomaTm.toEpochMillis(now)
        conv.updatedAt_ = now
        conv.update()
        val rows = membersOf(conv)
        if (rows.isEmpty()) {
            ensureMember(me, conv)
            return
        }
        rows.forEach { member ->
            val isSender = member.user.available() && member.user_._id_ == me._id_
            if (isSender) {
                member.unreadCount_ = 0L
                member.isMarkedUnread_ = false
                member.isDeleted_ = false
            } else {
                member.unreadCount_ = member.unreadCount_ + 1
                member.isMarkedUnread_ = false
                member.isDeleted_ = false
                member.isArchived_ = false
            }
            member.lastActivityAtMs_ = nowMs
            member.update()
        }
    }

    context(_: TmsScope)
    private fun deleteConversationCascade(conv: Conversation) {
        val convId = conv._id_
        val m = Message.tms.lambda
        val messages = Message.tms.with(m).lazy()
            .filter(m.conversation eq conv)
            .build()
        val messageIds = messages.map { it._id_ }.toSet()
        messages.forEach { msg ->
            val r = Reaction.tms.lambda
            Reaction.tms.with(r).lazy().filter(r.message eq msg).build().forEach { it.delete() }
            msg.delete()
        }
        membersOf(conv).forEach { it.delete() }
        messageOffsets.remove(convId)
        messageIds.forEach { id -> hiddenForUser.values.forEach { it.remove(id) } }
        draftAttachments.entries.removeIf { it.value.conversationId == convId }
        conv.delete()
    }

    context(_: TmsScope)
    private fun searchConversationIds(me: User, term: String): Set<Long> {
        val ids = linkedSetOf<Long>()
        if (term.isEmpty()) return ids
        val pattern = "%$term%"

        val c = Conversation.tms.lambda
        Conversation.tms.with(c).lazy()
            .filter((c.title like pattern) or (c.contextLabel like pattern))
            .build()
            .forEach { ids.add(it._id_) }

        val m = Message.tms.lambda
        val hidden = hiddenForUser[me._id_] ?: emptySet()
        Message.tms.with(m).lazy()
            .filter((m.content like pattern) or (m.mediaLabel like pattern))
            .build()
            .forEach { msg ->
                if (msg._id_ !in hidden && msg.conversation.available()) {
                    ids.add(msg.conversation_._id_)
                }
            }

        val u = User.tms.lambda
        val matchedUserIds = User.tms.with(u).lazy()
            .filter((u.displayName like pattern) or (u.username like pattern))
            .build()
            .map { it._id_ }
            .toSet()

        val cm = ConversationMember.tms.lambda
        ConversationMember.tms.with(cm).lazy()
            .filter((cm.user eq me) and (cm.convKind eq "direct") and (cm.isDeleted eq false))
            .build()
            .forEach { row ->
                if (row.conversation.available()) {
                    val conv = row.conversation_
                    if (conv.participants.exists() &&
                        conv.participants_.any { it._id_ in matchedUserIds }
                    ) {
                        ids.add(conv._id_)
                    }
                }
            }
        return ids
    }

    context(_: TmsScope)
    private fun queryConversationsPage(me: User, q: QueryState, offset: Int): Map<String, Any?> {
        val term = q.search?.trim()?.lowercase().orEmpty()
        val matching = if (term.isEmpty()) null else searchConversationIds(me, term)
        if (matching != null && matching.isEmpty()) {
            conversationOffset = offset
            return mapOf("items" to emptyList<Any>(), "hasMore" to false)
        }

        val cm = ConversationMember.tms.lambda
        var condition = (cm.user eq me) and (cm.isDeleted eq false) and (cm.isArchived eq q.archived)
        if (!q.service.isNullOrBlank()) condition = condition and (cm.convService eq q.service)
        if (!q.kind.isNullOrBlank()) condition = condition and (cm.convKind eq q.kind)
        if (q.unreadOnly) {
            condition = condition and ((cm.unreadCount gt 0L) or (cm.isMarkedUnread eq true))
        }
        if (matching != null) {
            val conversations = matching.mapNotNull { Conversation.tms.get(it) }
            if (conversations.isEmpty()) {
                conversationOffset = offset
                return mapOf("items" to emptyList<Any>(), "hasMore" to false)
            }
            condition = condition and (cm.conversation into conversations)
        }

        val pinned = ConversationMember.tms.with(cm).lazy()
            .filter(condition and (cm.isPinned eq true))
            .order(-cm.lastActivityAtMs)
            .build()
        val pinnedCount = pinned.size
        val pinnedSlice: List<ConversationMember> = if (offset < pinnedCount) {
            pinned.subList(offset, minOf(offset + PAGE_SIZE, pinnedCount))
        } else {
            emptyList()
        }

        val needed = PAGE_SIZE - pinnedSlice.size
        var normalHasMore = false
        val normalSlice: List<ConversationMember> = if (needed > 0) {
            val normalOffset = if (offset < pinnedCount) 0 else offset - pinnedCount
            val rows = ConversationMember.tms.with(cm).lazy()
                .filter(condition and (cm.isPinned eq false))
                .order(-cm.lastActivityAtMs)
                .sub(needed + 1, normalOffset)
                .build()
            normalHasMore = rows.size > needed
            rows.take(needed)
        } else if (offset + pinnedSlice.size < pinnedCount) {
            emptyList()
        } else {
            val rows = ConversationMember.tms.with(cm).lazy()
                .filter(condition and (cm.isPinned eq false))
                .order(-cm.lastActivityAtMs)
                .sub(1, 0)
                .build()
            normalHasMore = rows.isNotEmpty()
            emptyList()
        }

        val page = pinnedSlice + normalSlice
        val hasMore = (offset + pinnedSlice.size) < pinnedCount || normalHasMore
        val items = page.mapNotNull { row ->
            if (!row.conversation.available()) return@mapNotNull null
            conversationMap(row.conversation_, me, row)
        }
        conversationOffset = offset + page.size
        return mapOf("items" to items, "hasMore" to hasMore)
    }

    context(_: TmsScope)
    private fun visibleMessages(
        conv: Conversation,
        me: User?,
        member: ConversationMember? = null
    ): List<Message> {
        val m = Message.tms.lambda
        val hidden = me?.let { hiddenForUser[it._id_] } ?: emptySet()
        val bound = member?.deletedAtMs_ ?: 0L
        return Message.tms.with(m).lazy()
            .filter(m.conversation eq conv)
            .order(+m._id)
            .build()
            .filter { msg ->
                msg._id_ !in hidden &&
                    (bound == 0L || NGomaTm.toEpochMillis(msg.createdAt_) > bound)
            }
            .sortedWith(compareBy({ NGomaTm.toEpochMillis(it.createdAt_) }, { it._id_ }))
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
    private fun conversationMap(
        conv: Conversation,
        me: User?,
        member: ConversationMember? = null
    ): Map<String, Any?> {
        val cm = member ?: memberOf(me, conv)
        val peer = if (conv.kind_ == "direct" && conv.participants.exists() && me != null) {
            conv.participants_.firstOrNull { it._id_ != me._id_ }
        } else null
        val msgs = visibleMessages(conv, me, cm)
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
            "unreadCount" to (cm?.unreadCount_?.toInt() ?: 0),
            "isMarkedUnread" to (cm?.isMarkedUnread_ ?: false),
            "isMuted" to (cm?.isMuted_ ?: false),
            "isArchived" to (cm?.isArchived_ ?: false),
            "isPinned" to (cm?.isPinned_ ?: false),
            "isBlocked" to (cm?.isBlocked_ ?: false),
            "draft" to conv.draft_.ifBlank { null },
            "canSend" to (conv.canSend_ && cm?.isBlocked_ != true),
            "callMethods" to emptyList<String>(),
            "features" to if (cm?.isBlocked_ == true) BLOCKED_FEATURES else ALL_FEATURES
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
            "seq" to msg._id_.toInt(),
            "clientMessageId" to msg.clientMessageId_.takeIf { it != 0L }?.toInt(),
            "conversationId" to if (msg.conversation.available()) msg.conversation_._id_.toInt() else 0,
            "senderId" to if (msg.sender.available()) msg.sender_._id_.toInt() else null,
            "senderAvatarPath" to if (msg.sender.available()) msg.sender_.avatarPath_.ifBlank { null } else null,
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
