package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Message : TModel<Message>() {

    var content = TextField().default("")
    var conversation = ModelField(Conversation::class)
    var sender = ModelField(User::class)
    var replyTo = ModelField(Message::class).nullable()
    var createdAt = TimeField()
    var updatedAt = TimeField()

    @TMignore var content_ by content
    @TMignore var conversation_ by conversation
    @TMignore var sender_ by sender
    @TMignore var replyTo_ by replyTo
    @TMignore var createdAt_ by createdAt
    @TMignore var updatedAt_ by updatedAt

    companion object {
        val tms by lazy { Tms(Message::class) }
    }
}
