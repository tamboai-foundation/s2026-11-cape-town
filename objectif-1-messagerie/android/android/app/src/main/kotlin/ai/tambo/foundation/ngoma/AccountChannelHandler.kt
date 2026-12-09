package ai.tambo.foundation.ngoma

import ai.tambo.foundation.ngoma.models.User
import ai.tambo.tmodeler.ms.ext.update
import ai.tambo.tmodeler.scheduler.TGate
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class AccountChannelHandler(messenger: BinaryMessenger) :
    MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler {

    private val channel = MethodChannel(messenger, "com.ngoma/account")
    private val events = EventChannel(messenger, "com.ngoma/account/events")
    private val setupChannel = MethodChannel(messenger, "com.ngoma/setup")

    @Volatile
    private var eventSink: EventChannel.EventSink? = null
    @Volatile
    var onAccountMutated: (() -> Unit)? = null
    private val pendingOtps = ConcurrentHashMap<String, String>()

    init {
        channel.setMethodCallHandler(this)
        events.setStreamHandler(this)
        setupChannel.setMethodCallHandler { call, result ->
            when (call.method) {
                "start", "status" -> result.success(
                    mapOf("status" to "ready", "progress" to 1.0)
                )
                else -> result.notImplemented()
            }
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    fun emitSessionChanged() {
        TGate.main {
            eventSink?.success("session")
        }
    }

    private fun emitSessionAndNotifySocial() {
        TGate.main {
            eventSink?.success("session")
            onAccountMutated?.invoke()
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "setupStatus" -> {
                result.success(mapOf("status" to "ready", "progress" to 1.0))
            }
            "restoreSession" -> {
                TGate.data {
                    val user = NGomaTm.currentUserOrNull(forRestore = true)
                    val payload = sessionPayload(user)
                    TGate.main { result.success(payload) }
                }
            }
            "getSessionSnapshot" -> {
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    val payload = sessionPayload(user)
                    TGate.main { result.success(payload) }
                }
            }
            "getCurrentUser", "getProfile" -> {
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    if (call.method == "getProfile" && user == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val payload = user?.let { userMap(it) }
                    TGate.main { result.success(payload) }
                }
            }
            "requestOtp" -> {
                val email = (call.argument<String>("email") ?: "").trim().lowercase()
                if (!NGomaTm.isValidEmail(email)) {
                    result.error("VALIDATION_FAILED", "Adresse email invalide.", null)
                    return
                }
                pendingOtps[email] = "123456"
                result.success(null)
            }
            "register", "signUp" -> {
                val fullName = (
                    call.argument<String>("fullName")
                        ?: call.argument<String>("displayName")
                        ?: ""
                    ).trim()
                val email = (call.argument<String>("email") ?: "").trim()
                val requestedUsername = (call.argument<String>("username") ?: "").trim()
                val phone = (call.argument<String>("phone") ?: "").trim()
                val bio = (call.argument<String>("bio") ?: "").trim()
                val city = (call.argument<String>("city") ?: "").trim()
                val password = call.argument<String>("password") ?: ""
                val code = (call.argument<String>("code") ?: "").trim()

                if (fullName.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Le nom complet est requis.", null)
                    return
                }
                if (!NGomaTm.isValidEmail(email)) {
                    result.error("VALIDATION_FAILED", "Adresse email invalide.", null)
                    return
                }
                if (password.length < 4) {
                    result.error("VALIDATION_FAILED", "Le mot de passe doit contenir au moins 4 caractères.", null)
                    return
                }
                if (call.method == "register") {
                    val expectedOtp = pendingOtps[email.lowercase()]
                    val validDigits = code.length == 6 && code.all { it.isDigit() }
                    val matchesExpected = expectedOtp == null || code == expectedOtp
                    if (!validDigits || !matchesExpected) {
                        result.error("ACCOUNT_INVALID_OTP", "Code de vérification invalide.", null)
                        return
                    }
                    pendingOtps.remove(email.lowercase())
                }

                TGate.data {
                    if (NGomaTm.findUserByIdentifier(email) != null) {
                        TGate.main {
                            result.error("ACCOUNT_ALREADY_EXISTS", "Un compte existe déjà avec cet email.", null)
                        }
                        return@data
                    }
                    if (requestedUsername.isNotEmpty() && NGomaTm.findUserByIdentifier(requestedUsername) != null) {
                        TGate.main {
                            result.error("ACCOUNT_ALREADY_EXISTS", "Ce nom d'utilisateur est déjà utilisé.", null)
                        }
                        return@data
                    }
                    if (phone.isNotEmpty() && NGomaTm.findUserByIdentifier(phone) != null) {
                        TGate.main {
                            result.error("ACCOUNT_ALREADY_EXISTS", "Un compte existe déjà avec ce numéro.", null)
                        }
                        return@data
                    }
                    val baseUsername = if (requestedUsername.isNotEmpty()) {
                        requestedUsername.lowercase().replace(Regex("[^a-z0-9._-]"), "").ifEmpty { "user" }
                    } else {
                        email.substringBefore("@")
                            .lowercase()
                            .replace(Regex("[^a-z0-9._-]"), "")
                            .ifEmpty { "user" }
                    }
                    var candidateUsername = baseUsername
                    var suffix = 1
                    while (NGomaTm.findUserByIdentifier(candidateUsername) != null) {
                        candidateUsername = "${baseUsername}${suffix++}"
                    }

                    val user = User().apply {
                        username_ = candidateUsername
                        email_ = email
                        phone_ = phone
                        bio_ = bio
                        city_ = city
                        passwordHash_ = NGomaTm.hashPassword(password)
                        displayName_ = fullName
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    NGomaTm.setCurrentUser(user, rememberMe = true)
                    val payload = sessionPayload(user)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "login" -> {
                val identifier = (call.argument<String>("identifier") ?: "").trim()
                val password = call.argument<String>("password") ?: ""
                val rememberMe = call.argument<Boolean>("rememberMe") ?: true

                if (identifier.isEmpty() || password.isEmpty()) {
                    result.error("VALIDATION_FAILED", "Identifiant et mot de passe requis.", null)
                    return
                }

                TGate.data {
                    val user = NGomaTm.findUserByIdentifier(identifier)
                    if (user == null || !NGomaTm.verifyPassword(password, user.passwordHash_)) {
                        TGate.main {
                            result.error("ACCOUNT_INVALID_CREDENTIALS", "Identifiant ou mot de passe incorrect.", null)
                        }
                        return@data
                    }
                    NGomaTm.setCurrentUser(user, rememberMe = rememberMe)
                    val payload = sessionPayload(user)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "socialLogin" -> {
                val provider = (call.argument<String>("provider") ?: "demo").trim()
                TGate.data {
                    val email = "demo@ngoma.app"
                    val user = NGomaTm.findUserByIdentifier(email) ?: User().apply {
                        username_ = "demo_$provider"
                        email_ = email
                        passwordHash_ = NGomaTm.hashPassword("ngoma123")
                        displayName_ = "Demo NGoma"
                        bio_ = "Compte NGoma ($provider)"
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }
                    NGomaTm.setCurrentUser(user, rememberMe = true)
                    val payload = sessionPayload(user)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "logout" -> {
                TGate.data {
                    NGomaTm.setCurrentUser(null)
                    val payload = sessionPayload(null)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "updateProfile" -> {
                val fields = call.argument<Map<String, Any?>>("fields") ?: emptyMap()
                val explicitUserId = (call.argument<Number>("userId")?.toLong())
                    ?: (fields["id"] as? Number)?.toLong()
                    ?: (fields["userId"] as? Number)?.toLong()
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    if (user == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    if (explicitUserId != null && explicitUserId != user._id_) {
                        TGate.main {
                            result.error("FORBIDDEN", "Vous ne pouvez modifier que votre propre profil.", null)
                        }
                        return@data
                    }
                    val hasFirstOrLast = fields.containsKey("firstName") || fields.containsKey("lastName")
                    val first = (fields["firstName"] as? String)?.trim()
                    val last = (fields["lastName"] as? String)?.trim()
                    if (hasFirstOrLast) {
                        val combined = listOfNotNull(first, last)
                            .filter { it.isNotEmpty() }
                            .joinToString(" ")
                        if (combined.isEmpty() && !fields.containsKey("displayName")) {
                            TGate.main {
                                result.error("VALIDATION_FAILED", "Le nom ne peut pas être vide.", null)
                            }
                            return@data
                        }
                        if (combined.isNotEmpty()) user.displayName_ = combined
                    }
                    if (fields.containsKey("displayName")) {
                        val nextDisplay = (fields["displayName"] as? String)?.trim() ?: ""
                        if (nextDisplay.isEmpty()) {
                            TGate.main {
                                result.error("VALIDATION_FAILED", "Le nom ne peut pas être vide.", null)
                            }
                            return@data
                        }
                        user.displayName_ = nextDisplay
                    }
                    (fields["bio"] as? String)?.let { user.bio_ = it.trim() }
                    if (fields.containsKey("email")) {
                        val newEmail = (fields["email"] as? String)?.trim() ?: ""
                        if (newEmail.isEmpty() || !NGomaTm.isValidEmail(newEmail)) {
                            TGate.main {
                                result.error("VALIDATION_FAILED", "Adresse email invalide.", null)
                            }
                            return@data
                        }
                        val owner = NGomaTm.findUserByIdentifier(newEmail)
                        if (owner != null && owner._id_ != user._id_) {
                            TGate.main {
                                result.error("ACCOUNT_ALREADY_EXISTS", "Cet email est déjà utilisé par un autre compte.", null)
                            }
                            return@data
                        }
                        user.email_ = newEmail
                    }
                    if (fields.containsKey("username")) {
                        val newUsername = (fields["username"] as? String)?.trim() ?: ""
                        if (newUsername.isEmpty()) {
                            TGate.main {
                                result.error("VALIDATION_FAILED", "Le nom d'utilisateur ne peut pas être vide.", null)
                            }
                            return@data
                        }
                        val owner = NGomaTm.findUserByIdentifier(newUsername)
                        if (owner != null && owner._id_ != user._id_) {
                            TGate.main {
                                result.error("ACCOUNT_ALREADY_EXISTS", "Ce nom d'utilisateur est déjà utilisé.", null)
                            }
                            return@data
                        }
                        user.username_ = newUsername
                    }
                    if (fields.containsKey("phone")) {
                        val newPhone = (fields["phone"] as? String)?.trim() ?: ""
                        if (newPhone.isNotEmpty()) {
                            val owner = NGomaTm.findUserByIdentifier(newPhone)
                            if (owner != null && owner._id_ != user._id_) {
                                TGate.main {
                                    result.error("ACCOUNT_ALREADY_EXISTS", "Ce numéro est déjà utilisé.", null)
                                }
                                return@data
                            }
                        }
                        user.phone_ = newPhone
                    }
                    (fields["city"] as? String)?.let { user.city_ = it.trim() }
                    (fields["address"] as? String)?.let { user.address_ = it.trim() }
                    (fields["dob"] as? String)?.let { user.dob_ = it.trim() }
                    (fields["gender"] as? String)?.let { user.gender_ = it.trim() }

                    val photoMap = fields["photo"] as? Map<*, *>
                    val photoPath = ((photoMap?.get("path") as? String)
                        ?: (photoMap?.get("url") as? String)
                        ?: (fields["avatarPath"] as? String))?.trim()
                    if (!photoPath.isNullOrBlank()) {
                        user.avatarPath_ = photoPath
                        if (File(photoPath).exists()) {
                            NGomaTm.setAvatarFile(user, photoPath)
                        }
                    }
                    user.update()
                    val payload = sessionPayload(user)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "deleteAccount" -> {
                val explicitUserId = (call.argument<Number>("userId")?.toLong())
                    ?: (call.argument<Number>("id")?.toLong())
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    if (user == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    if (explicitUserId != null && explicitUserId != user._id_) {
                        TGate.main {
                            result.error("FORBIDDEN", "Vous ne pouvez supprimer que votre propre compte.", null)
                        }
                        return@data
                    }
                    NGomaTm.deleteUserCascade(user)
                    val payload = sessionPayload(null)
                    TGate.main {
                        eventSink?.success("session")
                        onAccountMutated?.invoke()
                        result.success(payload)
                    }
                }
            }
            "getProfessionalSpaces" -> result.success(emptyList<Map<String, Any?>>())
            "activateService", "setServiceRole", "deactivateService", "updateServiceData", "submitKyc" -> {
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    val payload = sessionPayload(user)
                    TGate.main { result.success(payload) }
                }
            }
            "loadAddresses", "loadMoreAddresses" -> {
                result.success(mapOf("items" to emptyList<Map<String, Any?>>(), "hasMore" to false))
            }
            "saveAddress", "removeAddress", "markAddressUsed" -> {
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    companion object {
        private val actions = listOf(
            "explore",
            "message",
            "save",
            "pay",
            "manageAccount",
            "manageService"
        )

        fun sessionPayload(user: User?): Map<String, Any?> {
            val authenticated = user != null
            val access = actions.map { action ->
                val allowed = authenticated || action == "explore"
                mapOf(
                    "action" to action,
                    "allowed" to allowed,
                    "blocker" to if (allowed) "none" else "authentication",
                    "resolutionRoute" to if (allowed) null else "/auth"
                )
            }
            return mapOf(
                "status" to if (authenticated) "authenticated" else "guest",
                "user" to user?.let { userMap(it) },
                "destination" to if (authenticated) "/hub" else "/auth",
                "access" to access
            )
        }

        fun userMap(user: User): Map<String, Any?> {
            val parts = user.displayName_.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val firstName = parts.firstOrNull() ?: user.username_.ifEmpty { "NGoma" }
            val lastName = parts.drop(1).joinToString(" ")
            return mapOf(
                "id" to user._id_.toInt(),
                "firstName" to firstName,
                "lastName" to lastName,
                "email" to user.email_,
                "phone" to user.phone_,
                "city" to user.city_,
                "address" to user.address_,
                "dob" to user.dob_,
                "gender" to user.gender_,
                "profilePhotoUrl" to user.avatarPath_.ifEmpty { null },
                "kycStatus" to "verified",
                "preferredLanguage" to "fr",
                "activeServices" to listOf(
                    "go", "shop", "events", "love", "stay",
                    "scanner", "activity", "account", "wallet", "hub"
                )
            )
        }
    }
}
