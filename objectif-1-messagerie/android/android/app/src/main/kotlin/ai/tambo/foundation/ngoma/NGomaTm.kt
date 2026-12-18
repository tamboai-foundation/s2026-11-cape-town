package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.Comment
import ai.tambo.foundation.ngoma.models.Conversation
import ai.tambo.foundation.ngoma.models.ConversationMember
import ai.tambo.foundation.ngoma.models.Like
import ai.tambo.foundation.ngoma.models.Message
import ai.tambo.foundation.ngoma.models.Note
import ai.tambo.foundation.ngoma.models.Publication
import ai.tambo.foundation.ngoma.models.Reaction
import ai.tambo.foundation.ngoma.models.Session
import ai.tambo.foundation.ngoma.models.User
import ai.tambo.tmodeler.db.Tcontext
import ai.tambo.tmodeler.db.Tdb
import ai.tambo.tmodeler.extension.synchronization.core.TServerConfigBase
import ai.tambo.tmodeler.field.operation.eq
import ai.tambo.tmodeler.modeler.TModeler
import ai.tambo.tmodeler.ms.ext.all
import ai.tambo.tmodeler.ms.ext.build
import ai.tambo.tmodeler.ms.ext.delete
import ai.tambo.tmodeler.ms.ext.filter
import ai.tambo.tmodeler.ms.ext.lazy
import ai.tambo.tmodeler.ms.ext.save
import ai.tambo.tmodeler.ms.ext.update
import ai.tambo.tmodeler.scheduler.TGate
import ai.tambo.tmodeler.scheduler.TmsScope
import android.app.Application
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * TModeler initialisation (Maven Central: co.tamboai:TModeler).
 * Local SQLite persistence for Users, Messaging, and Publications.
 */
object NGomaTm {
    /** Increment to restart every device from an empty database. */
    const val DB_VERSION = 4

    private var started = false
    @Volatile
    private var appFilesDir: File? = null
    @Volatile
    private var allowEphemeralSessionInProcess = false
    private val random = SecureRandom()
    private val emailRegex = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

    @Synchronized
    fun start(app: Application) {
        if (started) return
        started = true
        appFilesDir = app.filesDir

        TModeler
            .start()
            .connect(
                Tdb.Builder()
                    .type(Tdb.Type.SQLITE)
                    .context(Tcontext(app))
                    .dbDir("db/")
                    .dbName("ngoma-$DB_VERSION")
                    .server(TServerConfigBase())
                    .accept(Note().clazz().getPackage())
                    .start()!!
            )

        Note.tms.commit()
        User.tms.commit()
        Session.tms.commit()
        Conversation.tms.commit()
        ConversationMember.tms.commit()
        Message.tms.commit()
        Reaction.tms.commit()
        Publication.tms.commit()
        Comment.tms.commit()
        Like.tms.commit()

        TGate.data {
            seedStarterDataIfEmpty()
        }
    }

