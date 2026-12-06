package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.BoolField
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
    var mediaPath = TextField().default("")
    var author = ModelField(User::class)
    var edited = BoolField().default(false)
    var createdAt = TimeField()

    @TMignore var caption_ by caption
    @TMignore var media_ by media
    @TMignore var mediaPath_ by mediaPath
    @TMignore var author_ by author
    @TMignore var edited_ by edited
    @TMignore var createdAt_ by createdAt

    companion object {
        val tms by lazy { Tms(Publication::class) }
    }
}
