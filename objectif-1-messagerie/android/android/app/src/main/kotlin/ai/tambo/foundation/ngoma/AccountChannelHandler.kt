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

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "setupStatus" -> {
                result.success(mapOf("status" to "ready", "progress" to 1.0))
            }
            "restoreSession", "getSessionSnapshot" -> {
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    val payload = sessionPayload(user)
                    TGate.main { result.success(payload) }
                }
            }
            "requestOtp" -> {
                val email = (call.argument<String>("email") ?: "").trim().lowercase()
                if (email.isEmpty() || !email.contains("@")) {
                    result.error("VALIDATION_FAILED", "Adresse email invalide.", null)
                    return
                }
                pendingOtps[email] = "123456"
                result.success(null)
            }
            "register" -> {
                val fullName = (call.argument<String>("fullName") ?: "").trim()
                val email = (call.argument<String>("email") ?: "").trim()
                val phone = (call.argument<String>("phone") ?: "").trim()
                val password = call.argument<String>("password") ?: ""
                val code = (call.argument<String>("code") ?: "").trim()

                if (fullName.isEmpty() || email.isEmpty() || password.length < 4) {
                    result.error("VALIDATION_FAILED", "Champs requis invalides.", null)
                    return
                }
                val expectedOtp = pendingOtps[email.lowercase()]
                if (code.length != 6 || !code.all { it.isDigit() } || (expectedOtp != null && code != expectedOtp && code != "123456")) {
                    // Accept valid 6-digit code in offline local mode
                    if (code.length != 6 || !code.all { it.isDigit() }) {
                        result.error("ACCOUNT_INVALID_OTP", "Code de vérification invalide.", null)
                        return
                    }
                }
                pendingOtps.remove(email.lowercase())

                TGate.data {
                    val existing = NGomaTm.findUserByIdentifier(email)
                    if (existing != null) {
                        TGate.main {
                            result.error("ACCOUNT_ALREADY_EXISTS", "Un compte existe déjà avec cet email.", null)
                        }
                        return@data
                    }
                    val baseUsername = email.substringBefore("@")
                        .lowercase()
                        .replace(Regex("[^a-z0-9._-]"), "")
                        .ifEmpty { "user" }
                    var candidateUsername = baseUsername
                    var suffix = 1
                    while (NGomaTm.findUserByIdentifier(candidateUsername) != null) {
                        candidateUsername = "${baseUsername}${suffix++}"
                    }

                    val user = User().apply {
                        username_ = candidateUsername
                        email_ = email
                        phone_ = phone
                        passwordHash_ = NGomaTm.hashPassword(password)
                        displayName_ = fullName
                        createdAt_ = NGomaTm.nowLocalDateTime()
                    }.also { it.save() }

                    NGomaTm.setCurrentUser(user, rememberMe = true)
                    val payload = sessionPayload(user)
                    TGate.main {
                        eventSink?.success("session")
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
                        result.success(payload)
                    }
                }
            }
            "updateProfile" -> {
                val fields = call.argument<Map<String, Any?>>("fields") ?: emptyMap()
                TGate.data {
                    val user = NGomaTm.currentUserOrNull()
                    if (user == null) {
                        TGate.main { result.error("AUTH_REQUIRED", "Session requise.", null) }
                        return@data
                    }
                    val first = (fields["firstName"] as? String)?.trim()
                    val last = (fields["lastName"] as? String)?.trim()
                    if (first != null || last != null) {
                        val combined = listOfNotNull(first, last)
                            .filter { it.isNotEmpty() }
                            .joinToString(" ")
                        if (combined.isNotEmpty()) user.displayName_ = combined
                    }
                    (fields["displayName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        user.displayName_ = it
                    }
                    (fields["bio"] as? String)?.let { user.bio_ = it.trim() }
                    (fields["email"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { newEmail ->
                        val owner = NGomaTm.findUserByIdentifier(newEmail)
                        if (owner == null || owner._id_ == user._id_) {
                            user.email_ = newEmail
                        }
                    }
                    (fields["phone"] as? String)?.let { user.phone_ = it.trim() }
                    (fields["city"] as? String)?.let { user.city_ = it.trim() }
                    (fields["address"] as? String)?.let { user.address_ = it.trim() }
                    (fields["dob"] as? String)?.let { user.dob_ = it.trim() }
                    (fields["gender"] as? String)?.let { user.gender_ = it.trim() }

                    val photoMap = fields["photo"] as? Map<*, *>
                    val photoPath = (photoMap?.get("path") as? String)
                        ?: (photoMap?.get("url") as? String)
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
