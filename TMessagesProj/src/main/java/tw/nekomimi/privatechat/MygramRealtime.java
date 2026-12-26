package tw.nekomimi.privatechat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateChat;
import tw.nekomimi.privatechat.net.PrivateMessage;
import tw.nekomimi.privatechat.net.PrivateUser;

/** Keeps a WebSocket to the self-hosted Mygram server and feeds events into Nekogram's own TL update pipeline. */
public final class MygramRealtime {
    private static final Object LOCK = new Object();
    private static MygramRealtime instance;
    private static long lastCreateElapsed;

    private final int account;
    private final String baseUrl;
    private final String token;
    private final PrivateApiClient client;
    private final Gson gson = new Gson();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean stopped;
    private boolean reconnectScheduled;
    private final AtomicBoolean connectInFlight = new AtomicBoolean(false);
    private final ConcurrentHashMap<Long, Long> deliveredMax = new ConcurrentHashMap<>();
    private volatile int reconnectAttempts;
    private volatile long socketOpenedAt;

    private MygramRealtime(int account, String baseUrl, String token) {
        this.account = account;
        this.baseUrl = baseUrl;
        this.token = token;
        this.client = new PrivateApiClient(baseUrl, token);
    }

    public static void ensureStarted(int account, Context context) {
        if (context == null) {
            context = ApplicationLoader.applicationContext;
        }
        if (context == null) {
            return;
        }
        String base = PrivateSession.INSTANCE.baseUrl(context);
        String token = PrivateSession.INSTANCE.token(context);
        if (token == null || token.isEmpty() || base == null || base.isEmpty()) {
            stop();
            return;
        }
        synchronized (LOCK) {
            if (instance != null && !instance.stopped && instance.baseUrl.equals(base) && instance.token.equals(token)) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            // Throttle only repeated starts for the same session. A rotated token (password
            // change) or a changed server must reconnect immediately with the new credentials.
            if (instance != null && !instance.stopped && now - lastCreateElapsed < 3000L
                    && instance.account == account && instance.baseUrl.equals(base) && instance.token.equals(token)) {
                return;
            }
            if (instance != null) {
                String reason = instance.stopped ? "stopped" : (!instance.baseUrl.equals(base) ? "base" : "token");
                FileLog.d("MygramRealtime restart reason=" + reason + " oldAccount=" + instance.account + " newAccount=" + account);
                instance.shutdown();
            }
            lastCreateElapsed = now;
            MygramRealtime created = new MygramRealtime(account, base, token);
            instance = created;
            FileLog.d("MygramRealtime create account=" + account);
            created.connect();
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            if (instance != null) {
                instance.shutdown();
                instance = null;
            }
        }
    }

    public static void sendTyping(int account, long chatId) {
        MygramRealtime current;
        synchronized (LOCK) {
            current = instance;
        }
        if (current == null || current.stopped || current.account != account) {
            return;
        }
        current.mainHandler.post(() -> {
            if (!current.stopped) {
                Utilities.globalQueue.postRunnable(() -> {
                    if (!current.stopped && !current.client.sendTyping(chatId)) {
                        try {
                            current.client.sendTypingHttp(chatId);
                        } catch (Throwable ignore) {
                        }
                    }
                });
            }
        });
    }

