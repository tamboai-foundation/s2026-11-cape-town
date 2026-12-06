package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.BoolField
import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Session : TModel<Session>() {

    var currentUser = ModelField(User::class).nullable()
    var rememberMe = BoolField().default(true)
    var updatedAt = TimeField()

    @TMignore var currentUser_ by currentUser
    @TMignore var rememberMe_ by rememberMe
    @TMignore var updatedAt_ by updatedAt

    companion object {
        val tms by lazy { Tms(Session::class) }
    }
}
