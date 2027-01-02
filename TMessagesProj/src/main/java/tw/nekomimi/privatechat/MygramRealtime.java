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
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import tw.nekomimi.privatechat.net.PrivateChatDetail;
import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateChat;
import tw.nekomimi.privatechat.net.PrivateJoinRequest;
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
    // All fields below are touched only from Utilities.stageQueue.
    private final TreeMap<Integer, JsonObject> pendingPtsEvents = new TreeMap<>();
    private int inflightPts = -1;
    private JsonObject inflightPtsEvent;
    private boolean ptsRetryScheduled;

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

    /** Refreshes dialogs after updates.getDifference changed chats or membership. */
    static void onDifferenceResync(int account) {
        MygramRealtime current;
        synchronized (LOCK) {
            current = instance;
        }
        if (current != null && !current.stopped && current.account == account) {
            current.reloadDialogs();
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
        Utilities.stageQueue.postRunnable(() -> {
            if (!stopped) {
                requestDifference();
            }
        });
        // getDifference() drops its single in-flight request if the socket opens
        // during a transient network error. Re-requesting after opening catches us up.
        scheduleSyncAttempt(2500L);
        scheduleSyncAttempt(5000L);
    }

    private void scheduleSyncAttempt(long delayMs) {
        mainHandler.postDelayed(() -> {
            if (stopped) {
                return;
            }
            Utilities.stageQueue.postRunnable(() -> {
                if (!stopped) {
                    requestDifference();
                }
            });
        }, delayMs);
    }

    private void onClosed(String reason) {
        connectInFlight.set(false);
        if (socketOpenedAt > 0 && SystemClock.elapsedRealtime() - socketOpenedAt > 15000L) {
            reconnectAttempts = 0;
        }
        FileLog.d("MygramRealtime ws closed: " + (reason == null ? "unknown" : reason));
        boolean authRevoked = "password_changed".equals(reason) || "unauthorized".equals(reason)
                || "device_revoked".equals(reason);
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
                case "message.edit":
                case "message.delete":
                case "scheduled.delete":
                case "message.reactions":
                case "message.pin":
                case "chat.new":
                case "chat.update":
                case "chat.deleted":
                case "member.update":
                case "joinRequest.update":
                case "read.update": {
                    int pts = root.has("pts") && !root.get("pts").isJsonNull()
                            ? root.get("pts").getAsInt() : 0;
                    if (pts > 0) {
                        queuePtsEvent(pts, root);
                    } else {
                        // Servers predating the sync log did not attach PTS. Refresh
                        // the dialog list so they still show updates while connected.
                        reloadDialogs();
                    }
                    break;
                }
                case "typing":
                    handleTyping(data);
                    break;
                case "session.revoked":
                    if (!MygramRequestRouter.isPasswordChangePending()
                            && MygramRequestRouter.expireSessionIfTokenMatches(account, token)) {
                        stopped = true;
                    }
                    break;
                case "device.revoked": {
                    // Normally the server closes this socket with 4002. The very first
                    // upgraded connection can still carry a legacy token, so it receives
                    // the event without being closed server-side. Match the device id
                    // locally and expire the current session explicitly.
                    String revokedDeviceId = data.has("deviceId") && !data.get("deviceId").isJsonNull()
                            ? data.get("deviceId").getAsString() : "";
                    MygramE2ee.Identity localIdentity = MygramE2ee.identity();
                    if (!revokedDeviceId.isEmpty() && localIdentity != null
                            && revokedDeviceId.equals(localIdentity.deviceId)) {
                        Context context = ApplicationLoader.applicationContext;
                        String currentToken = context == null ? null : PrivateSession.INSTANCE.token(context);
                        if (currentToken != null && !currentToken.isEmpty()
                                && MygramRequestRouter.expireSessionIfTokenMatches(account, currentToken)) {
                            stopped = true;
                        }
                    }
                    break;
                }
                case "hello":
                    reconnectAttempts = 0;
                    break;
                case "presence":
                    handlePresence(data);
                    break;
                default:
                    break;
            }
        } catch (Throwable ignore) {
        }
    }

    /** Serialises durable events through the server PTS stream before touching the UI pipeline. */
    private void queuePtsEvent(int pts, JsonObject root) {
        Utilities.stageQueue.postRunnable(() -> {
            if (stopped || pts <= 0 || pts == inflightPts || pts <= lastPts()) {
                return;
            }
            pendingPtsEvents.put(pts, root);
            drainPtsQueue();
        });
    }

    private int lastPts() {
        return MessagesStorage.getInstance(account).getLastPtsValue();
    }

    private void drainPtsQueue() {
        if (stopped || inflightPts >= 0) {
            return;
        }
        while (!pendingPtsEvents.isEmpty()) {
            int last = lastPts();
            Map.Entry<Integer, JsonObject> entry = pendingPtsEvents.firstEntry();
            int pts = entry.getKey();
            if (pts <= last) {
                pendingPtsEvents.pollFirstEntry();
                continue;
            }
            if (pts != last + 1) {
                requestDifference();
                schedulePtsRetry();
                return;
            }
            entry = pendingPtsEvents.pollFirstEntry();
            inflightPts = pts;
            inflightPtsEvent = entry.getValue();
            try {
                JsonObject root = inflightPtsEvent;
                JsonObject data = root.has("data") && root.get("data").isJsonObject()
                        ? root.getAsJsonObject("data") : new JsonObject();
                dispatchPtsEvent(root.get("type").getAsString(), data, pts);
            } catch (Throwable t) {
                FileLog.e("MygramRealtime pts dispatch: " + t);
                pendingPtsEvents.put(pts, inflightPtsEvent);
                inflightPts = -1;
                inflightPtsEvent = null;
                reloadDialogs();
                requestDifference();
                schedulePtsRetry();
            }
            return;
        }
    }

    private void dispatchPtsEvent(String type, JsonObject data, int pts) {
        switch (type) {
            case "message.new":
                handleNewMessage(data, pts);
                break;
            case "message.edit":
                handleEditMessage(data, pts);
                break;
            case "message.delete":
                handleDeleteMessage(data, pts);
                break;
            case "scheduled.delete":
                handleScheduledDelete(data, pts);
                break;
            case "message.reactions":
                handleReactionUpdate(data, pts);
                break;
            case "message.pin":
                handlePinUpdate(data, pts);
                break;
            case "read.update":
                handleReadUpdate(data, pts);
                break;
            case "joinRequest.update":
                handleJoinRequestUpdate(data, pts);
                break;
            case "chat.new":
            case "chat.update":
            case "chat.deleted":
            case "member.update":
                reloadDialogs();
                finishPts(pts, true);
                break;
            default:
                finishPts(pts, false);
                break;
        }
    }

    private void finishPts(int pts, boolean resync) {
        Utilities.stageQueue.postRunnable(() -> completePtsEvent(pts, resync, false));
    }

    private void retryPts(int pts, boolean resync) {
        Utilities.stageQueue.postRunnable(() -> completePtsEvent(pts, resync, true));
    }

    private void completePtsEvent(int pts, boolean resync, boolean retry) {
        if (pts != inflightPts) {
            return;
        }
        int last = lastPts();
        boolean gap = pts > last + 1;
        if (retry || gap) {
            if (inflightPtsEvent != null) {
                pendingPtsEvents.put(pts, inflightPtsEvent);
            }
            inflightPts = -1;
            inflightPtsEvent = null;
            if (!stopped) {
                if (resync) {
                    reloadDialogs();
                }
                requestDifference();
                schedulePtsRetry();
            }
            return;
        }
        if (pts == last + 1) {
            try {
                MessagesStorage storage = MessagesStorage.getInstance(account);
                storage.setLastPtsValue(pts);
                storage.saveDiffParams(storage.getLastSeqValue(), storage.getLastPtsValue(),
                        storage.getLastDateValue(), storage.getLastQtsValue());
            } catch (Throwable t) {
                FileLog.e("MygramRealtime advance pts: " + t);
            }
        }
        inflightPts = -1;
        inflightPtsEvent = null;
        if (stopped) {
            return;
        }
        if (resync) {
            reloadDialogs();
        }
        drainPtsQueue();
    }

    private void requestDifference() {
        if (stopped) {
            return;
        }
        try {
            MessagesController.getInstance(account).getDifference();
        } catch (Throwable t) {
            FileLog.e("MygramRealtime getDifference: " + t);
        }
    }

    private void schedulePtsRetry() {
        if (ptsRetryScheduled || stopped) {
            return;
        }
        ptsRetryScheduled = true;
        mainHandler.postDelayed(() -> {
            ptsRetryScheduled = false;
            Utilities.stageQueue.postRunnable(() -> {
                if (stopped || pendingPtsEvents.isEmpty()) {
                    return;
                }
                if (pendingPtsEvents.firstKey() > lastPts() + 1) {
                    requestDifference();
                }
                drainPtsQueue();
                if (!pendingPtsEvents.isEmpty()) {
                    // getDifference() is asynchronous and de-duplicates concurrent
                    // calls. Keep polling until its state advance lets the queued
                    // event drain instead of relying on another socket event.
                    schedulePtsRetry();
                }
            });
        }, 1500L);
    }

    private void handleNewMessage(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("message")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            finishPts(pts, false);
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (source.getSenderId() == selfId && source.getClientMsgId() != null
                && MygramRequestRouter.consumeRecentSend(source.getClientMsgId())) {
            // The send path already inserted this message optimistically, but the
            // event still owns a PTS slot and must advance the sync cursor.
            finishPts(pts, false);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            Long prev = deliveredMax.get(chatId);
            if (prev != null && source.getId() <= prev) {
                finishPts(pts, false);
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                FileLog.d("MygramRealtime new msg chat=" + chatId + " id=" + source.getId() + " chat cache miss, reloading dialogs");
                retryPts(pts, true);
                return;
            }
            deliveredMax.put(chatId, source.getId());
            TLRPC.Message tl = MygramRequestRouter.message(source, chat, selfId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
                update.message = tl;
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            } else {
                TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
                update.message = tl;
                update.pts = pts;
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
            applyPtsUpdates(updates, users, chats, pts);
        });
    }

    private void handleEditMessage(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("message")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            finishPts(pts, false);
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                retryPts(pts, true);
                return;
            }
            TLRPC.Message tl = MygramRequestRouter.message(source, chat, selfId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateEditChannelMessage update = new TL_update.TL_updateEditChannelMessage();
                update.message = tl;
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            } else {
                TL_update.TL_updateEditMessage update = new TL_update.TL_updateEditMessage();
                update.message = tl;
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            }
            ArrayList<TLRPC.User> users = new ArrayList<>();
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addUser(users, source.getSender(), selfId);
            MygramRequestRouter.addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            MygramRequestRouter.addUser(users, chat.getPeer(), selfId);
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyPtsUpdates(updates, users, chats, pts);
        });
    }

    private void handleDeleteMessage(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("messageId")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        int messageId = data.get("messageId").getAsInt();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                finishPts(pts, true);
                return;
            }
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateDeleteChannelMessages update = new TL_update.TL_updateDeleteChannelMessages();
                update.channel_id = chatId;
                update.messages.add(messageId);
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            } else {
                TL_update.TL_updateDeleteMessages update = new TL_update.TL_updateDeleteMessages();
                update.messages.add(messageId);
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            }
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addChat(chats, chat, UserConfig.getInstance(account).getClientUserId());
            applyPtsUpdates(updates, new ArrayList<>(), chats, pts);
        });
    }

    private void handleScheduledDelete(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("messageId")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        int messageId = data.get("messageId").getAsInt();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                finishPts(pts, true);
                return;
            }
            TL_update.TL_updateDeleteScheduledMessages update = new TL_update.TL_updateDeleteScheduledMessages();
            update.peer = MygramRequestRouter.peer(chat);
            update.messages.add(messageId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            updates.add(update);
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addChat(chats, chat, UserConfig.getInstance(account).getClientUserId());
            applyPtsUpdates(updates, new ArrayList<>(), chats, pts);
        });
    }

    private void handleReactionUpdate(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("message")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
        if (source == null) {
            finishPts(pts, false);
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) return;
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                retryPts(pts, true);
                return;
            }
            TLRPC.Message tl = MygramRequestRouter.message(source, chat, selfId);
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
            applyPtsUpdates(updates, users, chats, pts);
        });
    }

    private void handlePinUpdate(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("messageId") || !data.has("pinned")) {
            finishPts(pts, false);
            return;
        }
        long chatId = data.get("chatId").getAsLong();
        int messageId = data.get("messageId").getAsInt();
        boolean pinned = data.get("pinned").getAsBoolean();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) return;
            PrivateChat chat = chatFor(chatId);
            if (chat == null) {
                retryPts(pts, true);
                return;
            }
            long selfId = UserConfig.getInstance(account).getClientUserId();
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages();
                update.pinned = pinned;
                update.channel_id = chatId;
                update.messages.add(messageId);
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            } else {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages();
                update.pinned = pinned;
                update.peer = MygramRequestRouter.peer(chat);
                update.messages.add(messageId);
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            }
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            MygramRequestRouter.addChat(chats, chat, selfId);
            applyPtsUpdates(updates, new ArrayList<>(), chats, pts);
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

    private void handleReadUpdate(JsonObject data, int pts) {
        if (!data.has("chatId") || !data.has("lastReadId")) {
            finishPts(pts, false);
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
                retryPts(pts, true);
                return;
            }
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                if (userId == selfId) {
                    TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();
                    update.channel_id = chatId;
                    update.max_id = lastReadId;
                    update.still_unread_count = 0;
                    update.pts = pts;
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
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            } else {
                TL_update.TL_updateReadHistoryOutbox update = new TL_update.TL_updateReadHistoryOutbox();
                update.peer = MygramRequestRouter.peer(chat);
                update.max_id = lastReadId;
                update.pts = pts;
                update.pts_count = 1;
                updates.add(update);
            }
            applyPtsUpdates(updates, new ArrayList<>(), new ArrayList<>(), pts);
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

    /**
     * Refreshes pending join requests through Telegram's own
     * updatePendingJoinRequests pipeline so the open requests screen and
     * ChatActivity badge update immediately after a request/approval.
     */
    private void handleJoinRequestUpdate(JsonObject data, int pts) {
        if (!data.has("chatId")) {
            finishPts(pts, false);
            return;
        }
        final long chatId = data.get("chatId").getAsLong();
        Utilities.globalQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            try {
                PrivateChatDetail detail = client.getChatDetail(chatId);
                List<PrivateJoinRequest> requests = detail.getJoinRequests();
                ArrayList<Long> recent = new ArrayList<>();
                int pending = 0;
                if (requests != null) {
                    pending = requests.size();
                    for (PrivateJoinRequest request : requests) {
                        if (request != null && request.getUser() != null) {
                            recent.add(request.getUser().getId());
                        }
                    }
                }
                TL_update.TL_updatePendingJoinRequests update = new TL_update.TL_updatePendingJoinRequests();
                TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                peer.channel_id = chatId;
                update.peer = peer;
                update.requests_pending = pending;
                update.recent_requesters = recent;
                ArrayList<TLRPC.Update> updates = new ArrayList<>();
                updates.add(update);
                applyPtsUpdates(updates, new ArrayList<>(), new ArrayList<>(), pts, true);
            } catch (Throwable t) {
                FileLog.d("MygramRealtime join-request refresh failed: " + t);
                retryPts(pts, true);
            }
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
        // A difference reset can remove every dialog on the server. Do not rely on
        // loadDialogs() to hit getDialogs(offset_id=0): Telegram persists dialog
        // paging offsets and may skip the request that normally prunes stale rows.
        Utilities.globalQueue.postRunnable(() -> {
            if (!stopped) {
                try {
                    MygramRequestRouter.cleanupStaleDialogs(account, client.listChats());
                } catch (Throwable t) {
                    FileLog.e("MygramRealtime stale dialog cleanup failed: " + t);
                }
            }
        });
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

    private void applyPtsUpdates(ArrayList<TLRPC.Update> updates, ArrayList<TLRPC.User> users,
                                 ArrayList<TLRPC.Chat> chats, int pts) {
        applyPtsUpdates(updates, users, chats, pts, false);
    }

    private void applyPtsUpdates(ArrayList<TLRPC.Update> updates, ArrayList<TLRPC.User> users,
                                 ArrayList<TLRPC.Chat> chats, int pts, boolean resyncDialogs) {
        Utilities.stageQueue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            boolean ok = false;
            try {
                ok = MessagesController.getInstance(account).processUpdateArray(updates, users, chats, false,
                        (int) (System.currentTimeMillis() / 1000));
            } catch (Throwable t) {
                FileLog.e("MygramRealtime applyPtsUpdates: " + t);
            }
            if (ok) {
                completePtsEvent(pts, resyncDialogs, false);
            } else {
                completePtsEvent(pts, true, true);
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
