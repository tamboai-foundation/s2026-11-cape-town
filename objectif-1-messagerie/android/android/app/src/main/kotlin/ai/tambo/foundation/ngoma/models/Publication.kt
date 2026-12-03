package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.ModelField
import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.field.media.FileField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class Publication : TModel<Publication>() {

    var caption = TextField().default("")
    var media = FileField().nullable()
    var author = ModelField(User::class)
    var createdAt = TimeField()

    @TMignore var caption_ by caption
    @TMignore var media_ by media
    @TMignore var author_ by author
    @TMignore var createdAt_ by createdAt

    companion object {
        val tms by lazy { Tms(Publication::class) }
    }
}
