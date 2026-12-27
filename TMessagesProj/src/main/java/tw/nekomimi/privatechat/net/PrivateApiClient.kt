package tw.nekomimi.privatechat.net

import com.google.gson.Gson
import org.telegram.messenger.FileLog
import com.google.gson.JsonElement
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

data class PrivateMessageReactionUser(
    val user: PrivateUser,
    val reaction: String,
    val date: Long = 0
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
    val noForwards: Boolean = false,
    val postAuthor: String? = null,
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
    val peer: PrivateUser? = null,
    val slowMode: Long = 0,
    val participantsHidden: Boolean = false,
    val joinToSend: Boolean = false,
    val joinByRequest: Boolean = false,
    val signatures: Boolean = false,
    val noForwards: Boolean = false,
    val reactionsMode: String = "all",
    val availableReactions: List<String>? = null,
    val defaultBannedRights: Map<String, Boolean>? = null,
    val wallpaper: JsonElement? = null,
    val forum: Boolean = false,
    val color: Long = 0,
    val emojiStatusDocumentId: Long = 0,
    val emojiStatusUntil: Long = 0,
    val usernameActive: Boolean = true,
    val discussionChatId: Long = 0,
    val location: String = "",
    val myRights: Map<String, Boolean>? = null,
    val myBannedRights: Map<String, Boolean>? = null
)

data class PrivateChatMember(
    val user: PrivateUser = PrivateUser(),
    val role: String = "member",
    val joinedAt: Long = 0,
    val lastReadId: Long = 0,
    val rights: Map<String, Boolean>? = null,
    val bannedRights: Map<String, Boolean>? = null,
    val banUntil: Long = 0,
    val rank: String = ""
)

data class PrivateChatBan(
    val user: PrivateUser = PrivateUser(),
    val rights: Map<String, Boolean>? = null,
    val until: Long = 0,
    val bannedBy: Long = 0,
    val bannedAt: Long = 0
)

data class PrivateChatDetail(
    val chat: PrivateChat = PrivateChat(),
    val members: List<PrivateChatMember> = emptyList(),
    val bans: List<PrivateChatBan> = emptyList(),
    val joinRequests: List<PrivateJoinRequest> = emptyList()
)

data class PrivateJoinRequest(
    val user: PrivateUser = PrivateUser(),
    val createdAt: Long = 0
)

data class PrivateJoinResult(
    val chat: PrivateChat? = null,
    val pending: Boolean = false
)

data class PrivateJoinDecision(
    val approved: Boolean = false,
    val chat: PrivateChat? = null
)

data class PrivateSyncState(
    val pts: Int = 0,
    val date: Long = 0
)

data class PrivateSyncEvent(
    val pts: Int = 0,
    val type: String = "",
    val data: JsonObject? = null
)

data class PrivateSyncDifference(
    val pts: Int = 0,
    val nextPts: Int = 0,
    val date: Long = 0,
    val hasMore: Boolean = false,
    val events: List<PrivateSyncEvent>? = emptyList()
)

data class PrivateHistory(
    val messages: List<PrivateMessage> = emptyList(),
    val hasMore: Boolean = false,
    val total: Long = 0
)

data class PrivateAuthResult(val user: PrivateUser, val token: String)

/** Server-side encrypted E2EE identity vault. The server can store but never decrypt it. */
data class E2eeVault(val vault: String? = null, val revision: Long = 0, val updatedAt: Long = 0)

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

