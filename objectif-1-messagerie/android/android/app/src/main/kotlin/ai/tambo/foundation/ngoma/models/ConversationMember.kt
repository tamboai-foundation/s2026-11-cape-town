package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.BoolField
import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.IntField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class ConversationMember : TModel<ConversationMember>() {

    var conversation = ModelField(Conversation::class)
    var user = ModelField(User::class)
    var role = TextField().default("member")
    var convKind = TextField().default("direct")
    var convService = TextField().default("account")
    var isPinned = BoolField().default(false)
    var isMuted = BoolField().default(false)
    var isArchived = BoolField().default(false)
    var isBlocked = BoolField().default(false)
    var isMarkedUnread = BoolField().default(false)
    var isDeleted = BoolField().default(false)
    var unreadCount = IntField().default(0)
    var lastActivityAtMs = IntField().default(0)
    var deletedAtMs = IntField().default(0)
    var joinedAt = TimeField()

    @TMignore var conversation_ by conversation
    @TMignore var user_ by user
    @TMignore var role_ by role
    @TMignore var convKind_ by convKind
    @TMignore var convService_ by convService
    @TMignore var isPinned_ by isPinned
    @TMignore var isMuted_ by isMuted
    @TMignore var isArchived_ by isArchived
    @TMignore var isBlocked_ by isBlocked
    @TMignore var isMarkedUnread_ by isMarkedUnread
    @TMignore var isDeleted_ by isDeleted
    @TMignore var unreadCount_ by unreadCount
    @TMignore var lastActivityAtMs_ by lastActivityAtMs
    @TMignore var deletedAtMs_ by deletedAtMs
    @TMignore var joinedAt_ by joinedAt

    companion object {
        val tms by lazy { Tms(ConversationMember::class) }
    }
}
