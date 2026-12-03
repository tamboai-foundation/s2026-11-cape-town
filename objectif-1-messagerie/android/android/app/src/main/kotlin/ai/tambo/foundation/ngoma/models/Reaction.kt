package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Reaction : TModel<Reaction>() {

    var emoji = TextField().default("")
    var message = ModelField(Message::class)
    var user = ModelField(User::class)
    var createdAt = TimeField()

    @TMignore var emoji_ by emoji
    @TMignore var message_ by message
    @TMignore var user_ by user
    @TMignore var createdAt_ by createdAt

    companion object {
        val tms by lazy { Tms(Reaction::class) }
    }
}