class PrivateApiException @JvmOverloads constructor(val status: Int, message: String, val code: String? = null) : IOException(message)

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

    fun getE2eeVault(): E2eeVault = call("GET", "/e2ee/vault", null, E2eeVault::class.java)

    fun putE2eeVault(blob: String): JsonObject =
        call("PUT", "/e2ee/vault", mapOf("value" to blob), JsonObject::class.java)

    /**
     * Changes the login password and re-encrypts the canonical E2EE vault with the new
     * password in one server transaction. The current device keeps its identity and receives
     * a fresh session token; all previously issued tokens/sockets are revoked server-side.
     */
    fun changePassword(uid: Long, oldPassword: String, newPassword: String): PrivateAuthResult {
        if (uid <= 0L) throw IOException("not logged in")
        // Make sure this account already has a vault (or migrate the local/legacy identity),
        // and make local state match the server's canonical vault before building the new blob.
        prepareE2eeAfterAuth(uid, oldPassword)
        val canonical = getE2eeVault().vault ?: throw IOException("E2EE vault was not created")
        val newBlob = MygramE2ee.buildIdentityBackup(uid, newPassword)
        val result = call(
            "POST", "/auth/change-password",
            mapOf("oldPassword" to oldPassword, "newPassword" to newPassword, "vault" to newBlob),
            PrivateAuthResult::class.java
        )
        token = result.token
        MygramE2ee.markBackupSynced(uid)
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
    fun getSyncState(): PrivateSyncState =
        call("GET", "/sync/state", null, PrivateSyncState::class.java)

    fun getSyncDifference(pts: Int, limit: Int = 200): PrivateSyncDifference =
        call("GET", "/sync/difference?pts=$pts&limit=$limit", null, PrivateSyncDifference::class.java)

    fun listChats(): List<PrivateChat> {
        val node = call("GET", "/chats", null, JsonObject::class.java)
        return node.getAsJsonArray("chats").map { gson.fromJson(it, PrivateChat::class.java) }
    }

    fun createDm(userId: Long): PrivateChat {
        val node = call("POST", "/chats", mapOf("kind" to "dm", "userId" to userId), JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    @JvmOverloads
    fun createGroup(title: String, memberIds: List<Long>, forum: Boolean = false): PrivateChat {
        val body = mutableMapOf<String, Any>("kind" to "group", "title" to title, "memberIds" to memberIds)
        if (forum) body["forum"] = true
        val node = call("POST", "/chats", body, JsonObject::class.java)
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

    fun setAdmin(chatId: Long, userId: Long, admin: Boolean, rights: JsonObject? = null, rank: String? = null) {
        val body = mutableMapOf<String, Any>("admin" to admin)
        if (rights != null) body["rights"] = rights
        if (rank != null) body["rank"] = rank
        call("POST", "/chats/$chatId/admins/$userId", body, JsonObject::class.java)
    }

    fun setBanned(chatId: Long, userId: Long, rights: JsonObject, untilDate: Long = 0): JsonObject {
        return call("PUT", "/chats/$chatId/banned/$userId", mapOf("rights" to rights, "untilDate" to untilDate), JsonObject::class.java)
    }

    fun updateChatSettings(chatId: Long, body: Map<String, Any>): PrivateChat {
        val node = call("PATCH", "/chats/$chatId/settings", body, JsonObject::class.java)
        return gson.fromJson(node.get("chat"), PrivateChat::class.java)
    }

    fun transferOwner(chatId: Long, userId: Long): JsonObject =
        call("POST", "/chats/$chatId/transfer-owner", mapOf("userId" to userId), JsonObject::class.java)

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

    fun joinChannel(username: String): PrivateJoinResult {
        val node = call("POST", "/channels/join", mapOf("username" to username), JsonObject::class.java)
        if (node.get("pending")?.asBoolean == true) return PrivateJoinResult(null, true)
        val chat = node.get("chat")
        if (chat != null && !chat.isJsonNull) {
            return PrivateJoinResult(gson.fromJson(chat, PrivateChat::class.java), false)
        }
        val joined = listChats().firstOrNull { it.username != null && it.username.equals(username, true) }
            ?: throw PrivateApiException(404, "channel not found after join")
        return PrivateJoinResult(joined, false)
    }

    fun decideJoinRequest(chatId: Long, userId: Long, approve: Boolean): PrivateJoinDecision {
        val node = call("POST", "/chats/$chatId/join-requests/$userId", mapOf("approve" to approve), JsonObject::class.java)
        val chatNode = node.get("chat")
        val chat = if (chatNode != null && !chatNode.isJsonNull) gson.fromJson(chatNode, PrivateChat::class.java) else null
        return PrivateJoinDecision(node.get("approved")?.asBoolean ?: approve, chat)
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

    /** Build Telegram-style per-user reaction entries from the aggregated message payload. */
    fun getMessageReactionUsers(messageId: Long): List<PrivateMessageReactionUser> {
        val msg = getMessage(messageId)
        val result = ArrayList<PrivateMessageReactionUser>()
        val cache = HashMap<Long, PrivateUser?>()
        for (r in msg.reactions.orEmpty()) {
            for (uid in r.userIds.orEmpty()) {
                val user = if (cache.containsKey(uid)) cache[uid] else {
                    val u = try { getUser(uid) } catch (e: Exception) { null }
                    cache[uid] = u
                    u
                }
                if (user != null) result.add(PrivateMessageReactionUser(user, r.reaction, msg.createdAt))
            }
        }
        return result
    }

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
        val req = Request.Builder().url(mediaUrl(media)).header("Authorization", authHeader()).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw errorFrom(resp)
            return MygramE2ee.decryptMedia(media.id, resp.body?.bytes() ?: ByteArray(0))
        }
    }

    fun downloadMediaById(mediaId: Long): ByteArray {
        val req = Request.Builder().url("$api/media/$mediaId").header("Authorization", authHeader()).build()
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
        if (uid <= 0L || password.isNullOrEmpty()) {
            throw IOException("Mygram account credentials are missing")
        }
        val remote = getE2eeVault()
        val remoteBlob = remote.vault
        if (!remoteBlob.isNullOrBlank()) {
            // A vault exists: it is the single source of truth. Restore it before any UI loads
            // messages. Failure aborts login instead of silently generating another identity.
            try {
                if (!MygramE2ee.restoreIdentityFromBackup(uid, password, remoteBlob)) {
                    throw IOException("E2EE vault is empty")
                }
            } catch (e: Exception) {
                throw IOException("Unable to decrypt this account's E2EE vault with the login password", e)
            }
            FileLog.d("MygramE2ee: restored identity from encrypted vault for uid=" + uid)
        } else {
            var hasLocal = MygramE2ee.hasLocalIdentity(uid)
            // One-time migration from legacy cloud storage. Those old backups were written by
            // older clients; after the vault is created they are removed from the server.
            if (!hasLocal) {
                val backup = cloudGet(MygramE2ee.BACKUP_CLOUD_KEY)
                if (!backup.isNullOrBlank()) {
                    try {
                        if (!MygramE2ee.restoreIdentityFromBackup(uid, password, backup)) {
                            throw IOException("legacy backup is empty")
                        }
                    } catch (e: Exception) {
                        throw IOException("Unable to restore this account's previous encrypted backup", e)
                    }
                    hasLocal = true
                    FileLog.d("MygramE2ee: restored legacy password backup for uid=" + uid)
                }
            }
            if (!hasLocal) {
                val auto = cloudGet(MygramE2ee.AUTO_BACKUP_CLOUD_KEY)
                if (!auto.isNullOrBlank()) {
                    try {
                        if (!MygramE2ee.restoreIdentityFromAutoBackup(uid, auto)) {
                            throw IOException("legacy automatic backup is empty")
                        }
                    } catch (e: Exception) {
                        throw IOException("Unable to restore this account's previous automatic backup", e)
                    }
                    hasLocal = true
                    FileLog.d("MygramE2ee: restored legacy automatic backup for uid=" + uid)
                }
            }
            if (!hasLocal) {
                if (MygramE2ee.createLocalIdentity(uid) == null) {
                    throw IOException("Unable to create this device's E2EE identity key")
                }
            }
            val blob = MygramE2ee.buildIdentityBackup(uid, password)
            try {
                putE2eeVault(blob)
            } catch (e: PrivateApiException) {
                if (e.status != 409) throw e
                // Another device created the account vault concurrently. Its encrypted identity
                // wins; adopt it so every device uses the same canonical key.
                val canonical = getE2eeVault().vault
                if (canonical.isNullOrBlank()) throw IOException("E2EE vault conflict could not be resolved")
                try {
                    if (!MygramE2ee.restoreIdentityFromBackup(uid, password, canonical)) {
                        throw IOException("canonical E2EE vault is empty")
                    }
                } catch (e2: Exception) {
                    throw IOException("Unable to decrypt the account's E2EE vault with the login password", e2)
                }
                FileLog.d("MygramE2ee: adopted existing encrypted vault for uid=" + uid)
            }
            // The vault is now authoritative. Best-effort cleanup of passwordless legacy copies.
            try { cloudDelete(MygramE2ee.AUTO_BACKUP_CLOUD_KEY) } catch (e: Exception) {
                FileLog.e("MygramE2ee legacy auto backup cleanup failed: " + e.message)
            }
            try { cloudDelete(MygramE2ee.BACKUP_CLOUD_KEY) } catch (e: Exception) {
                FileLog.e("MygramE2ee legacy backup cleanup failed: " + e.message)
            }
        }
        val pub = MygramE2ee.publicKeyForUid(uid)
        if (pub.isEmpty()) throw IOException("Unable to load this device's E2EE public key")
        uploadKey(pub)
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
                val mapped = if (code == 4001 || reason == "password_changed") "password_changed"
                    else reason.ifEmpty { "closed($code)" }
                onClosed(mapped)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!finishSocket(generation)) return
                val mapped = if (response?.code == 401) "unauthorized"
                    else t.message ?: t.javaClass.simpleName
                onClosed(mapped)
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
        var msg: String? = null
        var code: String? = null
        try {
            val err = gson.fromJson(text, JsonObject::class.java).getAsJsonObject("error")
            if (err != null) {
                val m = err.get("message")
                if (m != null && !m.isJsonNull) msg = m.asString
                val c = err.get("code")
                if (c != null && !c.isJsonNull) code = c.asString
            }
        } catch (_: Exception) {
        }
        return PrivateApiException(resp.code, msg ?: "HTTP ${resp.code}", code)
    }
}