    fun nowLocalDateTime(): LocalDateTime =
        Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())

    fun localDateTimeMinusMinutes(minutes: Long): LocalDateTime {
        val instant = Instant.fromEpochMilliseconds(
            Clock.System.now().toEpochMilliseconds() - minutes * 60_000L
        )
        return instant.toLocalDateTime(TimeZone.currentSystemDefault())
    }

    fun toEpochMillis(dt: LocalDateTime): Long =
        dt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

    fun toIsoUtc(dt: LocalDateTime): String =
        dt.toInstant(TimeZone.currentSystemDefault()).toString()

    fun createTFile(path: String): Any? = runCatching {
        val tFileClass = User::class.java.getMethod("getAvatar_").returnType
        tFileClass.getConstructor(String::class.java).newInstance(path)
    }.getOrNull()

    fun setAvatarFile(user: User, path: String) {
        val tFile = createTFile(path) ?: return
        runCatching {
            User::class.java.getMethod("setAvatar_", tFile.javaClass).invoke(user, tFile)
        }
    }

    fun setPublicationMediaFile(publication: Publication, path: String) {
        val tFile = createTFile(path) ?: return
        runCatching {
            Publication::class.java.getMethod("setMedia_", tFile.javaClass).invoke(publication, tFile)
        }
    }

    fun setMessageMediaFile(message: Message, path: String) {
        val tFile = createTFile(path) ?: return
        runCatching {
            Message::class.java.getMethod("setMedia_", tFile.javaClass).invoke(message, tFile)
        }
    }

    fun persistLocalMedia(sourcePath: String, folder: String): String {
        val clean = sourcePath.trim()
        if (clean.isEmpty() || clean.startsWith("http://") || clean.startsWith("https://")) {
            return clean
        }
        val source = File(clean)
        if (!source.exists() || !source.isFile) return clean
        val baseDir = appFilesDir ?: return clean
        val targetDir = File(baseDir, "ngoma_media/$folder").apply { mkdirs() }
        val targetDirCanonical = runCatching { targetDir.canonicalPath }.getOrNull()
        val sourceCanonical = runCatching { source.canonicalPath }.getOrNull()
        if (targetDirCanonical != null && sourceCanonical != null &&
            sourceCanonical.startsWith("$targetDirCanonical${File.separator}")
        ) {
            return clean
        }
        val safeName = source.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "media" }
        val dest = File(targetDir, "${System.currentTimeMillis()}_$safeName")
        return runCatching {
            source.copyTo(dest, overwrite = true)
            dest.absolutePath
        }.getOrDefault(clean)
    }

    context(_: TmsScope)
    fun deleteManagedMediaIfUnreferenced(path: String, excludingPostId: Long? = null) {
        val clean = path.trim()
        if (clean.isEmpty()) return
        val baseDir = appFilesDir ?: return
        val managedRoot = runCatching { File(baseDir, "ngoma_media").canonicalPath }.getOrNull() ?: return
        val target = File(clean)
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return
        if (!targetCanonical.startsWith("$managedRoot${File.separator}")) return
        val stillUsedByPost = Publication.tms.all().any {
            it._id_ != excludingPostId && it.mediaPath_ == clean
        }
        val stillUsedByMsg = Message.tms.all().any { it.mediaPath_ == clean }
        if (!stillUsedByPost && !stillUsedByMsg) {
            runCatching { target.delete() }
        }
    }

    fun hashPassword(password: String): String {
        val salt = ByteArray(16)
        random.nextBytes(salt)
        val spec = PBEKeySpec(password.toCharArray(), salt, 10_000, 256)
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        val encoder = Base64.getEncoder()
        return "${encoder.encodeToString(salt)}:${encoder.encodeToString(hash)}"
    }

    fun verifyPassword(password: String, stored: String): Boolean {
        if (stored.isBlank()) return false
        val parts = stored.split(":")
        if (parts.size != 2) return stored == password
        val decoder = Base64.getDecoder()
        val salt = runCatching { decoder.decode(parts[0]) }.getOrNull() ?: return false
        val expected = runCatching { decoder.decode(parts[1]) }.getOrNull() ?: return false
        val spec = PBEKeySpec(password.toCharArray(), salt, 10_000, 256)
        val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return expected.contentEquals(actual)
    }

    fun isValidEmail(email: String): Boolean = emailRegex.matches(email.trim())

    context(_: TmsScope)
    fun currentUserOrNull(forRestore: Boolean = false): User? {
        val session = Session.tms.all().firstOrNull() ?: return null
        if (!session.currentUser.available()) {
            session.delete()
            return null
        }
        if (forRestore && !session.rememberMe_ && !allowEphemeralSessionInProcess) {
            session.delete()
            return null
        }
        return session.currentUser_
    }

    context(_: TmsScope)
    fun setCurrentUser(user: User?, rememberMe: Boolean = true) {
        val existing = Session.tms.all().firstOrNull()
        val session = existing ?: Session()
        if (user != null) {
            allowEphemeralSessionInProcess = true
            session.currentUser_ = user
        } else {
            allowEphemeralSessionInProcess = false
            if (existing != null) {
                existing.delete()
            }
            return
        }
        session.rememberMe_ = rememberMe
        session.updatedAt_ = nowLocalDateTime()
        session.save()
    }

    context(_: TmsScope)
    fun deletePublicationCascade(post: Publication) {
        val oldMedia = post.mediaPath_
        val postId = post._id_
        val l = Like.tms.lambda
        Like.tms.with(l).lazy().filter(l.publication eq post).build().forEach { it.delete() }

        val c = Comment.tms.lambda
        val comments = Comment.tms.with(c).lazy().filter(c.publication eq post).build()
        comments.forEach { comment ->
            Like.tms.with(l).lazy().filter(l.comment eq comment).build().forEach { it.delete() }
        }
        comments.forEach { it.delete() }
        post.delete()
        deleteManagedMediaIfUnreferenced(oldMedia, excludingPostId = postId)
    }

    context(_: TmsScope)
    fun deleteUserCascade(user: User) {
        val userId = user._id_

        Like.tms.all().filter { it.user.available() && it.user_._id_ == userId }.forEach { it.delete() }
        Reaction.tms.all().filter { it.user.available() && it.user_._id_ == userId }.forEach { it.delete() }

        Comment.tms.all().filter { it.author.available() && it.author_._id_ == userId }.forEach { comment ->
            val l = Like.tms.lambda
            Like.tms.with(l).lazy().filter(l.comment eq comment).build().forEach { it.delete() }
            comment.delete()
        }

        Publication.tms.all().filter { it.author.available() && it.author_._id_ == userId }.forEach { post ->
            deletePublicationCascade(post)
        }

        Message.tms.all().filter { it.sender.available() && it.sender_._id_ == userId }.forEach { msg ->
            val r = Reaction.tms.lambda
            Reaction.tms.with(r).lazy().filter(r.message eq msg).build().forEach { it.delete() }
            msg.delete()
        }
        Conversation.tms.all().forEach { conv ->
            if (conv.participants.exists() && conv.participants_.any { it._id_ == userId }) {
                conv.participants_ = conv.participants_.filter { it._id_ != userId }
                conv.update()
            }
        }

        val cm = ConversationMember.tms.lambda
        ConversationMember.tms.with(cm).lazy()
            .filter(cm.user eq user)
            .build()
            .forEach { it.delete() }

        setCurrentUser(null)
        user.delete()
    }

    context(_: TmsScope)
    fun findUserByIdentifier(identifier: String): User? {
        val clean = identifier.trim()
        if (clean.isEmpty()) return null
        val t = User.tms.lambda
        val byEmail = User.tms.with(t).lazy().filter(t.email eq clean).build().firstOrNull()
        if (byEmail != null) return byEmail
        val byUsername = User.tms.with(t).lazy().filter(t.username eq clean).build().firstOrNull()
        if (byUsername != null) return byUsername
        val all = User.tms.all()
        return all.firstOrNull {
            it.email_.equals(clean, ignoreCase = true) ||
                it.username_.equals(clean, ignoreCase = true) ||
                (it.phone_.isNotBlank() && it.phone_ == clean)
        }
    }

    context(_: TmsScope)
    private fun seedStarterDataIfEmpty() {
        if (User.tms.all().isNotEmpty()) return

        val seededUsers = listOf(
            Triple("aicha", "aicha@ngoma.app", "Aïcha Nguema") to ("Développeuse mobile, Douala." to "Douala"),
            Triple("moussa", "moussa@ngoma.app", "Moussa Diallo") to ("Cybersécurité, Yaoundé." to "Yaoundé"),
            Triple("grace", "grace@ngoma.app", "Grace Mballa") to ("Design et vidéo, Douala." to "Douala"),
            Triple("kofi", "kofi@ngoma.app", "Kofi Mensah") to ("Étudiant en informatique, Accra." to "Accra"),
            Triple("fatou", "fatou@ngoma.app", "Fatou Diop") to ("Passionnée de musique et de code." to "Dakar"),
        ).mapIndexed { index, (identity, extra) ->
            User().apply {
                username_ = identity.first
                email_ = identity.second
                passwordHash_ = hashPassword("ngoma123")
                displayName_ = identity.third
                bio_ = extra.first
                city_ = extra.second
                createdAt_ = localDateTimeMinusMinutes((30L - index * 5L) * 1440L)
            }.also { it.save() }
        }

        val posts = listOf(
            Triple(seededUsers[0], "Ma première application de messagerie, étape par étape ✨", 60L),
            Triple(seededUsers[1], "Un petit tour dans les coulisses de notre équipe 🎬", 120L),
            Triple(seededUsers[2], "Astuce du jour : tester chaque écran avant de le montrer.", 300L),
            Triple(seededUsers[3], "Pourquoi on chiffre les messages ? Explication en 30 secondes.", 1440L),
            Triple(seededUsers[4], "Bienvenue sur NGoma 👋", 2880L),
        ).map { (author, caption, agoMins) ->
            Publication().apply {
                caption_ = caption
                author_ = author
                edited_ = false
                createdAt_ = localDateTimeMinusMinutes(agoMins)
            }.also { it.save() }
        }

        val firstPost = posts.first()
        val c1 = Comment().apply {
            content_ = "Bravo, très clair !"
            publication_ = firstPost
            author_ = seededUsers[1]
            createdAt_ = localDateTimeMinusMinutes(50L)
        }.also { it.save() }

        Comment().apply {
            content_ = "Merci pour le partage 🙏"
            publication_ = firstPost
            author_ = seededUsers[2]
            createdAt_ = localDateTimeMinusMinutes(47L)
        }.also { it.save() }

        Comment().apply {
            content_ = "Merci Moussa !"
            publication_ = firstPost
            author_ = seededUsers[0]
            parentComment_ = c1
            createdAt_ = localDateTimeMinusMinutes(42L)
        }.also { it.save() }

        listOf(seededUsers[1], seededUsers[2], seededUsers[3]).forEach { liker ->
            Like().apply {
                user_ = liker
                publication_ = firstPost
                createdAt_ = localDateTimeMinusMinutes(40L)
            }.save()
        }
    }
}