    private void connect() {
        if (stopped || !connectInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            client.connectEvents(
                    text -> { onRaw(text); return kotlin.Unit.INSTANCE; },
                    reason -> { onClosed(reason); return kotlin.Unit.INSTANCE; },
                    () -> { onOpen(); return kotlin.Unit.INSTANCE; });
        } catch (Throwable t) {
            connectInFlight.set(false);
            FileLog.e("MygramRealtime connect failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            scheduleReconnect();
        }
    }

    private void onOpen() {
        connectInFlight.set(false);
        socketOpenedAt = SystemClock.elapsedRealtime();
        FileLog.d("MygramRealtime ws open");
        reloadDialogs();
    }

    private void onClosed(String reason) {
        connectInFlight.set(false);
        if (socketOpenedAt > 0 && SystemClock.elapsedRealtime() - socketOpenedAt > 15000L) {
            reconnectAttempts = 0;
        }
        FileLog.d("MygramRealtime ws closed: " + (reason == null ? "unknown" : reason));
        boolean authRevoked = "password_changed".equals(reason) || "unauthorized".equals(reason);
        if (authRevoked && !MygramRequestRouter.isPasswordChangePending()) {
            if (MygramRequestRouter.expireSessionIfTokenMatches(account, token)) {
                stopped = true;
                return;
            }
        }
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (stopped) {
            return;
        }
        mainHandler.post(() -> {
            if (stopped || reconnectScheduled) {
                return;
            }
            reconnectScheduled = true;
            int attempt = reconnectAttempts;
            if (reconnectAttempts < 10) {
                reconnectAttempts++;
            }
            long delay = Math.min(30000L, 3000L * (1L << Math.min(attempt, 4)));
            FileLog.d("MygramRealtime reconnect in " + delay + "ms attempt=" + attempt);
            mainHandler.postDelayed(() -> {
                reconnectScheduled = false;
                if (!stopped) {
                    connect();
                }
            }, delay);
        });
    }

    private void shutdown() {
        stopped = true;
        connectInFlight.set(false);
        try {
            client.disconnectEvents();
        } catch (Throwable ignore) {
        }
    }

    private void onRaw(String raw) {
        if (stopped || raw == null) {
            return;
        }
        try {
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (!root.has("type") || root.get("type").isJsonNull()) {
                return;
            }
            String type = root.get("type").getAsString();
            JsonObject data = root.has("data") && root.get("data").isJsonObject()
                    ? root.getAsJsonObject("data") : new JsonObject();
            switch (type) {
                case "message.new":
                    handleNewMessage(data);
                    break;
                case "message.edit":
                    handleEditMessage(data);
                    break;
                case "message.delete":
                    handleDeleteMessage(data);
                    break;
                case "message.reactions":
                    handleReactionUpdate(data);
                    break;
                case "message.pin":
                    handlePinUpdate(data);
                    break;
                case "typing":
                    handleTyping(data);
                    break;
                case "read.update":
                    handleReadUpdate(data);
                    break;
                case "session.revoked":
                    if (!MygramRequestRouter.isPasswordChangePending()
                            && MygramRequestRouter.expireSessionIfTokenMatches(account, token)) {
                        stopped = true;
                    }
                    break;
                case "hello":
                    reconnectAttempts = 0;
                    break;
                case "presence":
                    handlePresence(data);
                    break;
                case "chat.new":
                case "chat.update":
                case "chat.deleted":
                case "member.update":
                    reloadDialogs();
                    break;
                default:
                    break;
            }
        } catch (Throwable ignore) {
        }
    }

    private void handleNewMessage(JsonObject data) {
        if (!data.has("chatId") || !data.has("message")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (source.getSenderId() == selfId && source.getClientMsgId() != null
                && MygramRequestRouter.consumeRecentSend(source.getClientMsgId())) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            Long prev = deliveredMax.get(chatId);
            if (prev != null && source.getId() <= prev) return;
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                FileLog.d("MygramRealtime new msg chat=" + chatId + " id=" + source.getId() + " chat cache miss, reloading dialogs");
                reloadDialogs();
                return;
            }
            deliveredMax.put(chatId, source.getId());
            TLRPC.TL_message tl = MygramRequestRouter.message(source, chat, selfId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
                update.message = tl;
                update.pts = tl.id;
                update.pts_count = 1;
                updates.add(update);
            } else {
                TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
                update.message = tl;
                update.pts = tl.id;
                update.pts_count = 1;
                updates.add(update);
            }
            FileLog.d("MygramRealtime new msg chat=" + chatId + " kind=" + chat.getKind() + " id=" + source.getId() + " sender=" + source.getSenderId() + " self=" + selfId + " unreadFlag=" + tl.unread + " date=" + tl.date);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addUser(users, source.getSender(), selfId);
            MygramRequestRouter.addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            MygramRequestRouter.addUser(users, chat.getPeer(), selfId);
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyUpdates(updates, users, chats);
        });
    }

    private void handleEditMessage(JsonObject data) {
        if (!data.has("chatId") || !data.has("message")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                return;
            }
            TLRPC.TL_message tl = MygramRequestRouter.message(source, chat, selfId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateEditChannelMessage update = new TL_update.TL_updateEditChannelMessage();
                update.message = tl;
                updates.add(update);
            } else {
                TL_update.TL_updateEditMessage update = new TL_update.TL_updateEditMessage();
                update.message = tl;
                updates.add(update);
            }
            ArrayList<TLRPC.User> users = new ArrayList<>();
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addUser(users, source.getSender(), selfId);
            MygramRequestRouter.addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            MygramRequestRouter.addUser(users, chat.getPeer(), selfId);
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyUpdates(updates, users, chats);
        });
    }

    private void handleDeleteMessage(JsonObject data) {
        if (!data.has("chatId") || !data.has("messageId")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        int messageId = data.get("messageId").getAsInt();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (chat != null && !"dm".equals(chat.getKind())) {
                TL_update.TL_updateDeleteChannelMessages update = new TL_update.TL_updateDeleteChannelMessages();
                update.channel_id = chatId;
                update.messages.add(messageId);
                updates.add(update);
            } else {
                TL_update.TL_updateDeleteMessages update = new TL_update.TL_updateDeleteMessages();
                update.messages.add(messageId);
                updates.add(update);
            }
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addChat(chats, chat, UserConfig.getInstance(account).getClientUserId());
            applyUpdates(updates, new ArrayList<>(), chats);
        });
    }

    private void handleReactionUpdate(JsonObject data) {
        if (!data.has("chatId") || !data.has("message")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) return;
            PrivateChat chat = chatFor(chatId);
            if (chat == null) return;
            TLRPC.TL_message tl = MygramRequestRouter.message(source, chat, selfId);
            org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions update = new org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions();
            update.peer = MygramRequestRouter.peer(chat);
            update.msg_id = (int) source.getId();
            update.reactions = tl.reactions != null ? (TLRPC.TL_messageReactions) tl.reactions : MygramRequestRouter.emptyReactions();
            update.updateUnreadState = false;
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            updates.add(update);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addUser(users, source.getSender(), selfId);
            MygramRequestRouter.addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyUpdates(updates, users, chats);
        });
    }

    private void handlePinUpdate(JsonObject data) {
        if (!data.has("chatId") || !data.has("messageId") || !data.has("pinned")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        int messageId = data.get("messageId").getAsInt();
        boolean pinned = data.get("pinned").getAsBoolean();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) return;
            PrivateChat chat = chatFor(chatId);
            long selfId = UserConfig.getInstance(account).getClientUserId();
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (chat != null && "channel".equals(chat.getKind())) {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages();
                update.pinned = pinned;
                update.channel_id = chatId;
                update.messages.add(messageId);
                updates.add(update);
            } else if (chat != null) {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages();
                update.pinned = pinned;
                update.peer = MygramRequestRouter.peer(chat);
                update.messages.add(messageId);
                updates.add(update);
            }
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyUpdates(updates, new ArrayList<>(), chats);
        });
    }

    private void handleTyping(JsonObject data) {
        if (!data.has("chatId") || !data.has("userId")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        long userId = data.get("userId").getAsLong();
        String displayName = data.has("displayName") && !data.get("displayName").isJsonNull()
                ? data.get("displayName").getAsString() : "";
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (userId == selfId) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null || "channel".equals(chat.getKind())) {
                return;
            }
            TLRPC.TL_sendMessageTypingAction action = new TLRPC.TL_sendMessageTypingAction();
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if ("group".equals(chat.getKind())) {
                TL_update.TL_updateChannelUserTyping update = new TL_update.TL_updateChannelUserTyping();
                update.channel_id = chatId;
                update.from_id = new TLRPC.TL_peerUser();
                update.from_id.user_id = userId;
                update.action = action;
                updates.add(update);
            } else {
                TL_update.TL_updateUserTyping update = new TL_update.TL_updateUserTyping();
                update.user_id = userId;
                update.action = action;
                updates.add(update);
            }
            ArrayList<TLRPC.User> users = new ArrayList<>();
            PrivateUser typingUser = new PrivateUser(userId, "", null, null, null, displayName, "", false, false, 0L, null, null);
            MygramRequestRouter.addUser(users, typingUser, selfId);
            MygramRequestRouter.addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            applyUpdates(updates, users, new ArrayList<>());
        });
    }

    private void handleReadUpdate(JsonObject data) {
        if (!data.has("chatId") || !data.has("lastReadId")) {
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        long userId = data.has("userId") ? data.get("userId").getAsLong() : 0;
        int lastReadId = data.get("lastReadId").getAsInt();
        long selfId = UserConfig.getInstance(account).getClientUserId();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                return;
            }
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                if (userId == selfId) {
                    TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();
                    update.channel_id = chatId;
                    update.max_id = lastReadId;
                    update.still_unread_count = 0;
                    updates.add(update);
                } else {
                    TL_update.TL_updateReadChannelOutbox update = new TL_update.TL_updateReadChannelOutbox();
                    update.channel_id = chatId;
                    update.max_id = lastReadId;
                    updates.add(update);
                }
            } else if (userId == selfId) {
                TL_update.TL_updateReadHistoryInbox update = new TL_update.TL_updateReadHistoryInbox();
                update.peer = MygramRequestRouter.peer(chat);
                update.max_id = lastReadId;
                update.still_unread_count = 0;
                updates.add(update);
            } else {
                TL_update.TL_updateReadHistoryOutbox update = new TL_update.TL_updateReadHistoryOutbox();
                update.peer = MygramRequestRouter.peer(chat);
                update.max_id = lastReadId;
                updates.add(update);
            }
            applyUpdates(updates, new ArrayList<>(), new ArrayList<>());
        });
    }

    private void handlePresence(JsonObject data) {
        if (!data.has("userId")) {
            return;
        }
        long userId = data.get("userId").getAsLong();
        boolean online = data.has("online") && data.get("online").getAsBoolean();
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (userId == selfId) {
            return;
        }
        int now = (int) (System.currentTimeMillis() / 1000);
        TLRPC.UserStatus status;
        if (online) {
            TLRPC.TL_userStatusOnline onlineStatus = new TLRPC.TL_userStatusOnline();
            onlineStatus.expires = now + 60;
            status = onlineStatus;
        } else {
            TLRPC.TL_userStatusOffline offlineStatus = new TLRPC.TL_userStatusOffline();
            offlineStatus.expires = now;
            status = offlineStatus;
        }
        Utilities.stageQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            TL_update.TL_updateUserStatus update = new TL_update.TL_updateUserStatus();
            update.user_id = userId;
            update.status = status;
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            updates.add(update);
            applyUpdatesOnStage(updates, new ArrayList<>(), new ArrayList<>());
        });
    }

    private PrivateChat chatFor(long chatId) {
        PrivateChat chat = MygramRequestRouter.cachedChat(chatId);
        if (chat != null) {
            return chat;
        }
        try {
            for (PrivateChat item : client.listChats()) {
                MygramRequestRouter.rememberChat(item);
                if (item.getId() == chatId) {
                    chat = item;
                }
            }
        } catch (Throwable ignore) {
        }
        return chat;
    }

    private void reloadDialogs() {
        mainHandler.post(() -> {
            if (stopped) {
                return;
            }
            MessagesController controller = MessagesController.getInstance(account);
            controller.loadDialogs(0, 0, 100, false);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        });
    }

    private void applyUpdates(ArrayList<TLRPC.Update> updates, ArrayList<TLRPC.User> users, ArrayList<TLRPC.Chat> chats) {
        Utilities.stageQueue.postRunnable(() -> {
            if (!stopped) {
                applyUpdatesOnStage(updates, users, chats);
            }
        });
    }

    private void applyUpdatesOnStage(ArrayList<TLRPC.Update> updates, ArrayList<TLRPC.User> users, ArrayList<TLRPC.Chat> chats) {
        try {
            MessagesController.getInstance(account).processUpdateArray(updates, users, chats, false, (int) (System.currentTimeMillis() / 1000));
        } catch (Throwable t) {
            FileLog.e("MygramRealtime applyUpdates: " + t);
        }
    }
}
