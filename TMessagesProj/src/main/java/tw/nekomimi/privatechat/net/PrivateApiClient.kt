package tw.nekomimi.privatechat.net

import com.google.gson.Gson
import org.telegram.messenger.FileLog
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import tw.nekomimi.privatechat.MygramE2ee
import tw.nekomimi.privatechat.MygramTls
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Nekogram Private Protocol (NP/1) client. Depends only on OkHttp + Gson. */
data class PrivateUser(
    val id: Long = 0,
    val username: String = "",
    val email: String? = null,
    val phone: String? = null,
    val birthday: String? = null,
    val displayName: String = "",
    val bio: String = "",
    val isAdmin: Boolean = false,
    val isSuperAdmin: Boolean = false,
    val createdAt: Long = 0,
    val lastSeenAt: Long? = null,
    val avatarMediaId: Long? = null
) {
    @JvmField var publicKey: String = ""
}

data class PrivateMedia(
    val id: Long = 0,
    val filename: String = "",
    val mime: String = "",
    val size: Long = 0,
    val url: String = "",
    val width: Long = 0,
    val height: Long = 0,
    val duration: Long = 0
) {
    @JvmField var encrypted: Boolean = false
}

data class PrivateMessageVersion(
    val version: Int = 0,
    val text: String = "",
    val editorId: Long? = null,
    val createdAt: Long = 0
) {
    @JvmField var publicKey: String = ""
}

data class PrivateReaction(
    val reaction: String = "",
    val count: Int = 0,
    val userIds: List<Long>? = emptyList()
)

data class PrivateMessage(
    val id: Long = 0,
    val chatId: Long = 0,
    val senderId: Long = 0,
    val sender: PrivateUser? = null,
    val type: String = "text",
    val text: String? = null,
    val media: PrivateMedia? = null,
    val videoMediaId: Long? = null,
    val videoMedia: PrivateMedia? = null,
    val replyToId: Long? = null,
    val groupedId: Long? = null,
    val clientMsgId: String? = null,
    val createdAt: Long = 0,
    val ttlSeconds: Long? = null,
    val ttlPeriod: Long? = null,
    val expiresAt: Long? = null,
    val editedAt: Long? = null,
    val deletedAt: Long? = null,
    val deletedBy: Long? = null,
    val isDeleted: Boolean = false,
    val version: Int = 1,
    val versions: List<PrivateMessageVersion>? = null,
    val originalText: String? = null,
    val pinned: Boolean = false,
    val pinnedAt: Long? = null,
    val reactions: List<PrivateReaction>? = emptyList()
)

data class PrivateChat(
    val id: Long = 0,
    val kind: String = "dm",
    val title: String = "",
    val username: String? = null,
    val about: String = "",
    val ownerId: Long = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val ttlPeriod: Long = 0,
    val memberCount: Int = 0,
    val myRole: String? = null,
    val lastReadId: Long = 0,
    val peerLastReadId: Long = 0,
    val peerLastReadAt: Long = 0,
    val unreadCount: Int = 0,
    val lastMessage: PrivateMessage? = null,
    val peer: PrivateUser? = null
)

data class PrivateChatMember(
    val user: PrivateUser = PrivateUser(),
    val role: String = "member",
    val joinedAt: Long = 0,
    val lastReadId: Long = 0
)

data class PrivateChatDetail(
    val chat: PrivateChat = PrivateChat(),
    val members: List<PrivateChatMember> = emptyList()
)

data class PrivateHistory(
    val messages: List<PrivateMessage> = emptyList(),
    val hasMore: Boolean = false,
    val total: Long = 0
)

data class PrivateAuthResult(val user: PrivateUser, val token: String)

data class PrivateAuditConfig(
    val adminViewDeleted: Boolean = true,
    val adminViewDm: Boolean = true,
    val adminViewGroupChats: Boolean = true,
    val deleteKeepOriginal: Boolean = true,
    val editHistoryPublic: Boolean = false,
    val updatedAt: Long = 0
)

data class PrivateAdminChat(
    val id: Long = 0,
    val kind: String = "dm",
    val title: String = "",
    val username: String? = null,
    val about: String = "",
    val ownerId: Long = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val memberCount: Int = 0,
    val myRole: String? = null,
    val messageCount: Int = 0,
    val deletedCount: Int = 0,
    val members: List<PrivateUser>? = null,
    val peer: PrivateUser? = null,
    val lastMessage: PrivateMessage? = null
)

