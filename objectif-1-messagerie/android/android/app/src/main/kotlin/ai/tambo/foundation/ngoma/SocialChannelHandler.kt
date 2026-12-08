package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.Comment
import ai.tambo.foundation.ngoma.models.Conversation
import ai.tambo.foundation.ngoma.models.Like
import ai.tambo.foundation.ngoma.models.Message
import ai.tambo.foundation.ngoma.models.Publication
import ai.tambo.foundation.ngoma.models.Reaction
import ai.tambo.foundation.ngoma.models.User
import ai.tambo.tmodeler.field.operation.eq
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
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File

class SocialChannelHandler(
    messenger: BinaryMessenger,
    private val onSessionMutated: () -> Unit,
    private val onConversationsMutated: () -> Unit
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    private val channel = MethodChannel(messenger, "com.ngoma/social")
    private val events = EventChannel(messenger, "com.ngoma/social/events")

    @Volatile
    private var eventSink: EventChannel.EventSink? = null

    init {
        channel.setMethodCallHandler(this)
        events.setStreamHandler(this)
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    private fun emitSocialUpdated() {
        TGate.main { eventSink?.success("social") }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getSnapshot" -> {
                TGate.data {
                    val snapshot = buildSnapshot()
                    TGate.main { result.success(snapshot) }
                }
            }
            "updateMyProfile" -> {
                val name = call.argument<String>("name")?.trim()
                val bio = call.argument<String>("bio")?.trim()
                val avatarPath = call.argument<String>("avatarPath")?.trim()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    if (!name.isNullOrEmpty()) me.displayName_ = name
                    if (bio != null) me.bio_ = bio
                    if (avatarPath != null) me.avatarPath_ = avatarPath
                    me.update()
                    val snapshot = buildSnapshot()
                    TGate.main {
                        onSessionMutated()
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "deleteAccount" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.success(null) }
                        return@data
                    }
                    val meId = me._id_

                    // 1. Delete all likes by this user
                    Like.tms.all().filter { it.user.available() && it.user_._id_ == meId }.forEach { it.delete() }

                    // 2. Delete all reactions by this user
                    Reaction.tms.all().filter { it.user.available() && it.user_._id_ == meId }.forEach { it.delete() }

                    // 3. Delete all comments authored by this user (and likes on them)
                    Comment.tms.all().filter { it.author.available() && it.author_._id_ == meId }.forEach { comment ->
                        val l = Like.tms.lambda
                        Like.tms.with(l).lazy().filter(l.comment eq comment).build().forEach { it.delete() }
                        comment.delete()
                    }

                    // 4. Delete all publications authored by this user (cascade comments + likes)
                    Publication.tms.all().filter { it.author.available() && it.author_._id_ == meId }.forEach { post ->
                        deletePublicationCascade(post)
                    }

                    // 5. Delete messages sent by this user & remove from conversations
                    Message.tms.all().filter { it.sender.available() && it.sender_._id_ == meId }.forEach { msg ->
                        val r = Reaction.tms.lambda
                        Reaction.tms.with(r).lazy().filter(r.message eq msg).build().forEach { it.delete() }
                        msg.delete()
                    }
                    Conversation.tms.all().forEach { conv ->
                        if (conv.participants.exists() && conv.participants_.any { it._id_ == meId }) {
                            conv.participants_ = conv.participants_.filter { it._id_ != meId }
                            conv.update()
                        }
                    }

                    // 6. Clear session and delete User
                    NGomaTm.setCurrentUser(null)
                    me.delete()

                    TGate.main {
                        onSessionMutated()
                        onConversationsMutated()
                        eventSink?.success("social")
                        result.success(null)
                    }
                }
            }
            "publishPost" -> {
                val caption = (call.argument<String>("caption") ?: "").trim()
                val mediaPath = (call.argument<String>("mediaPath") ?: "").trim()
                if (caption.isEmpty() && mediaPath.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Ajoutez une légende ou un média.", null)
                    return
                }
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val post = Publication().apply {
                        caption_ = caption
                        mediaPath_ = mediaPath
                        if (mediaPath.isNotEmpty() && File(mediaPath).exists()) {
                            NGomaTm.setPublicationMediaFile(this, mediaPath)
                        }
                        author_ = me
                        edited_ = false
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(mapOf("postId" to post._id_.toInt(), "snapshot" to snapshot))
                    }
                }
            }
            "editPost" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                val caption = (call.argument<String>("caption") ?: "").trim()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val post = Publication.tms.get(postId)
                    if (post == null) {
                        TGate.main { result.error("NOT_FOUND", "Publication introuvable.", null) }
                        return@data
                    }
                    if (!post.author.available() || post.author_._id_ != me._id_) {
                        TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut modifier cette publication.", null) }
                        return@data
                    }
                    post.caption_ = caption
                    post.edited_ = true
                    post.update()
                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "deletePost" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val post = Publication.tms.get(postId)
                    if (post == null) {
                        TGate.main { result.error("NOT_FOUND", "Publication introuvable.", null) }
                        return@data
                    }
                    if (!post.author.available() || post.author_._id_ != me._id_) {
                        TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut supprimer cette publication.", null) }
                        return@data
                    }
                    deletePublicationCascade(post)
                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "togglePostLike" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val post = Publication.tms.get(postId)
                    if (post == null) {
                        TGate.main { result.error("NOT_FOUND", "Publication introuvable.", null) }
                        return@data
                    }
                    val l = Like.tms.lambda
                    val existing = Like.tms.with(l).lazy().filter(l.publication eq post).build()
                        .filter { it.user.available() && it.user_._id_ == me._id_ }
                    if (existing.isNotEmpty()) {
                        existing.forEach { it.delete() }
                    } else {
                        Like().apply {
                            user_ = me
                            publication_ = post
                            createdAt_ = NGomaTm.nowLocalDateTime()
                        }.save()
                    }
                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "addComment" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                val text = (call.argument<String>("text") ?: "").trim()
                val parentId = call.argument<Number>("parentId")?.toLong()
                if (text.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Commentaire vide.", null)
                    return
                }
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val post = Publication.tms.get(postId)
                    if (post == null) {
                        TGate.main { result.error("NOT_FOUND", "Publication introuvable.", null) }
                        return@data
                    }
                    val parent = if (parentId != null && parentId > 0L) Comment.tms.get(parentId) else null
                    Comment().apply {
                        content_ = text
                        publication_ = post
                        author_ = me
                        if (parent != null) parentComment_ = parent
                        edited_ = false
                        deleted_ = false
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.save()

                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "editComment" -> {
                val commentId = (call.argument<Number>("commentId")?.toLong()) ?: 0L
                val text = (call.argument<String>("text") ?: "").trim()
                if (text.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Commentaire vide.", null)
                    return
                }
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val comment = Comment.tms.get(commentId)
                    if (comment == null) {
                        TGate.main { result.error("NOT_FOUND", "Commentaire introuvable.", null) }
                        return@data
                    }
                    if (!comment.author.available() || comment.author_._id_ != me._id_) {
                        TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut modifier ce commentaire.", null) }
                        return@data
                    }
                    comment.content_ = text
                    comment.edited_ = true
                    comment.update()
                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "deleteComment" -> {
                val commentId = (call.argument<Number>("commentId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val comment = Comment.tms.get(commentId)
                    if (comment == null) {
                        TGate.main { result.error("NOT_FOUND", "Commentaire introuvable.", null) }
                        return@data
                    }
                    if (!comment.author.available() || comment.author_._id_ != me._id_) {
                        TGate.main { result.error("FORBIDDEN", "Seul l'auteur peut supprimer ce commentaire.", null) }
                        return@data
                    }
                    val l = Like.tms.lambda
                    Like.tms.with(l).lazy().filter(l.comment eq comment).build().forEach { it.delete() }
                    comment.content_ = ""
                    comment.deleted_ = true
                    comment.update()

                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            "toggleCommentLike" -> {
                val commentId = (call.argument<Number>("commentId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val comment = Comment.tms.get(commentId)
                    if (comment == null) {
                        TGate.main { result.error("NOT_FOUND", "Commentaire introuvable.", null) }
                        return@data
                    }
                    val l = Like.tms.lambda
                    val existing = Like.tms.with(l).lazy().filter(l.comment eq comment).build()
                        .filter { it.user.available() && it.user_._id_ == me._id_ }
                    if (existing.isNotEmpty()) {
                        existing.forEach { it.delete() }
                    } else {
                        Like().apply {
                            user_ = me
                            comment_ = comment
                            createdAt_ = NGomaTm.nowLocalDateTime()
                        }.save()
                    }
                    val snapshot = buildSnapshot()
                    TGate.main {
                        eventSink?.success("social")
                        result.success(snapshot)
                    }
                }
            }
            else -> result.notImplemented()
        }
    }

    context(_: TmsScope)
    private fun deletePublicationCascade(post: Publication) {
        val l = Like.tms.lambda
        Like.tms.with(l).lazy().filter(l.publication eq post).build().forEach { it.delete() }

        val c = Comment.tms.lambda
        val comments = Comment.tms.with(c).lazy().filter(c.publication eq post).build()
        comments.forEach { comment ->
            Like.tms.with(l).lazy().filter(l.comment eq comment).build().forEach { it.delete() }
        }
        comments.forEach { it.delete() }
        post.delete()
    }

    context(_: TmsScope)
    private fun buildSnapshot(): Map<String, Any?> {
        val me = NGomaTm.currentUserOrNull()
        val allUsers = User.tms.all()
        val orderedUsers = if (me != null) {
            listOf(me) + allUsers.filter { it._id_ != me._id_ }
        } else allUsers

        val userMaps = orderedUsers.map { u ->
            mapOf(
                "id" to u._id_.toInt(),
                "username" to u.username_,
                "name" to u.displayName_.ifBlank { u.username_.ifBlank { "Moi" } },
                "bio" to u.bio_,
                "city" to u.city_,
                "avatarPath" to u.avatarPath_,
                "joinedAt" to NGomaTm.toEpochMillis(u.createdAt_)
            )
        }

        val allLikes = Like.tms.all()
        val postLikes = mutableMapOf<Long, MutableSet<Int>>()
        val commentLikes = mutableMapOf<Long, MutableSet<Int>>()
        allLikes.forEach { like ->
            val userId = if (like.user.available()) like.user_._id_.toInt() else return@forEach
            if (like.publication.available()) {
                postLikes.getOrPut(like.publication_._id_) { linkedSetOf() }.add(userId)
            }
            if (like.comment.available()) {
                commentLikes.getOrPut(like.comment_._id_) { linkedSetOf() }.add(userId)
            }
        }

        val postMaps = Publication.tms.all()
            .sortedByDescending { NGomaTm.toEpochMillis(it.createdAt_) }
            .map { p ->
                mapOf(
                    "id" to p._id_.toInt(),
                    "authorId" to if (p.author.available()) p.author_._id_.toInt() else 0,
                    "caption" to p.caption_,
                    "mediaPath" to p.mediaPath_,
                    "time" to NGomaTm.toEpochMillis(p.createdAt_),
                    "edited" to p.edited_,
                    "likes" to (postLikes[p._id_]?.toList() ?: emptyList<Int>())
                )
            }

        val commentMaps = Comment.tms.all()
            .sortedBy { NGomaTm.toEpochMillis(it.createdAt_) }
            .map { c ->
                mapOf(
                    "id" to c._id_.toInt(),
                    "postId" to if (c.publication.available()) c.publication_._id_.toInt() else 0,
                    "authorId" to if (c.author.available()) c.author_._id_.toInt() else 0,
                    "text" to c.content_,
                    "time" to NGomaTm.toEpochMillis(c.createdAt_),
                    "parentId" to if (c.parentComment.available()) c.parentComment_._id_.toInt() else null,
                    "edited" to c.edited_,
                    "deleted" to c.deleted_,
                    "likes" to (commentLikes[c._id_]?.toList() ?: emptyList<Int>())
                )
            }

        return mapOf(
            "meId" to me?._id_?.toInt(),
            "users" to userMaps,
            "posts" to postMaps,
            "comments" to commentMaps
        )
    }
}
