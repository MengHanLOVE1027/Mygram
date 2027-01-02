package tw.nekomimi.privatechat.net

import android.os.Build
import org.telegram.messenger.ApplicationLoader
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
import tw.nekomimi.privatechat.PrivateSession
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

data class PrivateSavedMedia(val media: List<PrivateMedia> = emptyList())
data class PrivateGifSearch(val media: List<PrivateMedia> = emptyList(), val hasMore: Boolean = false)

class PrivatePrivacyRule {
    @JvmField var type: String = "allow_all"
    @JvmField var users: List<Long>? = emptyList()
    fun getType(): String = type
    fun setType(value: String?) { type = value ?: "allow_all" }
    fun getUsers(): List<Long>? = users
    fun setUsers(value: List<Long>?) { users = value }
}

data class PrivatePrivacyRules(val rules: Map<String, List<PrivatePrivacyRule>> = emptyMap())
data class PrivatePrivacySet(val rules: List<PrivatePrivacyRule> = emptyList())

data class PrivateStickerItem(
    val media: PrivateMedia = PrivateMedia(),
    val emoticon: String = "🙂"
)

data class PrivateStickerSet(
    val id: Long = 0,
    val title: String = "",
    val short_name: String = "",
    val count: Int = 0,
    val hash: Long = 0,
    val installed: Boolean = false,
    val items: List<PrivateStickerItem> = emptyList()
)

data class PrivateStickerSetEnvelope(val set: PrivateStickerSet = PrivateStickerSet())
data class PrivateStickerSets(val sets: List<PrivateStickerSet> = emptyList())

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
    val forwardFromChatId: Long? = null,
    val forwardFromMessageId: Long? = null,
    val forwardFromName: String = "",
    val forwardDate: Long = 0,
    val forwardAuthor: String = "",
    val reactions: List<PrivateReaction>? = emptyList(),
    val silent: Boolean = false,
    val scheduledAt: Long = 0,
    val topicId: Long = 0,
    val topicAction: String = ""
)

data class PrivateScheduledMessages(
    val messages: List<PrivateMessage>? = emptyList()
)

data class PrivateForumTopic(
    val id: Long = 0,
    val title: String = "",
    val iconColor: Long = 0,
    val iconEmojiId: Long = 0,
    val creatorId: Long = 0,
    val createdAt: Long = 0,
    val closed: Boolean = false,
    val pinned: Boolean = false,
    val hidden: Boolean = false,
    val pinnedOrder: Int = 0,
    val topMessageId: Long = 0,
    val isShort: Boolean = false
)

data class PrivateForumTopicsResult(
    val count: Int = 0,
    val topics: List<PrivateForumTopic>? = emptyList(),
    val messages: List<PrivateMessage>? = emptyList()
)

data class PrivateForumTopicResult(
    val topic: PrivateForumTopic? = null,
    val message: PrivateMessage? = null,
    val hidden: Boolean = false,
    val topicId: Long? = null
)

data class PrivateForumDeleteResult(
    val offset: Int = 0,
    val count: Int = 0
)

data class PrivateRepliesResult(
    val messages: List<PrivateMessage>? = emptyList(),
    val hasMore: Boolean = false,
    val total: Long = 0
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
    val joinRequests: List<PrivateJoinRequest> = emptyList(),
    val invites: List<PrivateInvite> = emptyList(),
    val inviteImporters: List<PrivateInviteImporter> = emptyList(),
    /** Active per-device public keys for every member of this chat. */
    val keyring: List<String> = emptyList()
)

data class PrivateJoinRequest(
    val user: PrivateUser = PrivateUser(),
    val createdAt: Long = 0,
    val link: String = ""
)

data class PrivateInvite(
    val link: String = "",
    val adminId: Long = 0,
    val date: Long = 0,
    val startDate: Long = 0,
    val expireDate: Long = 0,
    val usageLimit: Long = 0,
    val usage: Long = 0,
    val requested: Long = 0,
    val revoked: Boolean = false,
    val permanent: Boolean = false,
    val requestNeeded: Boolean = false,
    val title: String = "",
    val expired: Boolean = false
)

data class PrivateInviteImporter(
    val user: PrivateUser = PrivateUser(),
    val link: String = "",
    val date: Long = 0,
    val approvedBy: Long = 0
)