data class PrivateAdminChatsResult(
    val chats: List<PrivateAdminChat> = emptyList(),
    val config: PrivateAuditConfig? = null
)

data class PrivateAdminMessagesResult(
    val chat: PrivateChat? = null,
    val messages: List<PrivateMessage> = emptyList(),
    val config: PrivateAuditConfig? = null
)

data class PrivateAuditLog(
    val id: Long = 0,
    val actorId: Long? = null,
    val actorUsername: String? = null,
    val action: String = "",
    val detail: String = "",
    val createdAt: Long = 0
)

data class PrivateAdminStats(
    val users: Int = 0,
    val chats: Int = 0,
    val messages: Int = 0,
    val deletedMessages: Int = 0,
    val media: Int = 0,
    val auditConfig: PrivateAuditConfig? = null,
    val time: Long = 0
)

class PrivateApiException(val status: Int, message: String) : IOException(message)

class PrivateApiClient @JvmOverloads constructor(
    baseUrl: String,
    var token: String? = null,
    private val http: OkHttpClient = sharedHttp()
) {
    private val root: String = baseUrl.trimEnd('/')
    val baseUrl: String get() = root
    private val api: String = "$root/api/v1"
    private val gson = Gson()
    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var keyUploaded: Boolean = false

    @Volatile
    private var socketGeneration: Long = 0L

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private val SHARED_HTTP: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { defaultHttp() }

        @JvmStatic
        fun sharedHttp(): OkHttpClient = SHARED_HTTP

        fun defaultHttp(): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(300, TimeUnit.SECONDS)
                .writeTimeout(600, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            MygramTls.applyTo(builder)
            return builder.build()
        }
    }

    // ---------- auth ----------
    @JvmOverloads
    fun register(username: String, password: String, displayName: String? = null, inviteCode: String? = null, email: String? = null, phone: String? = null): PrivateAuthResult {
        val body = mutableMapOf<String, Any>("username" to username, "password" to password)
        if (!displayName.isNullOrEmpty()) body["displayName"] = displayName
        if (!inviteCode.isNullOrEmpty()) body["inviteCode"] = inviteCode
        if (!email.isNullOrEmpty()) body["email"] = email
        if (!phone.isNullOrEmpty()) body["phone"] = phone
        val result = call("POST", "/auth/register", body, PrivateAuthResult::class.java)
        token = result.token
        return result
    }

    fun login(identifier: String, password: String): PrivateAuthResult {
        val result = call("POST", "/auth/login", mapOf("identifier" to identifier, "password" to password), PrivateAuthResult::class.java)
        token = result.token
        return result
    }

    fun me(): PrivateUser {
        ensureKeyUploaded()
        return call("GET", "/users/me", null, PrivateUser::class.java)
    }

    @JvmOverloads
    fun updateMe(
        displayName: String? = null,
        bio: String? = null,
        avatarMediaId: Long? = null,
        username: String? = null,
        email: String? = null,
        phone: String? = null,
        birthday: String? = null
    ): PrivateUser {
        val body = mutableMapOf<String, Any>()
        if (displayName != null) body["displayName"] = displayName
        if (bio != null) body["bio"] = bio
        if (avatarMediaId != null) body["avatarMediaId"] = avatarMediaId
        if (username != null) body["username"] = username
        if (email != null) body["email"] = email
        if (phone != null) body["phone"] = phone
        if (birthday != null) body["birthday"] = birthday
        return call("PATCH", "/users/me", body, PrivateUser::class.java)
    }

    fun updatePhone(phone: String): PrivateUser = updateMe(phone = phone)
    fun updateEmail(email: String): PrivateUser = updateMe(email = email)
    fun updateUsername(username: String): PrivateUser = updateMe(username = username)
    fun updateBirthday(birthday: String): PrivateUser = updateMe(birthday = birthday)

    fun getUser(userId: Long): PrivateUser = call("GET", "/users/$userId", null, PrivateUser::class.java)

    fun searchUsers(q: String): List<PrivateUser> {
        val encoded = URLEncoder.encode(q, "UTF-8")
        val node = call("GET", "/users/search?q=$encoded", null, JsonObject::class.java)
        return node.getAsJsonArray("users").map { gson.fromJson(it, PrivateUser::class.java) }
    }

    // ---------- chats ----------
    fun listChats(): List<PrivateChat> {
        val node = call("GET", "/chats", null, JsonObject::class.java)
        return node.getAsJsonArray("chats").map { gson.fromJson(it, PrivateChat::class.java) }
    }

    fun createDm(userId: Long): PrivateChat {
        val node = call("POST", "/chats", mapOf("kind" to "dm", "userId" to userId), JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    fun createGroup(title: String, memberIds: List<Long>): PrivateChat {
        val node = call("POST", "/chats", mapOf("kind" to "group", "title" to title, "memberIds" to memberIds), JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    fun getChatDetail(chatId: Long): PrivateChatDetail =
        call("GET", "/chats/$chatId", null, PrivateChatDetail::class.java)

    fun updateChat(chatId: Long, title: String? = null, about: String? = null, username: String? = null): PrivateChat {
        val body = mutableMapOf<String, Any>()
        if (title != null) body["title"] = title
        if (about != null) body["about"] = about
        if (username != null) body["username"] = username
        val node = call("PATCH", "/chats/$chatId", body, JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    fun deleteChat(chatId: Long) {
        call("DELETE", "/chats/$chatId", null, JsonObject::class.java)
    }

    fun setAdmin(chatId: Long, userId: Long, admin: Boolean) {
        call("POST", "/chats/$chatId/admins/$userId", mapOf("admin" to admin), JsonObject::class.java)
    }

    fun searchChannels(q: String): List<PrivateChat> {
        val encoded = URLEncoder.encode(q, "UTF-8")
        val node = call("GET", "/channels/search?q=$encoded", null, JsonObject::class.java)
        return node.getAsJsonArray("chats").map { gson.fromJson(it, PrivateChat::class.java) }
    }

    fun addMembers(chatId: Long, userIds: List<Long>) {
        call("POST", "/chats/$chatId/members", mapOf("userIds" to userIds), JsonObject::class.java)
    }

    fun removeMember(chatId: Long, userId: Long) {
        call("DELETE", "/chats/$chatId/members/$userId", null, JsonObject::class.java)
    }

    fun createChannel(title: String, username: String, about: String = ""): PrivateChat {
        val body = mutableMapOf<String, Any>("kind" to "channel", "title" to title, "about" to about)
        if (username.isNotEmpty()) body["username"] = username
        val node = call("POST", "/chats", body, JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    fun joinChannel(username: String): PrivateChat {
        val node = call("POST", "/channels/join", mapOf("username" to username), JsonObject::class.java)
        val chat = node.get("chat")
        if (chat != null && !chat.isJsonNull) {
            return gson.fromJson(chat, PrivateChat::class.java)
        }
        return listChats().firstOrNull { it.username != null && it.username.equals(username, true) }
            ?: throw PrivateApiException(404, "channel not found after join")
    }

    // ---------- messages ----------
    fun getMessages(chatId: Long, beforeId: Long? = null, limit: Int = 50): PrivateHistory {
        val q = StringBuilder("/chats/$chatId/messages?limit=$limit")
        if (beforeId != null) q.append("&beforeId=$beforeId")
        return call("GET", q.toString(), null, PrivateHistory::class.java)
    }

    fun getHistory(chatId: Long, offsetId: Long, addOffset: Int, limit: Int): PrivateHistory {
        val q = "/chats/$chatId/messages?limit=$limit&offsetId=$offsetId&addOffset=$addOffset"
        return call("GET", q, null, PrivateHistory::class.java)
    }

    fun sendMessage(chatId: Long, text: String, clientMsgId: String? = null, replyToId: Long? = null, groupedId: Long? = null): PrivateMessage {
        ensureKeyUploaded()
        val body = mutableMapOf<String, Any>("text" to encryptForChat(chatId, text, null))
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        if (replyToId != null) body["replyToId"] = replyToId
        if (groupedId != null && groupedId != 0L) body["groupedId"] = groupedId
        return call("POST", "/chats/$chatId/messages", body, PrivateMessage::class.java)
    }

    fun sendMediaMessage(chatId: Long, mediaId: Long, type: String, text: String = "", clientMsgId: String? = null, replyToId: Long? = null, groupedId: Long? = null, videoMediaId: Long? = null): PrivateMessage {
        ensureKeyUploaded()
        val mediaKey = MygramE2ee.getMediaKey(mediaId).ifEmpty { null }
        val videoKey = videoMediaId?.let { MygramE2ee.getMediaKey(it).ifEmpty { null } }
        val body = mutableMapOf<String, Any>("mediaId" to mediaId, "type" to type, "text" to encryptForChat(chatId, text, mediaKey, videoKey))
        if (videoMediaId != null && videoMediaId > 0L) body["videoMediaId"] = videoMediaId
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        if (replyToId != null) body["replyToId"] = replyToId
        if (groupedId != null && groupedId != 0L) body["groupedId"] = groupedId
        return call("POST", "/chats/$chatId/messages", body, PrivateMessage::class.java)
    }

    fun getMessage(messageId: Long): PrivateMessage =
        call("GET", "/messages/$messageId", null, PrivateMessage::class.java)

    fun editMessage(messageId: Long, text: String): PrivateMessage {
        val current = getMessage(messageId)
        return call("PATCH", "/messages/$messageId", mapOf("text" to encryptForChat(current.chatId, text, null)), PrivateMessage::class.java)
    }

    fun deleteMessage(messageId: Long) {
        call("DELETE", "/messages/$messageId", null, JsonObject::class.java)
    }

    fun setMessageReaction(messageId: Long, reaction: String?): PrivateMessage =
        call("PUT", "/messages/$messageId/reaction", mapOf("reaction" to (reaction ?: "")), PrivateMessage::class.java)

    fun setMessagePinned(messageId: Long, pinned: Boolean): PrivateMessage =
        call("PUT", "/messages/$messageId/pin", mapOf("pinned" to pinned), PrivateMessage::class.java)

    fun getVersions(messageId: Long): List<PrivateMessageVersion> {
        val node = call("GET", "/messages/$messageId/versions", null, JsonObject::class.java)
        return node.getAsJsonArray("versions").map { gson.fromJson(it, PrivateMessageVersion::class.java) }
    }

    fun setChatTtl(chatId: Long, period: Long): PrivateChat =
        call("POST", "/chats/$chatId/ttl", mapOf("period" to period), PrivateChat::class.java)

    fun markRead(chatId: Long, lastReadId: Long? = null) {
        val body = mutableMapOf<String, Any>()
        if (lastReadId != null) body["lastReadId"] = lastReadId
        call("POST", "/chats/$chatId/read", body, JsonObject::class.java)
    }

    // ---------- media ----------
    @JvmOverloads
    fun uploadMedia(bytes: ByteArray, mime: String, filename: String, width: Int = 0, height: Int = 0, duration: Int = 0): PrivateMedia =
        uploadMedia(bytes, mime, filename, width, height, duration, true)

    fun uploadMedia(bytes: ByteArray, mime: String, filename: String, width: Int, height: Int, duration: Int, encrypt: Boolean): PrivateMedia {
        val encoded = URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
        val builder = Request.Builder()
            .url("$api/media")
            .header("Authorization", authHeader())
            .header("X-File-Name", encoded)
        if (width > 0) builder.header("X-Media-Width", width.toString())
        if (height > 0) builder.header("X-Media-Height", height.toString())
        if (duration > 0) builder.header("X-Media-Duration", duration.toString())
        val enc = if (encrypt) MygramE2ee.encryptMedia(bytes) else null
        if (enc != null) builder.header("X-Mygram-E2EE", "1")
        val req = builder
            .post((enc?.data ?: bytes).toRequestBody(mime.toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw errorFrom(resp)
            val media = gson.fromJson(resp.body!!.string(), PrivateMedia::class.java)
            if (enc != null && media.id > 0) MygramE2ee.storeMediaKey(media.id, enc.key)
            return media
        }
    }

    fun mediaUrl(media: PrivateMedia): String {
        if (media.url.startsWith("http")) return media.url
        return root + media.url
    }

    fun downloadMedia(media: PrivateMedia): ByteArray {
        val req = Request.Builder().url(mediaUrl(media)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw errorFrom(resp)
            return MygramE2ee.decryptMedia(media.id, resp.body?.bytes() ?: ByteArray(0))
        }
    }

    fun downloadMediaById(mediaId: Long): ByteArray {
        val req = Request.Builder().url("$api/media/$mediaId").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw errorFrom(resp)
            return MygramE2ee.decryptMedia(mediaId, resp.body?.bytes() ?: ByteArray(0))
        }
    }

    // ---------- admin ----------
    fun getAuditConfig(): PrivateAuditConfig =
        call("GET", "/admin/audit/config", null, PrivateAuditConfig::class.java)

    fun updateAuditConfig(cfg: PrivateAuditConfig): PrivateAuditConfig =
        call(
            "PUT", "/admin/audit/config",
            mapOf(
                "adminViewDeleted" to cfg.adminViewDeleted,
                "adminViewDm" to cfg.adminViewDm,
                "adminViewGroupChats" to cfg.adminViewGroupChats,
                "deleteKeepOriginal" to cfg.deleteKeepOriginal,
                "editHistoryPublic" to cfg.editHistoryPublic
            ),
            PrivateAuditConfig::class.java
        )

    fun adminChats(): PrivateAdminChatsResult =
        call("GET", "/admin/audit/chats", null, PrivateAdminChatsResult::class.java)

    fun adminMessages(chatId: Long, beforeId: Long? = null, limit: Int = 200): PrivateAdminMessagesResult {
        val q = StringBuilder("/admin/audit/chats/$chatId/messages?limit=$limit")
        if (beforeId != null) q.append("&beforeId=$beforeId")
        return call("GET", q.toString(), null, PrivateAdminMessagesResult::class.java)
    }

    fun adminLogs(limit: Int = 200): List<PrivateAuditLog> {
        val node = call("GET", "/admin/audit/logs?limit=$limit", null, JsonObject::class.java)
        return node.getAsJsonArray("logs").map { gson.fromJson(it, PrivateAuditLog::class.java) }
    }

    fun adminUsers(): List<PrivateUser> {
        val node = call("GET", "/admin/users", null, JsonObject::class.java)
        return node.getAsJsonArray("users").map { gson.fromJson(it, PrivateUser::class.java) }
    }

    fun adminStats(): PrivateAdminStats =
        call("GET", "/admin/stats", null, PrivateAdminStats::class.java)

    // ---------- cloud config storage ----------
    fun cloudGet(key: String): String? {
        val node = call("GET", "/cloud/" + URLEncoder.encode(key, "UTF-8"), null, JsonObject::class.java)
        val v = node.get("value")
        return if (v == null || v.isJsonNull) null else v.asString
    }

    fun cloudSet(key: String, value: String) {
        call("PUT", "/cloud/" + URLEncoder.encode(key, "UTF-8"), mapOf("value" to value), JsonObject::class.java)
    }

    fun cloudDelete(key: String) {
        call("DELETE", "/cloud/" + URLEncoder.encode(key, "UTF-8"), null, JsonObject::class.java)
    }

    fun cloudKeys(): List<String> {
        val node = call("GET", "/cloud", null, JsonObject::class.java)
        val out = ArrayList<String>()
        val arr = node.getAsJsonArray("keys")
        if (arr != null) for (e in arr) out.add(e.asString)
        return out
    }

    // ---------- end-to-end encryption helpers ----------
    private fun uploadKey(pub: String) {
        if (pub.isEmpty()) return
        call("PUT", "/keys", mapOf("publicKey" to pub), JsonObject::class.java)
        keyUploaded = true
    }

    private fun ensureKeyUploaded() {
        if (keyUploaded) return
        try {
            uploadKey(MygramE2ee.publicKey())
        } catch (e: Exception) {
            FileLog.e("MygramE2ee key upload failed: " + e.message)
        }
    }

    /**
     * After login/register, restore the password-encrypted device identity backup if this is a
     * fresh install, otherwise back up the existing local identity, then upload the public key.
     * Must be called on a background thread before the authenticated UI starts fetching messages.
     */
    fun prepareE2eeAfterAuth(uid: Long, password: String) {
        if (uid <= 0L || password.isNullOrEmpty()) return
        try {
            var hasLocal = MygramE2ee.hasLocalIdentity(uid)
            if (!hasLocal) {
                var backup: String? = null
                try {
                    backup = cloudGet(MygramE2ee.BACKUP_CLOUD_KEY)
                } catch (e: Exception) {
                    FileLog.e("MygramE2ee backup fetch failed: " + e.message)
                }
                if (!backup.isNullOrBlank()) {
                    try {
                        if (MygramE2ee.restoreIdentityFromBackup(uid, password, backup)) {
                            hasLocal = true
                            FileLog.d("MygramE2ee: restored identity backup for uid=" + uid)
                        }
                    } catch (e: Exception) {
                        FileLog.e("MygramE2ee backup restore failed: " + e.message)
                    }
                }
            }
            if (!hasLocal) {
                var autoBackup: String? = null
                try {
                    autoBackup = cloudGet(MygramE2ee.AUTO_BACKUP_CLOUD_KEY)
                } catch (e: Exception) {
                    FileLog.e("MygramE2ee auto backup fetch failed: " + e.message)
                }
                if (!autoBackup.isNullOrBlank()) {
                    try {
                        if (MygramE2ee.restoreIdentityFromAutoBackup(uid, autoBackup)) {
                            hasLocal = true
                            FileLog.d("MygramE2ee: restored automatic identity backup for uid=" + uid)
                        }
                    } catch (e: Exception) {
                        FileLog.e("MygramE2ee auto backup restore failed: " + e.message)
                    }
                }
            }
            if (!hasLocal) {
                val id = MygramE2ee.identityForUid(uid)
                if (id == null) {
                    FileLog.e("MygramE2ee: failed to create device identity for uid=" + uid)
                    return
                }
            }
            try {
                uploadKey(MygramE2ee.publicKeyForUid(uid))
            } catch (e: Exception) {
                FileLog.e("MygramE2ee key upload failed: " + e.message)
            }
            try {
                uploadE2eeBackup(uid, password)
            } catch (e: Exception) {
                FileLog.e("MygramE2ee backup upload failed: " + e.message)
            }
        } catch (t: Throwable) {
            FileLog.e("MygramE2ee prepare failed: " + t.message)
        }
    }

    /** Encrypts the local identity with the account password and stores it in cloud storage. */
    fun uploadE2eeBackup(uid: Long, password: String) {
        val pub = MygramE2ee.publicKeyForUid(uid)
        if (pub.isNotEmpty()) {
            try {
                uploadKey(pub)
            } catch (e: Exception) {
                FileLog.e("MygramE2ee key upload failed: " + e.message)
            }
        }
        val backup = MygramE2ee.buildIdentityBackup(uid, password)
        cloudSet(MygramE2ee.BACKUP_CLOUD_KEY, backup)
        try {
            cloudSet(MygramE2ee.AUTO_BACKUP_CLOUD_KEY, MygramE2ee.buildAutoIdentityBackup(uid))
            MygramE2ee.markAutoBackupSynced(uid)
        } catch (e: Exception) {
            FileLog.e("MygramE2ee auto backup upload failed: " + e.message)
        }
        MygramE2ee.markBackupSynced(uid)
    }

    /** Stores the default automatic identity backup; requires no password prompt. */
    fun uploadAutoE2eeBackup(uid: Long) {
        val pub = MygramE2ee.publicKeyForUid(uid)
        if (pub.isNotEmpty()) {
            try {
                uploadKey(pub)
            } catch (e: Exception) {
                FileLog.e("MygramE2ee key upload failed: " + e.message)
            }
        }
        cloudSet(MygramE2ee.AUTO_BACKUP_CLOUD_KEY, MygramE2ee.buildAutoIdentityBackup(uid))
        MygramE2ee.markAutoBackupSynced(uid)
        MygramE2ee.markBackupSynced(uid)
    }

    private fun encryptForChat(chatId: Long, text: String, mediaKey: String?, videoMediaKey: String? = null): String {
        val uid = MygramE2ee.currentUid()
        if (uid <= 0L) throw IOException("not logged in")
        val recipients = HashMap<Long, String>()
        val myPub = MygramE2ee.publicKey()
        if (myPub.isNotEmpty()) recipients[uid] = myPub
        try {
            val detail = getChatDetail(chatId)
            for (member in detail.members) {
                val u = member.user
                if (u.id > 0L && !u.publicKey.isNullOrEmpty()) recipients[u.id] = u.publicKey
            }
        } catch (e: Exception) {
            FileLog.e("MygramE2ee keyring fetch failed chat=" + chatId + ": " + e.message)
        }
        val payload = JsonObject()
        payload.addProperty("v", 1)
        payload.addProperty("t", text)
        if (!mediaKey.isNullOrEmpty()) payload.addProperty("k", mediaKey)
        if (!videoMediaKey.isNullOrEmpty()) payload.addProperty("kv", videoMediaKey)
        val env = MygramE2ee.encryptEnvelope(uid, payload.toString(), recipients)
        if (env.isNullOrEmpty()) throw IOException("端到端加密失败：缺少设备密钥")
        return env
    }

    // ---------- websocket ----------
    fun connectEvents(onEvent: (String) -> Unit, onClosed: (String?) -> Unit) {
        connectEvents(onEvent, onClosed) {}
    }

    fun connectEvents(onEvent: (String) -> Unit, onClosed: (String?) -> Unit, onOpen: () -> Unit) {
        disconnectEvents()
        val t = token ?: throw IllegalStateException("not logged in")
        if (!keyUploaded) {
            Thread({ ensureKeyUploaded() }, "MygramKeyUpload").start()
        }
        val wsBase = root.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val url = "$wsBase/api/v1/ws?token=${URLEncoder.encode(t, "UTF-8")}"
        val req = Request.Builder().url(url).build()
        val generation: Long
        synchronized(this) {
            socketGeneration += 1
            generation = socketGeneration
        }
        val ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentSocket(generation)) return
                onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(generation)) return
                onEvent(MygramE2ee.decodeServerJson(text))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (isCurrentSocket(generation)) {
                    webSocket.close(1000, null)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!finishSocket(generation)) return
                onClosed(reason.ifEmpty { "closed($code)" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!finishSocket(generation)) return
                onClosed(t.message ?: t.javaClass.simpleName)
            }
        })
        val stale: Boolean
        synchronized(this) {
            if (socketGeneration == generation) {
                socket = ws
                stale = false
            } else {
                stale = true
            }
        }
        if (stale) {
            ws.close(1000, "stale")
        }
    }

    private fun isCurrentSocket(generation: Long): Boolean = socketGeneration == generation

    private fun finishSocket(generation: Long): Boolean {
        synchronized(this) {
            if (socketGeneration != generation) return false
            socketGeneration += 1
            socket = null
            return true
        }
    }

    fun disconnectEvents() {
        val old: WebSocket?
        synchronized(this) {
            socketGeneration += 1
            old = socket
            socket = null
        }
        old?.close(1000, "bye")
    }

    fun sendTyping(chatId: Long): Boolean =
        socket?.send("{\"type\":\"typing\",\"data\":{\"chatId\":$chatId}}") ?: false

    fun sendTypingHttp(chatId: Long) {
        call("POST", "/chats/$chatId/typing", emptyMap<String, Any>(), JsonObject::class.java)
    }

    // ---------- core ----------
    private fun authHeader(): String = "Bearer ${token ?: throw IllegalStateException("not logged in")}"

    private fun <T> call(method: String, path: String, body: Any?, cls: Class<T>): T {
        val builder = Request.Builder().url("$api$path")
        if (token != null) builder.header("Authorization", authHeader())
        val rb = when {
            body == null && (method == "GET" || method == "DELETE") -> builder.method(method, null)
            else -> builder.method(method, gson.toJson(body ?: emptyMap<String, Any>()).toRequestBody(JSON))
        }
        val url = "$api$path"
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            http.newCall(rb.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val cost = android.os.SystemClock.elapsedRealtime() - started
                if (!resp.isSuccessful) {
                    val ex = errorFrom(resp, text)
                    FileLog.e("MygramAPI $method $url -> HTTP ${resp.code} ${ex.message} (${cost}ms)")
                    throw ex
                }
                FileLog.d("MygramAPI $method $url -> ${resp.code} ${text.length}B (${cost}ms)")
                return gson.fromJson(MygramE2ee.decodeServerJson(text), cls)
            }
        } catch (e: PrivateApiException) {
            throw e
        } catch (e: Exception) {
            val cost = android.os.SystemClock.elapsedRealtime() - started
            FileLog.e("MygramAPI $method $url -> ${e.javaClass.simpleName}: ${e.message} (${cost}ms)")
            throw e
        }
    }

    private fun errorFrom(resp: Response, cachedText: String? = null): PrivateApiException {
        val text = cachedText ?: resp.body?.string().orEmpty()
        val msg = try {
            gson.fromJson(text, JsonObject::class.java)
                .getAsJsonObject("error")?.get("message")?.asString
        } catch (_: Exception) {
            null
        }
        return PrivateApiException(resp.code, msg ?: "HTTP ${resp.code}")
    }
}