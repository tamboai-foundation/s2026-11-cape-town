package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.BoolField
import ai.tambo.tmodeler.field.advanced.ListField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.IntField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Conversation : TModel<Conversation>() {

    var title = TextField().nullable().default("")
    var subtitle = TextField().default("")
    var kind = TextField().default("direct")
    var service = TextField().default("account")
    var contextLabel = TextField().default("")
    var participants = ListField(User::class)
    var isPinned = BoolField().default(false)
    var isMuted = BoolField().default(false)
    var isArchived = BoolField().default(false)
    var isBlocked = BoolField().default(false)
    var isMarkedUnread = BoolField().default(false)
    var unreadCount = IntField().default(0)
    var draft = TextField().default("")
    var canSend = BoolField().default(true)
    var updatedAt = TimeField()

    @TMignore var title_ by title
    @TMignore var subtitle_ by subtitle
    @TMignore var kind_ by kind
    @TMignore var service_ by service
    @TMignore var contextLabel_ by contextLabel
    @TMignore var participants_ by participants
    @TMignore var isPinned_ by isPinned
    @TMignore var isMuted_ by isMuted
    @TMignore var isArchived_ by isArchived
    @TMignore var isBlocked_ by isBlocked
    @TMignore var isMarkedUnread_ by isMarkedUnread
    @TMignore var unreadCount_ by unreadCount
    @TMignore var draft_ by draft
    @TMignore var canSend_ by canSend
    @TMignore var updatedAt_ by updatedAt

    companion object {
        val tms by lazy { Tms(Conversation::class) }
    }
}
