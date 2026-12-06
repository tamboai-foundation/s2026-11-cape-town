package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.BoolField
import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Comment : TModel<Comment>() {

    var content = TextField().default("")
    var publication = ModelField(Publication::class)
    var author = ModelField(User::class)
    var parentComment = ModelField(Comment::class).nullable()
    var edited = BoolField().default(false)
    var deleted = BoolField().default(false)
    var createdAt = TimeField()

    @TMignore var content_ by content
    @TMignore var publication_ by publication
    @TMignore var author_ by author
    @TMignore var parentComment_ by parentComment
    @TMignore var edited_ by edited
    @TMignore var deleted_ by deleted
    @TMignore var createdAt_ by createdAt

    companion object {
        val tms by lazy { Tms(Comment::class) }
    }
}