data class PrivateInviteExport(
    val invite: PrivateInvite = PrivateInvite(),
    val revoked: PrivateInvite? = null,
    val newInvite: PrivateInvite? = null
)

data class PrivateInvitePreview(
    val invite: PrivateInvite = PrivateInvite(),
    val chat: PrivateChat? = null,
    val title: String = "",
    val about: String = "",
    val kind: String = "channel",
    val username: String? = null,
    val memberCount: Int = 0,
    val members: List<PrivateUser> = emptyList(),
    val alreadyMember: Boolean = false
)

data class PrivateInviteImport(
    val pending: Boolean = false,
    val chat: PrivateChat? = null,
    val alreadyMember: Boolean = false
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

data class PrivateBlock(val userId: Long = 0, val date: Long = 0)

data class PrivateBlocked(
    val users: List<PrivateUser> = emptyList(),
    val blocked: List<PrivateBlock> = emptyList()
)

data class PrivateReadParticipant(val userId: Long = 0, val date: Long = 0)

data class PrivateReadState(val readers: List<PrivateReadParticipant> = emptyList())

data class PrivateMessageViews(val messageId: Long = 0, val views: Long = 0, val forwards: Long = 0)

data class PrivateDialogFilter(
    var id: Int = 0,
    var title: String = "",
    var emoticon: String? = null,
    var color: Int? = null,
    var titleNoanimate: Boolean = false,
    var contacts: Boolean = false,
    var nonContacts: Boolean = false,
    var groups: Boolean = false,
    var broadcasts: Boolean = false,
    var bots: Boolean = false,
    var excludeMuted: Boolean = false,
    var excludeRead: Boolean = false,
    var excludeArchived: Boolean = false,
    var includePeers: List<Long> = emptyList(),
    var excludePeers: List<Long> = emptyList(),
    var pinnedPeers: List<Long> = emptyList()
)

data class PrivateDevice(
    val deviceId: String = "",
    val name: String = "",
    val platform: String = "",
    val publicKey: String = "",
    val createdAt: Long = 0,
    val lastSeenAt: Long = 0,
    val current: Boolean = false
)

data class PrivateDeviceRegistration(
    val token: String = "",
    val device: PrivateDevice = PrivateDevice()
)

data class PrivateDeviceList(val devices: List<PrivateDevice> = emptyList())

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

data class PrivateAdminLogEvent(
    val id: Long = 0,
    val actorId: Long = 0,
    val action: String = "",
    val payload: JsonObject? = null,
    val createdAt: Long = 0
)

data class PrivateAdminLogPage(
    val events: List<PrivateAdminLogEvent> = emptyList()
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
    private var registeredUid: Long = 0L

    @Volatile
    private var socketGeneration: Long = 0L

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        @Volatile
        private var deviceRegisteredUid: Long = 0L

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
        ensureKeyUploaded()
        val result = call(
            "POST", "/auth/change-password",
            mapOf("oldPassword" to oldPassword, "newPassword" to newPassword),
            PrivateAuthResult::class.java
        )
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

    fun listBlockedUsers(): PrivateBlocked = call("GET", "/blocks", null, PrivateBlocked::class.java)

    fun blockUser(userId: Long) {
        call("POST", "/users/$userId/block", emptyMap<String, Any>(), JsonObject::class.java)
    }

    fun unblockUser(userId: Long) {
        call("DELETE", "/users/$userId/block", null, JsonObject::class.java)
    }

    fun isUserBlocked(userId: Long): Boolean {
        val node = call("GET", "/users/$userId/blocked", null, JsonObject::class.java)
        return node.get("blocked")?.asBoolean == true
    }

    fun getMessageReadState(chatId: Long, messageId: Long): PrivateReadState =
        call("GET", "/chats/$chatId/messages/$messageId/readers", null, PrivateReadState::class.java)

    fun getMessageViews(chatId: Long, messageIds: List<Long>): List<PrivateMessageViews> {
        val node = call("POST", "/chats/$chatId/views", mapOf("ids" to messageIds.take(100)), JsonObject::class.java)
        return node.getAsJsonArray("views").map { gson.fromJson(it, PrivateMessageViews::class.java) }
    }

    fun getChatOnlines(chatId: Long): Int {
        val node = call("GET", "/chats/$chatId/onlines", null, JsonObject::class.java)
        return node.get("onlines")?.asInt ?: 0
    }

    fun listDialogFilters(): List<PrivateDialogFilter> {
        val node = call("GET", "/dialog-filters", null, JsonObject::class.java)
        val array = node.getAsJsonArray("filters") ?: return emptyList()
        return array.map { gson.fromJson(it, PrivateDialogFilter::class.java) }
    }

    fun saveDialogFilter(filter: PrivateDialogFilter) {
        call("PUT", "/dialog-filters/${filter.id}", filter, JsonObject::class.java)
    }

    fun deleteDialogFilter(id: Int) {
        call("DELETE", "/dialog-filters/$id", null, JsonObject::class.java)
    }

    fun reorderDialogFilters(order: List<Int>) {
        call("PUT", "/dialog-filters/order", mapOf("order" to order), JsonObject::class.java)
    }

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

    fun listDevices(): List<PrivateDevice> =
        call("GET", "/devices", null, PrivateDeviceList::class.java).devices

    fun revokeDevice(deviceId: String) {
        if (deviceId.isBlank()) throw IOException("missing device id")
        call("DELETE", "/devices/" + URLEncoder.encode(deviceId, "UTF-8"), null, JsonObject::class.java)
    }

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

    fun getChatInvites(chatId: Long, revoked: Boolean? = null): List<PrivateInvite> {
        val query = if (revoked == null) "" else "?revoked=$revoked"
        val node = call("GET", "/chats/$chatId/invites$query", null, JsonObject::class.java)
        return node.getAsJsonArray("invites").map { gson.fromJson(it, PrivateInvite::class.java) }
    }

    @JvmOverloads
    fun createChatInvite(
        chatId: Long,
        expireDate: Long? = null,
        usageLimit: Long? = null,
        requestNeeded: Boolean? = null,
        title: String? = null,
        legacyRevokePermanent: Boolean = false
    ): PrivateInviteExport {
        val body = mutableMapOf<String, Any>()
        if (legacyRevokePermanent) body["legacyRevokePermanent"] = true
        if (expireDate != null) body["expireDate"] = expireDate
        if (usageLimit != null) body["usageLimit"] = usageLimit
        if (requestNeeded != null) body["requestNeeded"] = requestNeeded
        if (title != null) body["title"] = title
        return call("POST", "/chats/$chatId/invites", body, PrivateInviteExport::class.java)
    }

    fun editChatInvite(
        chatId: Long,
        link: String,
        revoked: Boolean? = null,
        expireDate: Long? = null,
        usageLimit: Long? = null,
        requestNeeded: Boolean? = null,
        title: String? = null
    ): PrivateInviteExport {
        val body = mutableMapOf<String, Any>("link" to link)
        if (revoked != null) body["revoked"] = revoked
        if (expireDate != null) body["expireDate"] = expireDate
        if (usageLimit != null) body["usageLimit"] = usageLimit
        if (requestNeeded != null) body["requestNeeded"] = requestNeeded
        if (title != null) body["title"] = title
        return call("PATCH", "/chats/$chatId/invites", body, PrivateInviteExport::class.java)
    }

    fun deleteChatInvite(chatId: Long, link: String) {
        val encoded = URLEncoder.encode(link, "UTF-8")
        call("DELETE", "/chats/$chatId/invites?link=$encoded", null, JsonObject::class.java)
    }

    fun deleteRevokedChatInvites(chatId: Long, adminId: Long? = null) {
        val body = mutableMapOf<String, Any>()
        if (adminId != null) body["adminId"] = adminId
        call("POST", "/chats/$chatId/invites/delete-revoked", body, JsonObject::class.java)
    }

    fun checkChatInvite(hash: String): PrivateInvitePreview {
        val encoded = URLEncoder.encode(hash, "UTF-8")
        return call("GET", "/invites/$encoded", null, PrivateInvitePreview::class.java)
    }

    fun importChatInvite(hash: String): PrivateInviteImport {
        val encoded = URLEncoder.encode(hash, "UTF-8")
        return call("POST", "/invites/$encoded/import", emptyMap<String, Any>(), PrivateInviteImport::class.java)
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

    fun getScheduledMessages(chatId: Long): List<PrivateMessage> =
        call("GET", "/chats/$chatId/scheduled", null, PrivateScheduledMessages::class.java).messages.orEmpty()

    fun getForumTopics(chatId: Long, q: String? = null, closed: Boolean? = null, iconEmojiId: Long? = null, limit: Int = 50, offsetTopic: Long = 0): PrivateForumTopicsResult {
        val qs = StringBuilder("/chats/$chatId/forum/topics?limit=$limit")
        if (offsetTopic > 0) qs.append("&offsetTopic=").append(offsetTopic)
        if (!q.isNullOrEmpty()) qs.append("&q=").append(URLEncoder.encode(q, "UTF-8"))
        if (closed != null) qs.append("&closed=").append(closed)
        if (iconEmojiId != null && iconEmojiId > 0) qs.append("&iconEmojiId=").append(iconEmojiId)
        return call("GET", qs.toString(), null, PrivateForumTopicsResult::class.java)
    }

    fun getForumTopicsById(chatId: Long, ids: List<Long>): PrivateForumTopicsResult {
        val joined = ids.joinToString(",")
        return call("GET", "/chats/$chatId/forum/topics/by-id?ids=" + URLEncoder.encode(joined, "UTF-8"), null, PrivateForumTopicsResult::class.java)
    }

    fun createForumTopic(chatId: Long, title: String, iconColor: Long, iconEmojiId: Long, clientMsgId: String?): PrivateForumTopicResult {
        val body = mutableMapOf<String, Any>("title" to title, "iconColor" to iconColor, "iconEmojiId" to iconEmojiId)
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        return call("POST", "/chats/$chatId/forum/topics", body, PrivateForumTopicResult::class.java)
    }

    fun editForumTopic(chatId: Long, topicId: Long, title: String? = null, iconColor: Long? = null, iconEmojiId: Long? = null, closed: Boolean? = null, hidden: Boolean? = null): PrivateForumTopicResult {
        val body = mutableMapOf<String, Any>()
        if (title != null) body["title"] = title
        if (iconColor != null) body["iconColor"] = iconColor
        if (iconEmojiId != null) body["iconEmojiId"] = iconEmojiId
        if (closed != null) body["closed"] = closed
        if (hidden != null) body["hidden"] = hidden
        return call("PATCH", "/chats/$chatId/forum/topics/$topicId", body, PrivateForumTopicResult::class.java)
    }

    fun deleteForumTopic(chatId: Long, topicId: Long): PrivateForumDeleteResult =
        call("DELETE", "/chats/$chatId/forum/topics/$topicId", null, PrivateForumDeleteResult::class.java)

    fun pinForumTopic(chatId: Long, topicId: Long, pinned: Boolean) {
        call("POST", "/chats/$chatId/forum/topics/pin", mapOf("topicId" to topicId, "pinned" to pinned), JsonObject::class.java)
    }

    fun reorderForumTopics(chatId: Long, order: List<Long>, force: Boolean) {
        call("POST", "/chats/$chatId/forum/topics/reorder", mapOf("order" to order, "force" to force), JsonObject::class.java)
    }

    fun getReplies(chatId: Long, msgId: Long, offsetId: Long = 0, addOffset: Int = 0, limit: Int = 50): PrivateRepliesResult {
        val q = "/chats/$chatId/replies?msgId=$msgId&limit=$limit&offsetId=$offsetId&addOffset=$addOffset"
        return call("GET", q, null, PrivateRepliesResult::class.java)
    }

    fun sendScheduledMessages(chatId: Long, ids: List<Long>): List<PrivateMessage> =
        call("POST", "/chats/$chatId/scheduled/send", mapOf("ids" to ids), PrivateScheduledMessages::class.java).messages.orEmpty()

    fun sendMessage(chatId: Long, text: String, clientMsgId: String? = null, replyToId: Long? = null, groupedId: Long? = null, silent: Boolean = false, scheduleDate: Long = 0, topicId: Long = 0): PrivateMessage {
        ensureKeyUploaded()
        val body = mutableMapOf<String, Any>("text" to encryptForChat(chatId, text, null))
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        if (replyToId != null) body["replyToId"] = replyToId
        if (groupedId != null && groupedId != 0L) body["groupedId"] = groupedId
        if (silent) body["silent"] = true
        if (scheduleDate > 0L) body["scheduleDate"] = scheduleDate
        if (topicId > 1L) body["topicId"] = topicId
        return call("POST", "/chats/$chatId/messages", body, PrivateMessage::class.java)
    }

    fun sendMediaMessage(chatId: Long, mediaId: Long, type: String, text: String = "", clientMsgId: String? = null, replyToId: Long? = null, groupedId: Long? = null, videoMediaId: Long? = null, silent: Boolean = false, scheduleDate: Long = 0, topicId: Long = 0): PrivateMessage {
        ensureKeyUploaded()
        val mediaKey = MygramE2ee.getMediaKey(mediaId).ifEmpty { null }
        val videoKey = videoMediaId?.let { MygramE2ee.getMediaKey(it).ifEmpty { null } }
        val body = mutableMapOf<String, Any>("mediaId" to mediaId, "type" to type, "text" to encryptForChat(chatId, text, mediaKey, videoKey))
        if (videoMediaId != null && videoMediaId > 0L) body["videoMediaId"] = videoMediaId
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        if (replyToId != null) body["replyToId"] = replyToId
        if (groupedId != null && groupedId != 0L) body["groupedId"] = groupedId
        if (silent) body["silent"] = true
        if (scheduleDate > 0L) body["scheduleDate"] = scheduleDate
        if (topicId > 1L) body["topicId"] = topicId
        return call("POST", "/chats/$chatId/messages", body, PrivateMessage::class.java)
    }

    fun forwardMessage(chatId: Long, sourceMessageId: Long, text: String, mediaId: Long? = null, videoMediaId: Long? = null,
                       clientMsgId: String? = null, replyToId: Long? = null, groupedId: Long? = null, silent: Boolean = false, scheduleDate: Long = 0, topicId: Long = 0): PrivateMessage {
        ensureKeyUploaded()
        val mediaKey = mediaId?.takeIf { it > 0L }?.let { MygramE2ee.getMediaKey(it).ifEmpty { null } }
        val videoKey = videoMediaId?.takeIf { it > 0L }?.let { MygramE2ee.getMediaKey(it).ifEmpty { null } }
        val body = mutableMapOf<String, Any>("messageId" to sourceMessageId, "text" to encryptForChat(chatId, text, mediaKey, videoKey))
        if (clientMsgId != null) body["clientMsgId"] = clientMsgId
        if (replyToId != null) body["replyToId"] = replyToId
        if (groupedId != null && groupedId != 0L) body["groupedId"] = groupedId
        if (silent) body["silent"] = true
        if (scheduleDate > 0L) body["scheduleDate"] = scheduleDate
        if (topicId > 1L) body["topicId"] = topicId
        return call("POST", "/chats/$chatId/forward", body, PrivateMessage::class.java)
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

    fun hideMessage(messageId: Long) {
        call("POST", "/messages/$messageId/hide", null, JsonObject::class.java)
    }

    fun clearHistory(chatId: Long, maxId: Long, revoke: Boolean): Int {
        val node = call("DELETE", "/chats/$chatId/history?maxId=$maxId&revoke=$revoke", null, JsonObject::class.java)
        return node.get("count")?.asInt ?: 0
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

    fun getPrivacyRules(): Map<String, List<PrivatePrivacyRule>> =
        call("GET", "/privacy", null, PrivatePrivacyRules::class.java).rules

    fun setPrivacyRules(key: String, rules: List<PrivatePrivacyRule>): List<PrivatePrivacyRule> =
        call("PUT", "/privacy/$key", mapOf("rules" to rules), PrivatePrivacySet::class.java).rules

    fun searchGifs(query: String, offset: Int = 0, limit: Int = 50): List<PrivateMedia> =
        call("GET", "/gifs/search?q=" + URLEncoder.encode(query, "UTF-8") + "&offset=" + offset + "&limit=" + limit, null, PrivateGifSearch::class.java).media

    fun getSavedMedia(kind: String): List<PrivateMedia> =
        call("GET", "/saved-media/$kind", null, PrivateSavedMedia::class.java).media

    fun saveSavedMedia(kind: String, mediaId: Long) {
        call("PUT", "/saved-media/$kind/$mediaId", null, JsonObject::class.java)
    }

    fun unsaveSavedMedia(kind: String, mediaId: Long) {
        call("DELETE", "/saved-media/$kind/$mediaId", null, JsonObject::class.java)
    }

    fun clearSavedMedia(kind: String) {
        call("DELETE", "/saved-media/$kind", null, JsonObject::class.java)
    }

    fun listStickerSets(query: String = ""): List<PrivateStickerSet> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return call("GET", "/sticker-sets?q=$encoded", null, PrivateStickerSets::class.java).sets
    }

    fun getStickerSet(id: Long): PrivateStickerSet =
        call("GET", "/sticker-sets/$id", null, PrivateStickerSetEnvelope::class.java).set

    fun createStickerSet(title: String, mediaIds: List<Long>, emoticons: List<String> = emptyList(), shortName: String = ""): PrivateStickerSet {
        val body = mapOf(
            "title" to title,
            "shortName" to shortName,
            "mediaIds" to mediaIds,
            "emoticons" to emoticons
        )
        return call("POST", "/sticker-sets", body, PrivateStickerSetEnvelope::class.java).set
    }

    fun installStickerSet(id: Long): PrivateStickerSet =
        call("POST", "/sticker-sets/$id/install", null, PrivateStickerSetEnvelope::class.java).set

    fun uninstallStickerSet(id: Long): PrivateStickerSet =
        call("DELETE", "/sticker-sets/$id/install", null, PrivateStickerSetEnvelope::class.java).set

    fun addStickerItem(setId: Long, mediaId: Long, emoticon: String): PrivateStickerSet =
        call("POST", "/sticker-sets//items", mapOf("mediaId" to mediaId, "emoticon" to emoticon), PrivateStickerSetEnvelope::class.java).set

    fun patchStickerItem(setId: Long, mediaId: Long, emoticon: String? = null, position: Int? = null): PrivateStickerSet {
        val body = mutableMapOf<String, Any>()
        if (emoticon != null) body["emoticon"] = emoticon
        if (position != null) body["position"] = position
        return call("PATCH", "/sticker-sets//items/", body, PrivateStickerSetEnvelope::class.java).set
    }

    fun removeStickerItem(setId: Long, mediaId: Long): PrivateStickerSet =
        call("DELETE", "/sticker-sets//items/", null, PrivateStickerSetEnvelope::class.java).set

    fun renameStickerSet(setId: Long, title: String, shortName: String? = null): PrivateStickerSet {
        val body = mutableMapOf<String, Any>("title" to title)
        if (!shortName.isNullOrEmpty()) body["shortName"] = shortName
        return call("PATCH", "/sticker-sets/", body, PrivateStickerSetEnvelope::class.java).set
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

    fun getChatAdminLog(chatId: Long, limit: Int, beforeId: Long, afterId: Long, query: String, actions: String, actors: String): PrivateAdminLogPage {
        val qs = StringBuilder("limit=$limit")
        if (beforeId > 0) qs.append("&beforeId=$beforeId")
        if (afterId > 0) qs.append("&afterId=$afterId")
        if (!query.isNullOrBlank()) qs.append("&q=").append(URLEncoder.encode(query, "UTF-8"))
        if (!actions.isNullOrBlank()) qs.append("&actions=").append(URLEncoder.encode(actions, "UTF-8"))
        if (!actors.isNullOrBlank()) qs.append("&actors=").append(URLEncoder.encode(actors, "UTF-8"))
        return call("GET", "/chats/$chatId/admin-log?$qs", null, PrivateAdminLogPage::class.java)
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
    private fun registerDevice(uid: Long, replaceIfRevoked: Boolean = false): PrivateDeviceRegistration {
        var identity = MygramE2ee.identityForUid(uid)
            ?: throw IOException("missing local device identity")
        fun bodyFor(deviceId: String, publicKey: String): Map<String, Any> {
            val model = (Build.MODEL ?: "Android").trim().take(60).ifEmpty { "Android" }
            return mapOf(
                "deviceId" to deviceId,
                "name" to model,
                "platform" to "android",
                "publicKey" to publicKey
            )
        }
        val result: PrivateDeviceRegistration
        try {
            result = call("POST", "/devices", bodyFor(identity.deviceId, identity.publicKey), PrivateDeviceRegistration::class.java)
        } catch (e: PrivateApiException) {
            if (!replaceIfRevoked || e.code != "device_revoked") throw e
            // The user explicitly signed in again on a previously revoked device.
            // Remove the dead installation key and enroll a fresh one.
            MygramE2ee.clearDeviceIdentity(uid)
            identity = MygramE2ee.createLocalIdentity(uid)
                ?: throw IOException("Unable to create this device's E2EE identity key")
            val retry = call("POST", "/devices", bodyFor(identity.deviceId, identity.publicKey), PrivateDeviceRegistration::class.java)
            if (retry.token.isNullOrEmpty()) throw IOException("Mygram server returned an empty device session")
            token = retry.token
            keyUploaded = true
            registeredUid = uid
            deviceRegisteredUid = uid
            return retry
        }
        if (result.token.isNullOrEmpty()) throw IOException("Mygram server returned an empty device session")
        token = result.token
        keyUploaded = true
        registeredUid = uid
        deviceRegisteredUid = uid
        return result
    }

    /**
     * Registers this installation's device key lazily for sessions that were created by an
     * older client without a device-bound token. New login/registration calls the explicit
     * prepareE2eeAfterAuth path instead.
     */
    private fun ensureKeyUploaded() {
        val uid = MygramE2ee.currentUid()
        if (uid <= 0L) return
        if (keyUploaded || registeredUid == uid || deviceRegisteredUid == uid) {
            keyUploaded = true
            return
        }
        try {
            if (MygramE2ee.identityForUid(uid) == null) {
                MygramE2ee.createLocalIdentity(uid)
                    ?: throw IOException("Unable to create this device's E2EE identity key")
            }
            val oldToken = token
            val result = registerDevice(uid)
            val ctx = ApplicationLoader.applicationContext
            if (ctx != null && oldToken != null && oldToken == PrivateSession.token(ctx)
                && root == PrivateSession.baseUrl(ctx)
            ) {
                val currentUser = PrivateSession.user(ctx)
                if (currentUser != null && currentUser.id == uid) {
                    PrivateSession.saveAuth(ctx, root, PrivateAuthResult(currentUser, result.token))
                }
            }
            FileLog.d("MygramE2ee: registered device identity for uid=" + uid)
        } catch (e: Exception) {
            FileLog.e("MygramE2ee device registration failed: " + e.message)
        }
    }

    /**
     * After login/register, make sure this installation has its own device key and enroll it
     * with the server. Returns the device-bound auth result that the caller must persist.
     * Must be called on a background thread before the authenticated UI starts fetching data.
     */
    @Suppress("UNUSED_PARAMETER")
    fun prepareE2eeAfterAuth(uid: Long, password: String): PrivateAuthResult {
        if (uid <= 0L) throw IOException("Mygram account credentials are missing")
        if (MygramE2ee.identityForUid(uid) == null) {
            if (MygramE2ee.createLocalIdentity(uid) == null) {
                throw IOException("Unable to create this device's E2EE identity key")
            }
        }
        val registration = registerDevice(uid, true)
        val user = call("GET", "/users/me", null, PrivateUser::class.java)
        return PrivateAuthResult(user, registration.token)
    }

    private fun encryptForChat(chatId: Long, text: String, mediaKey: String?, videoMediaKey: String? = null): String {
        val uid = MygramE2ee.currentUid()
        if (uid <= 0L) throw IOException("not logged in")
        val recipients = LinkedHashSet<String>()
        val myPub = MygramE2ee.publicKey()
        if (myPub.isNotEmpty()) recipients.add(myPub)
        val detail = try {
            getChatDetail(chatId)
        } catch (e: Exception) {
            throw IOException("无法获取聊天设备密钥，请检查网络后重试", e)
        }
        for (key in detail.keyring) {
            if (!key.isNullOrBlank()) recipients.add(key)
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
                val mapped = when {
                    code == 4001 || reason == "password_changed" -> "password_changed"
                    code == 4002 || reason == "device_revoked" -> "device_revoked"
                    else -> reason.ifEmpty { "closed($code)" }
                }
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
