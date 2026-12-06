package ai.tambo.foundation.ngoma.models

import ai.tambo.tmodeler.field.advanced.TimeField
import ai.tambo.tmodeler.field.common.TextField
import ai.tambo.tmodeler.field.media.ImageField
import ai.tambo.tmodeler.model.TMignore
import ai.tambo.tmodeler.model.TModel
import ai.tambo.tmodeler.ms.Tms

class User : TModel<User>() {

    var username = TextField().unique().default("")
    var email = TextField().unique().default("")
    var passwordHash = TextField().default("")
    var displayName = TextField().default("")
    var bio = TextField().default("")
    var phone = TextField().default("")
    var city = TextField().default("")
    var address = TextField().default("")
    var dob = TextField().default("")
    var gender = TextField().default("")
    var avatar = ImageField().nullable()
    var avatarPath = TextField().default("")
    var createdAt = TimeField()

    @TMignore var username_ by username
    @TMignore var email_ by email
    @TMignore var passwordHash_ by passwordHash
    @TMignore var displayName_ by displayName
    @TMignore var bio_ by bio
    @TMignore var phone_ by phone
    @TMignore var city_ by city
    @TMignore var address_ by address
    @TMignore var dob_ by dob
    @TMignore var gender_ by gender
    @TMignore var avatar_ by avatar
    @TMignore var avatarPath_ by avatarPath
    @TMignore var createdAt_ by createdAt

    companion object {
        val tms by lazy { Tms(User::class) }
    }
}
