package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.Comment
import ai.tambo.foundation.ngoma.models.Like
import ai.tambo.foundation.ngoma.models.Publication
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

    fun emitSignal(topic: String = "social") {
        TGate.main { eventSink?.success(topic) }
    }

    private fun emitSocialUpdated() = emitSignal("social")

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getSnapshot" -> {
                TGate.data {
                    val snapshot = buildSnapshot()
                    TGate.main { result.success(snapshot) }
                }
            }
            "getProfile" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val profile = socialUserMap(me)
                    TGate.main { result.success(profile) }
                }
            }
            "updateMyProfile" -> {
                val targetUserId = (call.argument<Number>("userId")?.toLong())
                    ?: (call.argument<Number>("id")?.toLong())
                val rawName = call.argument<String>("name")
                val name = rawName?.trim()
                val bio = call.argument<String>("bio")?.trim()
                val avatarPath = call.argument<String>("avatarPath")?.trim()
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    if (targetUserId != null && targetUserId != me._id_) {
                        TGate.main {
                            result.error("FORBIDDEN", "Vous ne pouvez modifier que votre propre profil.", null)
                        }
                        return@data
                    }
                    if (rawName != null && name.isNullOrEmpty()) {
                        TGate.main {
                            result.error("VALIDATION_FAILED", "Le nom ne peut pas être vide.", null)
                        }
                        return@data
                    }
                    if (!name.isNullOrEmpty()) me.displayName_ = name
                    if (bio != null) me.bio_ = bio
                    if (!avatarPath.isNullOrEmpty()) {
                        me.avatarPath_ = avatarPath
                        if (File(avatarPath).exists()) {
                            NGomaTm.setAvatarFile(me, avatarPath)
                        }
                    }
                    me.update()
                    val snapshot = buildSnapshot()
                    TGate.main {
                        onSessionMutated()
                        emitSignal("social")
                        result.success(snapshot)
                    }
                }
            }
            "deleteAccount" -> {
                val targetUserId = (call.argument<Number>("userId")?.toLong())
                    ?: (call.argument<Number>("id")?.toLong())
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    if (me == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    if (targetUserId != null && targetUserId != me._id_) {
                        TGate.main {
                            result.error("FORBIDDEN", "Vous ne pouvez supprimer que votre propre compte.", null)
                        }
                        return@data
                    }
                    NGomaTm.deleteUserCascade(me)

                    TGate.main {
                        onSessionMutated()
                        onConversationsMutated()
                        emitSignal("social")
                        result.success(null)
                    }
                }
            }
            "getFeed" -> {
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val posts = buildEnrichedPosts(Publication.tms.all(), me)
                    TGate.main { result.success(posts) }
                }
            }
            "getPost" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                TGate.data {
                    val me = NGomaTm.currentUserOrNull()
                    val post = Publication.tms.get(postId)
                    if (post == null) {
                        TGate.main { result.error("NOT_FOUND", "Publication introuvable.", null) }
                        return@data
                    }
                    val enriched = singlePostMap(post, me)
                    TGate.main { result.success(enriched) }
                }
            }
            "getPostsByUser" -> {
                val userId = (call.argument<Number>("userId")?.toLong()) ?: 0L
                TGate.data {
                    if (userId <= 0L) {
                        TGate.main { result.success(emptyList<Map<String, Any?>>()) }
                        return@data
                    }
                    val author = User.tms.get(userId)
                    if (author == null) {
                        TGate.main { result.error("NOT_FOUND", "Utilisateur introuvable.", null) }
                        return@data
                    }
                    val me = NGomaTm.currentUserOrNull()
                    val p = Publication.tms.lambda
                    val userPosts = Publication.tms.with(p).lazy()
                        .filter(p.author eq author)
                        .build()
                    val enriched = buildEnrichedPosts(userPosts, me)
                    TGate.main { result.success(enriched) }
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
                    val persistedMedia = if (mediaPath.isNotEmpty()) {
                        NGomaTm.persistLocalMedia(mediaPath, "publications")
                    } else ""
                    val post = Publication().apply {
                        caption_ = caption
                        mediaPath_ = persistedMedia
                        if (persistedMedia.isNotEmpty() && File(persistedMedia).exists()) {
                            NGomaTm.setPublicationMediaFile(this, persistedMedia)
                        }
                        author_ = me
                        edited_ = false
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    val snapshot = buildSnapshot()
                    val postPayload = singlePostMap(post, me)
                    TGate.main {
                        emitSignal("social")
                        result.success(
                            mapOf(
                                "postId" to post._id_.toInt(),
                                "post" to postPayload,
                                "snapshot" to snapshot
                            )
                        )
                    }
                }
            }
            "editPost" -> {
                val postId = (call.argument<Number>("postId")?.toLong()) ?: 0L
                val hasCaptionArg = call.hasArgument("caption")
                val captionArg = (call.argument<String>("caption") ?: "").trim()
                val hasMediaArg = call.hasArgument("mediaPath")
                val rawMediaArg = call.argument<String>("mediaPath")?.trim()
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
                    val nextCaption = if (hasCaptionArg) captionArg else post.caption_
                    val oldMedia = post.mediaPath_
                    val nextMedia = if (hasMediaArg) {
                        if (!rawMediaArg.isNullOrEmpty()) NGomaTm.persistLocalMedia(rawMediaArg, "publications") else ""
                    } else oldMedia
                    if (nextCaption.isEmpty() && nextMedia.isEmpty()) {
                        TGate.main { result.error("VALIDATION_FAILED", "La publication ne peut pas être vide.", null) }
                        return@data
                    }
                    post.caption_ = nextCaption
                    if (hasMediaArg && nextMedia != oldMedia) {
                        post.mediaPath_ = nextMedia
                        if (nextMedia.isNotEmpty() && File(nextMedia).exists()) {
                            NGomaTm.setPublicationMediaFile(post, nextMedia)
                        }
                    }
                    post.edited_ = true
                    post.update()
                    if (hasMediaArg && nextMedia != oldMedia) {
                        NGomaTm.deleteManagedMediaIfUnreferenced(oldMedia, excludingPostId = post._id_)
                    }
                    val snapshot = buildSnapshot()
                    TGate.main {
                        emitSignal("social")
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
                    NGomaTm.deletePublicationCascade(post)
                    val snapshot = buildSnapshot()
                    TGate.main {
                        emitSignal("social")
                        result.success(snapshot)
                    }
                }
            }
            "addPostLike", "likePost" -> {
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
                        TGate.main {
                            result.error("ALREADY_LIKED", "Vous avez déjà aimé cette publication.", null)
                        }
                        return@data
                    }
                    Like().apply {
                        user_ = me
                        publication_ = post
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.save()
                    val snapshot = buildSnapshot()
                    val postInfo = singlePostMap(post, me)
                    val response = snapshot + mapOf(
                        "postId" to post._id_.toInt(),
                        "likeCount" to postInfo["likeCount"],
                        "isLikedByCurrentUser" to true
                    )
                    TGate.main {
                        emitSignal("social")
                        result.success(response)
                    }
                }
            }
            "removePostLike", "unlikePost" -> {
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
                    existing.forEach { it.delete() }
                    val snapshot = buildSnapshot()
                    val postInfo = singlePostMap(post, me)
                    val response = snapshot + mapOf(
                        "postId" to post._id_.toInt(),
                        "likeCount" to postInfo["likeCount"],
                        "isLikedByCurrentUser" to false
                    )
                    TGate.main {
                        emitSignal("social")
                        result.success(response)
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
                    val nowLiked = if (existing.isNotEmpty()) {
                        existing.forEach { it.delete() }
                        false
                    } else {
                        Like().apply {
                            user_ = me
                            publication_ = post
                            createdAt_ = NGomaTm.nowLocalDateTime()
                        }.save()
                        true
                    }
                    val snapshot = buildSnapshot()
                    val postInfo = singlePostMap(post, me)
                    val response = snapshot + mapOf(
                        "postId" to post._id_.toInt(),
                        "likeCount" to postInfo["likeCount"],
                        "isLikedByCurrentUser" to nowLiked
                    )
                    TGate.main {
                        emitSignal("social")
                        result.success(response)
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
    private fun socialUserMap(u: User): Map<String, Any?> = mapOf(
        "id" to u._id_.toInt(),
        "username" to u.username_,
        "name" to u.displayName_.ifBlank { u.username_.ifBlank { "Moi" } },
        "bio" to u.bio_,
        "city" to u.city_,
        "avatarPath" to u.avatarPath_,
        "joinedAt" to NGomaTm.toEpochMillis(u.createdAt_)
    )

    context(_: TmsScope)
    private fun postMediaType(mediaPath: String): String = when {
        mediaPath.isBlank() -> ""
        Regex("\\.(jpe?g|png|gif|webp|bmp|heic)$", RegexOption.IGNORE_CASE).containsMatchIn(mediaPath) -> "image"
        else -> "video"
    }

    context(_: TmsScope)
    private fun postMap(
        p: Publication,
        me: User?,
        likesSet: Set<Int>,
        commentCount: Int
    ): Map<String, Any?> {
        val author = if (p.author.available()) p.author_ else null
        val likesList = likesSet.toList()
        val isLiked = me != null && likesSet.contains(me._id_.toInt())
        return mapOf(
            "id" to p._id_.toInt(),
            "authorId" to (author?._id_?.toInt() ?: 0),
            "authorName" to (author?.displayName_?.ifBlank { author.username_.ifBlank { "Utilisateur" } } ?: "Utilisateur"),
            "authorAvatarPath" to author?.avatarPath_.orEmpty(),
            "caption" to p.caption_,
            "mediaPath" to p.mediaPath_,
            "mediaType" to postMediaType(p.mediaPath_),
            "time" to NGomaTm.toEpochMillis(p.createdAt_),
            "edited" to p.edited_,
            "likes" to likesList,
            "likeCount" to likesList.size,
            "isLikedByCurrentUser" to isLiked,
            "commentCount" to commentCount
        )
    }

    context(_: TmsScope)
    private fun singlePostMap(post: Publication, me: User?): Map<String, Any?> {
        val l = Like.tms.lambda
        val likesSet = Like.tms.with(l).lazy().filter(l.publication eq post).build()
            .mapNotNullTo(linkedSetOf()) { if (it.user.available()) it.user_._id_.toInt() else null }
        val c = Comment.tms.lambda
        val commentCount = Comment.tms.with(c).lazy().filter(c.publication eq post).build()
            .count { !it.deleted_ }
        return postMap(post, me, likesSet, commentCount)
    }

    context(_: TmsScope)
    private fun buildEnrichedPosts(
        publications: List<Publication>,
        me: User?
    ): List<Map<String, Any?>> {
        val postLikes = mutableMapOf<Long, MutableSet<Int>>()
        Like.tms.all().forEach { like ->
            if (like.user.available() && like.publication.available()) {
                postLikes.getOrPut(like.publication_._id_) { linkedSetOf() }
                    .add(like.user_._id_.toInt())
            }
        }
        val commentCounts = mutableMapOf<Long, Int>()
        Comment.tms.all().forEach { comment ->
            if (!comment.deleted_ && comment.publication.available()) {
                val postId = comment.publication_._id_
                commentCounts[postId] = (commentCounts[postId] ?: 0) + 1
            }
        }
        return publications
            .sortedWith(
                compareByDescending<Publication> { NGomaTm.toEpochMillis(it.createdAt_) }
                    .thenByDescending { it._id_ }
            )
            .map { p ->
                postMap(
                    p = p,
                    me = me,
                    likesSet = postLikes[p._id_].orEmpty(),
                    commentCount = commentCounts[p._id_] ?: 0
                )
            }
    }

    context(_: TmsScope)
    private fun buildSnapshot(): Map<String, Any?> {
        val me = NGomaTm.currentUserOrNull()
        val allUsers = User.tms.all()
        val orderedUsers = if (me != null) {
            listOf(me) + allUsers.filter { it._id_ != me._id_ }
        } else allUsers

        val userMaps = orderedUsers.map { socialUserMap(it) }

        val commentLikes = mutableMapOf<Long, MutableSet<Int>>()
        Like.tms.all().forEach { like ->
            val userId = if (like.user.available()) like.user_._id_.toInt() else return@forEach
            if (like.comment.available()) {
                commentLikes.getOrPut(like.comment_._id_) { linkedSetOf() }.add(userId)
            }
        }

        val postMaps = buildEnrichedPosts(Publication.tms.all(), me)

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
