package tw.nekomimi.privatechat;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import tw.nekomimi.privatechat.net.PrivateApiClient;
import tw.nekomimi.privatechat.net.PrivateForumTopic;
import tw.nekomimi.privatechat.net.PrivateForumTopicsResult;
import tw.nekomimi.privatechat.net.PrivateForumTopicResult;
import tw.nekomimi.privatechat.net.PrivateForumDeleteResult;
import tw.nekomimi.privatechat.net.PrivateRepliesResult;
import tw.nekomimi.privatechat.net.PrivateStickerSet;
import tw.nekomimi.privatechat.net.PrivateStickerItem;
import tw.nekomimi.privatechat.net.PrivateApiException;
import tw.nekomimi.privatechat.net.PrivateChat;
import tw.nekomimi.privatechat.net.PrivateChatBan;
import tw.nekomimi.privatechat.net.PrivateChatDetail;
import tw.nekomimi.privatechat.net.PrivateBlock;
import tw.nekomimi.privatechat.net.PrivateBlocked;
import tw.nekomimi.privatechat.net.PrivateDialogFilter;
import tw.nekomimi.privatechat.net.PrivatePrivacyRule;
import tw.nekomimi.privatechat.net.PrivateAdminLogEvent;
import tw.nekomimi.privatechat.net.PrivateAdminLogPage;
import tw.nekomimi.privatechat.net.PrivateChatMember;
import tw.nekomimi.privatechat.net.PrivateHistory;
import tw.nekomimi.privatechat.net.PrivateInvite;
import tw.nekomimi.privatechat.net.PrivateInviteExport;
import tw.nekomimi.privatechat.net.PrivateInviteImport;
import tw.nekomimi.privatechat.net.PrivateInviteImporter;
import tw.nekomimi.privatechat.net.PrivateInvitePreview;
import tw.nekomimi.privatechat.net.PrivateJoinDecision;
import tw.nekomimi.privatechat.net.PrivateJoinRequest;
import tw.nekomimi.privatechat.net.PrivateJoinResult;
import tw.nekomimi.privatechat.net.PrivateMessageReactionUser;
import tw.nekomimi.privatechat.net.PrivateMedia;
import tw.nekomimi.privatechat.net.PrivateMessageViews;
import tw.nekomimi.privatechat.net.PrivateReadParticipant;
import tw.nekomimi.privatechat.net.PrivateReadState;
import tw.nekomimi.privatechat.net.PrivateMessage;
import tw.nekomimi.privatechat.net.PrivateReaction;
import tw.nekomimi.privatechat.net.PrivateUser;
import tw.nekomimi.privatechat.net.PrivateSyncDifference;
import tw.nekomimi.privatechat.net.PrivateSyncEvent;
import tw.nekomimi.privatechat.net.PrivateSyncState;

/** Routes the original Nekogram TL request surface to the self-hosted Mygram NP/1 API. */
public final class MygramRequestRouter {
    private MygramRequestRouter() {}

    private static final ConcurrentHashMap<Long, PrivateChat> CHAT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> RECENT_SENDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, byte[]>> UPLOAD_PARTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, byte[]> MEDIA_BYTES = new ConcurrentHashMap<>();
    // Media keys are immutable per media id. Remember an unreadable key so image
    // loaders do not re-download every chunk of a large legacy attachment forever.
    private static final ConcurrentHashMap<Long, String> MEDIA_FAILED_KEYS = new ConcurrentHashMap<>();
    // A server-side 404 is final for this app run: a single picture is fetched in
    // many range requests, and each one would otherwise make the same failing API call.
    private static final ConcurrentHashMap<Long, Long> MEDIA_MISSING_UNTIL = new ConcurrentHashMap<>();
    private static final long MEDIA_MISSING_TTL_MS = 10 * 60_000L;
    private static final AtomicBoolean MEDIA_MISSING_NOTICE_SHOWN = new AtomicBoolean(false);
    private static final ConcurrentHashMap<Long, Long> LIVE_VIDEO_IDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> UPLOADED_TYPES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Object> MEDIA_LOCKS = new ConcurrentHashMap<>();
    private static final ExecutorService MEDIA_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "MygramMedia");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean AUTH_EXPIRED_HANDLED = new AtomicBoolean(false);
    private static final AtomicBoolean PHOTO_CACHE_RESET_DONE = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger UNSUPPORTED_REQUESTS = new java.util.concurrent.atomic.AtomicInteger();
    private static int PASSWORD_CHANGES_PENDING = 0;

    /** Marks an in-flight self-service password change so its own old-token revocation is ignored. */
    public static synchronized void beginPasswordChange() {
        PASSWORD_CHANGES_PENDING++;
    }

    public static synchronized void endPasswordChange() {
        if (PASSWORD_CHANGES_PENDING > 0) PASSWORD_CHANGES_PENDING--;
    }

    public static synchronized boolean isPasswordChangePending() {
        return PASSWORD_CHANGES_PENDING > 0;
    }

    /**
     * Expires the local session only if it still uses the token that the server rejected.
     * A late 401/close from an old token must never wipe a freshly rotated password token.
     */
    public static boolean expireSessionIfTokenMatches(int account, String expectedToken) {
        if (expectedToken == null || expectedToken.isEmpty()) return false;
        Context context = ApplicationLoader.applicationContext;
        if (context == null) return false;
        String current = PrivateSession.INSTANCE.token(context);
        if (current == null || !current.equals(expectedToken)) return false;
        PrivateSession.INSTANCE.clearAuth(context);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                AccountInstance.getInstance(account).getMessagesController().performLogout(2);
            } catch (Throwable t) {
                FileLog.e("MygramRouter logout failed: " + t.getMessage());
            }
        });
        return true;
    }

    /** Fetches the current private profile and updates both the cached user and local-only fields. */
    public static void refreshMe(int account) {
        Context context = ApplicationLoader.applicationContext;
        if (context == null) return;
        final String base = PrivateSession.INSTANCE.baseUrl(context);
        final String requestToken = PrivateSession.INSTANCE.token(context);
        if (base == null || base.isEmpty() || requestToken == null || requestToken.isEmpty()) return;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                PrivateApiClient client = new PrivateApiClient(base, requestToken);
                PrivateUser me = client.me();
                if (me == null) return;
                // Ignore a slow response if the account/server/token changed while it was in flight.
                if (!base.equals(PrivateSession.INSTANCE.baseUrl(context))
                        || !requestToken.equals(PrivateSession.INSTANCE.token(context))) return;
                applySelfUser(account, me);
            } catch (Throwable t) {
                if (t instanceof PrivateApiException && ((PrivateApiException) t).getStatus() == 401) {
                    expireSessionIfTokenMatches(account, requestToken);
                } else {
                    FileLog.e("MygramRouter refreshMe: " + t.getMessage());
                }
            }
        });
    }

    /** One-time cleanup of legacy Nekogram sent_files entries whose single photo size was a 90px thumb. */
    private static void ensurePhotoCacheReset(int account, Context context) {
        if (context == null || !PHOTO_CACHE_RESET_DONE.compareAndSet(false, true)) return;
        try {
            SharedPreferences sp = context.getSharedPreferences("mygram_upgrades", Context.MODE_PRIVATE);
            if (sp.getInt("photo_sent_reset", 0) >= 4) return;
            MessagesStorage.getInstance(account).clearMygramPhotoSentFiles();
            sp.edit().putInt("photo_sent_reset", 4).apply();
            FileLog.d("MygramRouter cleared legacy photo sent-file cache");
        } catch (Throwable t) {
            FileLog.e("MygramRouter photo cache reset failed: " + t);
        }
    }

    static void rememberChat(PrivateChat chat) {
        if (chat != null && chat.getId() > 0) {
            CHAT_CACHE.put(chat.getId(), chat);
        }
    }

    static PrivateChat cachedChat(long chatId) {
        return CHAT_CACHE.get(chatId);
    }

    private static void rememberSend(String clientMsgId) {
        if (clientMsgId == null || clientMsgId.isEmpty()) return;
        long now = System.currentTimeMillis();
        RECENT_SENDS.put(clientMsgId, now);
        if (RECENT_SENDS.size() > 200) {
            for (Map.Entry<String, Long> entry : RECENT_SENDS.entrySet()) {
                if (now - entry.getValue() > 120_000L) RECENT_SENDS.remove(entry.getKey());
            }
        }
    }

    static boolean consumeRecentSend(String clientMsgId) {
        if (clientMsgId == null) return false;
        Long at = RECENT_SENDS.remove(clientMsgId);
        return at != null && System.currentTimeMillis() - at < 120_000L;
    }

    public static boolean handle(int account, TLObject request, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp) {
        Runnable task = () -> runRequest(account, request, onComplete, onCompleteTimestamp);
        if (request instanceof TLRPC.TL_upload_getFile) {
            MEDIA_EXECUTOR.execute(task);
        } else {
            Utilities.globalQueue.postRunnable(task);
        }
        return true;
    }

    private static void runRequest(int account, TLObject request, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp) {
        TLObject response = null;
        TLRPC.TL_error error = null;
        Context context = ApplicationLoader.applicationContext;
        String requestToken = null;
        try {
            String token = PrivateSession.INSTANCE.token(context);
            requestToken = token;
            if (token == null) {
                throw new PrivateApiException(401, MygramStrings.pick("请先登录 Mygram 服务器", "Please sign in to the Mygram server first"));
            }
            MygramConnectionService.start(context);
            MygramRealtime.ensureStarted(account, context);
            ensurePhotoCacheReset(account, context);
            PrivateApiClient client = new PrivateApiClient(PrivateSession.INSTANCE.baseUrl(context), token);
            response = execute(account, client, request);
            AUTH_EXPIRED_HANDLED.set(false);
        } catch (PrivateApiException e) {
            FileLog.e("MygramRouter " + request.getClass().getSimpleName() + " -> HTTP " + e.getStatus() + " " + e.getMessage());
            if (e.getStatus() == 401 && context != null) {
                expireSessionIfTokenMatches(account, requestToken);
            }
            error = error(e.getStatus(), e.getMessage());
        } catch (MediaUnavailableException e) {
            // Already reported once for this media id. FileLoadOperation still needs
            // the 404 result, but every cached range request must not add another log line.
            error = error(404, e.getMessage());
        } catch (Throwable e) {
            String message = e.getMessage();
            FileLog.e("MygramRouter " + request.getClass().getSimpleName() + " -> " + e.getClass().getSimpleName() + ": " + message);
            error = error(500, message == null ? MygramStrings.pick("Mygram 请求失败", "Mygram request failed") : message);
        }
        if (response == null && error == null) {
            int unsupportedCount = UNSUPPORTED_REQUESTS.incrementAndGet();
            if (unsupportedCount <= 5 || unsupportedCount % 200 == 0) {
                FileLog.d("MygramRouter unsupported #" + unsupportedCount + " " + request.getClass().getSimpleName() + " account=" + account);
            }
            error = error(501, MygramStrings.pick("Mygram 暂不支持此功能", "This feature isn't available in Mygram"));
        }
        final TLObject finalResponse = response;
        final TLRPC.TL_error finalError = error;
        Utilities.stageQueue.postRunnable(() -> {
            if (onComplete != null) {
                onComplete.run(finalResponse, finalError);
            } else if (onCompleteTimestamp != null) {
                onCompleteTimestamp.run(finalResponse, finalError, System.currentTimeMillis());
            } else if (finalResponse instanceof TLRPC.Updates) {
                AccountInstance.getInstance(account).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);
            }
            if (finalResponse != null) {
                finalResponse.freeResources();
            }
        });
    }

    private static TLObject execute(int account, PrivateApiClient client, TLObject request) throws Exception {
        long selfId = UserConfig.getInstance(account).getClientUserId();
        TLObject extended = extendedRequest(account, client, request, selfId);
        if (extended != null) return extended;
        if (request instanceof TLRPC.TL_updates_getState) {
            PrivateSyncState state = client.getSyncState();
            TLRPC.TL_updates_state res = new TLRPC.TL_updates_state();
            res.date = (int) state.getDate();
            res.pts = state.getPts();
            res.qts = 0;
            res.seq = 1;
            res.unread_count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_updates_getDifference) {
            return syncDifference(account, client, (TLRPC.TL_updates_getDifference) request, selfId);
        }
        if (request instanceof TLRPC.TL_help_getPromoData) {
            TLRPC.TL_help_promoDataEmpty res = new TLRPC.TL_help_promoDataEmpty();
            res.expires = (int) (System.currentTimeMillis() / 1000) + 3600;
            return res;
        }
        if (request instanceof TLRPC.TL_contacts_getStatuses) {
            return new org.telegram.tgnet.Vector<TLRPC.TL_contactStatus>(TLRPC.TL_contactStatus::TLdeserialize);
        }
        if (request instanceof TLRPC.TL_contacts_getBlocked) {
            TLRPC.TL_contacts_blocked res = new TLRPC.TL_contacts_blocked();
            PrivateBlocked blocked = client.listBlockedUsers();
            if (blocked.getBlocked() != null) {
                for (PrivateBlock item : blocked.getBlocked()) {
                    if (item == null || item.getUserId() == 0) continue;
                    TLRPC.TL_peerBlocked row = new TLRPC.TL_peerBlocked();
                    row.peer_id = peerUserTl(item.getUserId());
                    row.date = (int) Math.max(0, item.getDate());
                    res.blocked.add(row);
                }
            }
            if (blocked.getUsers() != null) {
                for (PrivateUser user : blocked.getUsers()) addUser(res.users, user, selfId);
            }
            return res;
        }
        if (request instanceof TL_account.getNotifySettings) {
            TL_account.getNotifySettings req = (TL_account.getNotifySettings) request;
            return notifySettingsForAccount(account, req.peer);
        }
        if (request instanceof TL_account.updateNotifySettings) {
            TL_account.updateNotifySettings req = (TL_account.updateNotifySettings) request;
            updateNotifySettingsForAccount(account, req.peer, req.settings, selfId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.resetNotifySettings) {
            resetNotifySettingsForAccount(account);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.getReactionsNotifySettings) {
            return reactionsNotifySettings(account);
        }
        if (request instanceof TL_account.setReactionsNotifySettings) {
            return saveReactionsNotifySettings(account, ((TL_account.setReactionsNotifySettings) request).settings);
        }
        if (request instanceof TLRPC.TL_messages_markDialogUnread) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_readMentions || request instanceof TLRPC.TL_messages_readReactions) {
            TLRPC.TL_messages_affectedHistory res = new TLRPC.TL_messages_affectedHistory();
            res.pts = 0;
            res.pts_count = 0;
            res.offset = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_help_getAppConfig) {
            return new TLRPC.TL_help_appConfigNotModified();
        }
        if (request instanceof TL_account.getWebBrowserSettings) {
            TL_account.TL_webBrowserSettings res = new TL_account.TL_webBrowserSettings();
            res.hash = 1;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getInlineBotResults) {
            return inlineGifResults(client, (TLRPC.TL_messages_getInlineBotResults) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            return sendInlineGifResult(client, (TLRPC.TL_messages_sendInlineBotResult) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getSearchCounters) {
            return searchCounters(client, (TLRPC.TL_messages_getSearchCounters) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_search) {
            return searchMessages(client, (TLRPC.TL_messages_search) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_forwardMessages) {
            return forwardMessages(client, (TLRPC.TL_messages_forwardMessages) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getDialogs) {
            return getDialogs(account, client, (TLRPC.TL_messages_getDialogs) request, selfId);
        }
        if (request instanceof TLRPC.TL_upload_saveFilePart) {
            TLRPC.TL_upload_saveFilePart req = (TLRPC.TL_upload_saveFilePart) request;
            storeUploadPart(req.file_id, req.file_part, bufferBytes(req.bytes));
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_upload_saveBigFilePart) {
            TLRPC.TL_upload_saveBigFilePart req = (TLRPC.TL_upload_saveBigFilePart) request;
            storeUploadPart(req.file_id, req.file_part, bufferBytes(req.bytes));
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_upload_getFile) {
            return getFile(client, (TLRPC.TL_upload_getFile) request);
        }
        if (request instanceof TLRPC.TL_messages_uploadMedia) {
            TLRPC.TL_messages_uploadMedia req = (TLRPC.TL_messages_uploadMedia) request;
            UploadedMedia uploaded = uploadInputMedia(client, req.media);
            if ("photo".equals(uploaded.type)) {
                TLRPC.TL_messageMediaPhoto mp = new TLRPC.TL_messageMediaPhoto();
                mp.flags |= 1;
                int w = uploaded.media.getWidth() > 0 ? (int) uploaded.media.getWidth() : 1280;
                int h = uploaded.media.getHeight() > 0 ? (int) uploaded.media.getHeight() : 1280;
                mp.photo = photoTl(uploaded.media.getId(), w, h, uploaded.media.getSize());
                return mp;
            }
            TLRPC.TL_messageMediaDocument md = new TLRPC.TL_messageMediaDocument();
            md.flags |= 1;
            if ("video".equals(uploaded.type) || "video_note".equals(uploaded.type)) md.video = true;
            if ("video_note".equals(uploaded.type)) md.round = true;
            md.document = documentTl(uploaded.media, uploaded.type);
            return md;
        }
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req = (TLRPC.TL_messages_sendMedia) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat chat = chat(client, chatId);
            Long replyTo = replyToId(req.reply_to);
            Long topicId = replyTopicId(req.reply_to);
            PrivateMessage sent = sendSingleMedia(client, chat, req.media, req.message, req.random_id, replyTo, 0L, req.silent, req.schedule_date, topicId == null ? 0L : topicId);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            TLRPC.Message tl = message(sent, chat, selfId);
            tl.random_id = req.random_id;
            res.updates.add(messageIdUpdate(req.random_id, sent.getId()));
            res.updates.add(newMessageUpdate(chat, tl));
            addChat(res.chats, chat, selfId);
            addUser(res.users, sent.getSender(), selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia req = (TLRPC.TL_messages_sendMultiMedia) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat chat = chat(client, chatId);
            Long replyTo = replyToId(req.reply_to);
            Long topicId = replyTopicId(req.reply_to);
            long groupedId = 0L;
            if (req.multi_media != null && req.multi_media.size() > 1) {
                groupedId = System.currentTimeMillis() << 20 | (java.util.concurrent.ThreadLocalRandom.current().nextLong() & 0xfffffL);
                if (groupedId == 0) groupedId = 1L;
            }
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            for (TLRPC.TL_inputSingleMedia item : req.multi_media) {
                if (item == null || item.media == null) continue;
                PrivateMessage sent = sendSingleMedia(client, chat, item.media, item.message, item.random_id, replyTo, groupedId, req.silent, req.schedule_date, topicId == null ? 0L : topicId);
                TLRPC.Message tl = message(sent, chat, selfId);
                tl.random_id = item.random_id;
                if (groupedId != 0L) {
                    tl.grouped_id = groupedId;
                    tl.flags |= 1 << 17;
                }
                res.updates.add(messageIdUpdate(item.random_id, sent.getId()));
                res.updates.add(newMessageUpdate(chat, tl));
                addChat(res.chats, chat, selfId);
                addUser(res.users, sent.getSender(), selfId);
            }
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_photos_uploadProfilePhoto) {
            TLRPC.TL_photos_uploadProfilePhoto req = (TLRPC.TL_photos_uploadProfilePhoto) request;
            if (req.file == null) {
                throw new PrivateApiException(400, MygramStrings.pick("缺少头像文件", "Missing avatar file"));
            }
            PrivateMedia media = uploadInputFile(client, req.file, "image/jpeg", "avatar.jpg", true, 0, 0, 0, false);
            PrivateUser updated = client.updateMe(null, null, media.getId());
            applySelfUser(account, updated);
            return photosPhoto(updated, media, selfId);
        }
        if (request instanceof TLRPC.TL_photos_updateProfilePhoto) {
            TLRPC.TL_photos_updateProfilePhoto req = (TLRPC.TL_photos_updateProfilePhoto) request;
            if (req.id == null || req.id.id <= 0) {
                throw new PrivateApiException(400, MygramStrings.pick("缺少头像", "Missing avatar"));
            }
            PrivateUser updated = client.updateMe(null, null, req.id.id);
            applySelfUser(account, updated);
            return photosPhoto(updated, null, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getMessages) {
            TLRPC.TL_messages_getMessages req = (TLRPC.TL_messages_getMessages) request;
            TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null || id <= 0) continue;
                    PrivateMessage pm;
                    try {
                        pm = client.getMessage(id.longValue());
                    } catch (Throwable t) {
                        continue;
                    }
                    PrivateChat chat = chat(client, pm.getChatId());
                    TLRPC.Message tl = message(pm, chat, selfId);
                    res.messages.add(tl);
                    addUser(res.users, pm.getSender(), selfId);
                    addChat(res.chats, chat, selfId);
                    if (chat.getPeer() != null) addUser(res.users, chat.getPeer(), selfId);
                }
            }
            res.count = res.messages.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getHistory) {
            TLRPC.TL_messages_getHistory req = (TLRPC.TL_messages_getHistory) request;
            long chatId = resolveChatId(client, req.peer);
            int pageLimit = Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100));
            PrivateHistory history = req.offset_id <= 1 ? client.getHistory(chatId, 0, 0, pageLimit) : client.getHistory(chatId, req.offset_id, req.add_offset, pageLimit);
            long totalLong = history.getTotal() > 0 ? history.getTotal() : history.getMessages().size();
            int total = (int) Math.min(Integer.MAX_VALUE, totalLong);
            TLRPC.messages_Messages res = total > history.getMessages().size() ? new TLRPC.TL_messages_messagesSlice() : new TLRPC.TL_messages_messages();
            res.count = total;
            PrivateChat chat = chat(client, chatId);
            List<PrivateMessage> source = history.getMessages();
            for (int i = source.size() - 1; i >= 0; i--) {
                PrivateMessage msg = source.get(i);
                res.messages.add(message(msg, chat, selfId));
                addUser(res.users, msg.getSender(), selfId);
            }
            addChat(res.chats, chat, selfId);
            if (chat.getPeer() != null) addUser(res.users, chat.getPeer(), selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage req = (TLRPC.TL_messages_sendMessage) request;
            long chatId = resolveChatId(client, req.peer);
            Long replyTo = null;
            if (req.reply_to != null && req.reply_to.reply_to_msg_id != 0) replyTo = (long) req.reply_to.reply_to_msg_id;
            Long topicId = replyTopicId(req.reply_to);
            String clientMsgId = Long.toUnsignedString(req.random_id);
            rememberSend(clientMsgId);
            PrivateMessage sent = client.sendMessage(chatId, req.message, clientMsgId, replyTo, null, req.silent, req.schedule_date, topicId == null ? 0L : topicId);
            PrivateChat chat = chat(client, chatId);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            TLRPC.Message tl = message(sent, chat, selfId);
            tl.random_id = req.random_id;
            res.updates.add(messageIdUpdate(req.random_id, sent.getId()));
            res.updates.add(newMessageUpdate(chat, tl));
            addChat(res.chats, chat, selfId);
            addUser(res.users, sent.getSender(), selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (sent.getCreatedAt() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory req = (TLRPC.TL_messages_readHistory) request;
            if (req.peer instanceof TLRPC.TL_inputPeerUser && ((TLRPC.TL_inputPeerUser) req.peer).user_id == selfId) {
                TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
                res.pts = req.max_id;
                res.pts_count = 0;
                return res;
            }
            long chatId = resolveChatId(client, req.peer);
            client.markRead(chatId, req.max_id > 0 ? (long) req.max_id : null);
            TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
            res.pts = req.max_id;
            res.pts_count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getOutboxReadDate) {
            TLRPC.TL_messages_getOutboxReadDate req = (TLRPC.TL_messages_getOutboxReadDate) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat targetChat = chat(client, chatId);
            if (req.msg_id > targetChat.getPeerLastReadId()) {
                throw new PrivateApiException(400, "READ_DATE_UNSET");
            }
            long readAt = targetChat.getPeerLastReadAt();
            if (readAt <= 0) {
                try {
                    PrivateMessage pm = client.getMessage(req.msg_id);
                    readAt = pm.getCreatedAt();
                } catch (Throwable ignored) {}
            }
            if (readAt <= 0) readAt = System.currentTimeMillis();
            TLRPC.TL_outboxReadDate res = new TLRPC.TL_outboxReadDate();
            res.date = (int) (readAt / 1000L);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_deleteMessages) {
            TLRPC.TL_messages_deleteMessages req = (TLRPC.TL_messages_deleteMessages) request;
            int max = 0;
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    // revoke=true means delete for everyone; otherwise only hide it for this account.
                    if (req.revoke) client.deleteMessage(id.longValue()); else client.hideMessage(id.longValue());
                    max = Math.max(max, id);
                }
            }
            TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
            res.pts = max;
            res.pts_count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_deleteHistory) {
            TLRPC.TL_messages_deleteHistory req = (TLRPC.TL_messages_deleteHistory) request;
            long cid = resolveChatId(client, req.peer);
            client.clearHistory(cid, req.max_id <= 0 ? Long.MAX_VALUE : req.max_id, req.revoke);
            TLRPC.TL_messages_affectedHistory res = new TLRPC.TL_messages_affectedHistory();
            res.pts = 0;
            res.pts_count = 0;
            res.offset = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_channels_deleteHistory) {
            TLRPC.TL_channels_deleteHistory req = (TLRPC.TL_channels_deleteHistory) request;
            long cid = req.channel == null ? 0 : req.channel.channel_id;
            client.clearHistory(cid, req.max_id <= 0 ? Long.MAX_VALUE : req.max_id, req.for_everyone);
            return new TLRPC.TL_updates();
        }
        if (request instanceof TLRPC.TL_messages_getMessageEditData) {
            TLRPC.TL_messages_messageEditData res = new TLRPC.TL_messages_messageEditData();
            res.flags = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_editMessage) {
            TLRPC.TL_messages_editMessage req = (TLRPC.TL_messages_editMessage) request;
            PrivateMessage edited = client.editMessage(req.id, req.message);
            PrivateChat chat = chat(client, edited.getChatId());
            TLRPC.Message message = message(edited, chat, selfId);
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            if (!"dm".equals(chat.getKind())) {
                TL_update.TL_updateEditChannelMessage u = new TL_update.TL_updateEditChannelMessage();
                u.message = message;
                updates.add(u);
            } else {
                TL_update.TL_updateEditMessage u = new TL_update.TL_updateEditMessage();
                u.message = message;
                updates.add(u);
            }
            TLRPC.TL_updateShort res = new TLRPC.TL_updateShort();
            res.update = updates.isEmpty() ? null : updates.get(0);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getPeerSettings) {
            TLRPC.TL_messages_getPeerSettings req = (TLRPC.TL_messages_getPeerSettings) request;
            TLRPC.TL_messages_peerSettings res = new TLRPC.TL_messages_peerSettings();
            res.settings = new TLRPC.TL_peerSettings();
            if (req.peer != null && req.peer.user_id != 0) {
                boolean blocked = client.isUserBlocked(req.peer.user_id);
                res.settings.add_contact = true;
                res.settings.flags |= 1 << 1;
                if (!blocked) {
                    res.settings.block_contact = true;
                    res.settings.flags |= 1 << 2;
                }
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_setTyping) {
            TLRPC.TL_messages_setTyping req = (TLRPC.TL_messages_setTyping) request;
            if (req.action instanceof TLRPC.TL_sendMessageTypingAction) {
                try {
                    long chatId = resolveChatId(client, req.peer);
                    MygramRealtime.sendTyping(account, chatId);
                } catch (Throwable ignore) {
                }
            }
            return new TLRPC.TL_boolTrue();
        }
        if ("updateStatus".equals(request.getClass().getSimpleName())) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_contacts_getContacts) {
            TLRPC.TL_contacts_contacts res = new TLRPC.TL_contacts_contacts();
            res.saved_count = 0;
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            try {
                for (PrivateUser u : client.searchUsers("_")) {
                    if (u.getId() == selfId) continue;
                    TLRPC.TL_contact contact = new TLRPC.TL_contact();
                    contact.user_id = u.getId();
                    contact.mutual = true;
                    res.contacts.add(contact);
                    addUser(res.users, u, selfId);
                }
            } catch (Throwable ignore) {
            }
            return res;
        }
        if (request instanceof TLRPC.TL_users_getFullUser) {
            TLRPC.TL_users_getFullUser req = (TLRPC.TL_users_getFullUser) request;
            long uid = inputUserId(req.id, selfId);
            PrivateUser user;
            if (uid == selfId || uid == 0) {
                user = client.me();
                applySelfUser(account, user);
            } else {
                user = client.getUser(uid);
            }
            TLRPC.TL_users_userFull res = new TLRPC.TL_users_userFull();
            TLRPC.TL_userFull full = new TLRPC.TL_userFull();
            full.id = user.getId();
            full.about = user.getBio() == null ? "" : user.getBio();
            full.flags |= 2; // about
            full.settings = new TLRPC.TL_peerSettings();
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            full.common_chats_count = 0;
            if (uid == selfId || uid == 0) {
                try {
                    for (PrivateChat c : client.listChats()) {
                        if ("dm".equals(c.getKind()) && c.getPeer() != null && c.getPeer().getId() == user.getId()) {
                            int tp = (int) c.getTtlPeriod();
                            if (tp > 0) {
                                full.ttl_period = tp;
                                full.flags |= 16384;
                            }
                            rememberChat(c);
                            break;
                        }
                    }
                } catch (Throwable ignore) {
                }
            }
            if (user.getBirthday() != null && !user.getBirthday().isEmpty()) {
                String[] bp = user.getBirthday().split("-");
                try {
                    TL_account.TL_birthday b = new TL_account.TL_birthday();
                    if (bp.length == 3) {
                        b.year = Integer.parseInt(bp[0]);
                        b.month = Integer.parseInt(bp[1]);
                        b.day = Integer.parseInt(bp[2]);
                        if (b.year > 0) b.flags |= 1;
                    } else if (bp.length == 2) {
                        b.month = Integer.parseInt(bp[0]);
                        b.day = Integer.parseInt(bp[1]);
                    }
                    if (b.month > 0 && b.day > 0) {
                        full.birthday = b;
                        full.flags2 |= 32;
                    }
                } catch (Throwable ignore) {
                }
            }
            full.profile_photo = user.getAvatarMediaId() != null && user.getAvatarMediaId() > 0
                    ? photoTl(user.getAvatarMediaId(), 640, 640, 0)
                    : new TLRPC.TL_photoEmpty();
            full.flags |= 4; // profile_photo
            res.full_user = full;
            addUser(res.users, user, selfId);
            return res;
        }
        if (request instanceof TL_account.updateProfile) {
            TL_account.updateProfile req = (TL_account.updateProfile) request;
            String displayName = null;
            String bio = null;
            if ((req.flags & 1) != 0 || (req.flags & 2) != 0) {
                String first = (req.flags & 1) != 0 && req.first_name != null ? req.first_name.trim() : "";
                String last = (req.flags & 2) != 0 && req.last_name != null ? req.last_name.trim() : "";
                displayName = (first + " " + last).trim();
            }
            if ((req.flags & 4) != 0) {
                bio = req.about == null ? "" : req.about;
            }
            PrivateUser updated = client.updateMe(displayName, bio);
            applySelfUser(account, updated);
            return user(updated, selfId);
        }
        if (request instanceof TL_account.updateBirthday) {
            TL_account.updateBirthday req = (TL_account.updateBirthday) request;
            String value = "";
            if ((req.flags & 1) != 0 && req.birthday != null) {
                TL_account.TL_birthday b = req.birthday;
                value = (b.year > 0 ? String.format(Locale.US, "%04d-", b.year) : "")
                        + String.format(Locale.US, "%02d-%02d", b.month, b.day);
            }
            PrivateUser updated = client.updateMe(null, null, null, null, null, null, value);
            applySelfUser(account, updated);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.checkUsername) {
            TL_account.checkUsername req = (TL_account.checkUsername) request;
            String name = req.username == null ? "" : req.username.trim().replace("@", "");
            if (name.length() < 4 || name.length() > 32 || !name.matches("[A-Za-z0-9_]+") || name.startsWith("_") || name.endsWith("_") || Character.isDigit(name.charAt(0))) {
                return new TLRPC.TL_boolFalse();
            }
            String current = UserConfig.getInstance(account).getCurrentUser() == null ? "" : UserConfig.getInstance(account).getCurrentUser().username;
            if (current != null && name.equalsIgnoreCase(current)) return new TLRPC.TL_boolTrue();
            for (PrivateUser u : client.searchUsers(name)) {
                if (u.getUsername() != null && u.getUsername().equalsIgnoreCase(name)) {
                    return new TLRPC.TL_boolFalse();
                }
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.updateUsername) {
            TL_account.updateUsername req = (TL_account.updateUsername) request;
            String name = req.username == null ? "" : req.username.trim().replace("@", "");
            for (PrivateUser u : client.searchUsers(name)) {
                if (u.getUsername() != null && u.getUsername().equalsIgnoreCase(name) && u.getId() != selfId) {
                    throw new PrivateApiException(400, "USERNAME_INVALID");
                }
            }
            PrivateUser updated = client.updateMe(null, null, null, name, null, null, null);
            applySelfUser(account, updated);
            return user(updated, selfId);
        }
        if (request instanceof TL_account.getPrivacy) {
            TL_account.getPrivacy req = (TL_account.getPrivacy) request;
            TL_account.privacyRules res = new TL_account.privacyRules();
            String key = req.key == null ? "TL_inputPrivacyKeyStatusTimestamp" : req.key.getClass().getSimpleName();
            List<PrivatePrivacyRule> rules = client.getPrivacyRules().get(key);
            if (rules == null || rules.isEmpty()) {
                PrivatePrivacyRule allow = new PrivatePrivacyRule();
                allow.setType("allow_all");
                rules = new ArrayList<>();
                rules.add(allow);
            }
            for (PrivatePrivacyRule rule : rules) {
                TLRPC.PrivacyRule out = privacyRuleOutput(rule);
                if (out != null) res.rules.add(out);
            }
            return res;
        }
        if (request instanceof TL_account.setPrivacy) {
            TL_account.setPrivacy req = (TL_account.setPrivacy) request;
            String key = req.key == null ? "TL_inputPrivacyKeyStatusTimestamp" : req.key.getClass().getSimpleName();
            List<PrivatePrivacyRule> out = new ArrayList<>();
            for (TLRPC.InputPrivacyRule rule : req.rules) {
                PrivatePrivacyRule mapped = privacyRulePrivate(rule, selfId);
                if (mapped != null) out.add(mapped);
            }
            List<PrivatePrivacyRule> saved = client.setPrivacyRules(key, out);
            TL_account.privacyRules res = new TL_account.privacyRules();
            for (PrivatePrivacyRule rule : saved) {
                TLRPC.PrivacyRule tlr = privacyRuleOutput(rule);
                if (tlr != null) res.rules.add(tlr);
            }
            return res;
        }
        if (request instanceof TL_account.getAccountTTL) {
            TLRPC.TL_accountDaysTTL ttl = new TLRPC.TL_accountDaysTTL();
            ttl.days = 180;
            return ttl;
        }
        if (request instanceof TL_account.setAccountTTL) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.getGlobalPrivacySettings) {
            return new TLRPC.TL_globalPrivacySettings();
        }
        if (request instanceof TL_account.setGlobalPrivacySettings) {
            return ((TL_account.setGlobalPrivacySettings) request).settings;
        }
        if (request instanceof TL_account.getAuthorizations) {
            TL_account.authorizations res = new TL_account.authorizations();
            res.authorization_ttl_days = 180;
            TLRPC.TL_authorization a = new TLRPC.TL_authorization();
            a.flags = 1;
            a.current = true;
            a.official_app = true;
            a.flags |= 2;
            a.hash = 1L;
            a.device_model = Build.MANUFACTURER == null ? Build.MODEL : (Build.MANUFACTURER + " " + Build.MODEL);
            a.platform = "Android";
            a.system_version = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE;
            a.api_id = 4;
            a.app_name = "Mygram";
            String ver = "13.4.6";
            try {
                ver = ApplicationLoader.applicationContext.getPackageManager()
                        .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0).versionName;
            } catch (Throwable ignore) {
            }
            a.app_version = ver == null ? "13.4.6" : ver;
            int nowSec = (int) (System.currentTimeMillis() / 1000);
            PrivateUser selfUser = PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext);
            long created = selfUser != null && selfUser.getCreatedAt() > 0 ? selfUser.getCreatedAt() / 1000 : nowSec;
            a.date_created = (int) created;
            a.date_active = nowSec;
            a.ip = "局域网";
            a.country = "CN";
            a.region = "";
            res.authorizations.add(a);
            return res;
        }
        if (request instanceof TL_account.resetAuthorization) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TL_account.getWebAuthorizations) {
            return new TL_account.webAuthorizations();
        }
        if (request instanceof TLRPC.TL_messages_setHistoryTTL) {
            TLRPC.TL_messages_setHistoryTTL req = (TLRPC.TL_messages_setHistoryTTL) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat updatedChat = client.setChatTtl(chatId, Math.max(0, req.period));
            rememberChat(updatedChat);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            TL_update.TL_updatePeerHistoryTTL upd = new TL_update.TL_updatePeerHistoryTTL();
            upd.flags = 1;
            upd.peer = peer(updatedChat);
            upd.ttl_period = Math.max(0, req.period);
            res.updates.add(upd);
            res.date = (int) (System.currentTimeMillis() / 1000);
            addChat(res.chats, updatedChat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_contacts_search) {
            TLRPC.TL_contacts_search req = (TLRPC.TL_contacts_search) request;
            return search(client, req.q, req.limit, selfId);
        }
        if (request instanceof TLRPC.TL_contacts_resolveUsername) {
            TLRPC.TL_contacts_resolveUsername req = (TLRPC.TL_contacts_resolveUsername) request;
            String username = req.username == null ? "" : req.username.trim().replace("@", "");
            TLRPC.TL_contacts_resolvedPeer res = new TLRPC.TL_contacts_resolvedPeer();
            if ("gif".equalsIgnoreCase(username)) {
                res.peer = peerUserTl(GIF_BOT_ID);
                res.users.add(gifBotUser(selfId));
                return res;
            }
            List<PrivateUser> users = client.searchUsers(username);
            for (PrivateUser u : users) {
                if (u.getUsername() != null && u.getUsername().equalsIgnoreCase(username)) {
                    res.peer = peerUserTl(u.getId());
                    addUser(res.users, u, selfId);
                    return res;
                }
            }
            for (PrivateChat chat : client.listChats()) {
                rememberChat(chat);
                if (chat.getUsername() != null && chat.getUsername().equalsIgnoreCase(username)) {
                    res.peer = peer(chat);
                    addChat(res.chats, chat, selfId);
                    return res;
                }
            }
            try {
                for (PrivateChat chat : client.searchChannels(username)) {
                    if (chat.getUsername() != null && chat.getUsername().equalsIgnoreCase(username)) {
                        rememberChat(chat);
                        res.peer = peer(chat);
                        addChat(res.chats, chat, selfId);
                        return res;
                    }
                }
            } catch (Throwable ignore) {}
            throw new PrivateApiException(404, MygramStrings.pick("未找到该用户", "User not found"));
        }
        if (request instanceof TLRPC.TL_channels_getFullChannel) {
            TLRPC.TL_channels_getFullChannel req = (TLRPC.TL_channels_getFullChannel) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            return chatFull(account, detail, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getFullChat) {
            TLRPC.TL_messages_getFullChat req = (TLRPC.TL_messages_getFullChat) request;
            PrivateChatDetail detail = client.getChatDetail(req.chat_id);
            rememberChat(detail.getChat());
            return chatFull(account, detail, selfId);
        }
        if (request instanceof TLRPC.TL_channels_getParticipants) {
            TLRPC.TL_channels_getParticipants req = (TLRPC.TL_channels_getParticipants) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            return channelParticipants(detail, req, selfId);
        }
        if (request instanceof TLRPC.TL_messages_hideChatJoinRequest) {
            TLRPC.TL_messages_hideChatJoinRequest req = (TLRPC.TL_messages_hideChatJoinRequest) request;
            long chatId = resolveChatId(client, req.peer);
            long uid = req.user_id == null ? 0 : req.user_id.user_id;
            if (uid == 0) throw new PrivateApiException(400, MygramStrings.pick("成员参数无效", "Invalid member"));
            PrivateJoinDecision decision = client.decideJoinRequest(chatId, uid, req.approved);
            if (decision.getChat() != null) {
                rememberChat(decision.getChat());
                return chatUpdates(decision.getChat(), selfId);
            }
            return emptyUpdates();
        }
        if (request instanceof TLRPC.TL_channels_getChannelRecommendations) {
            TLRPC.TL_channels_getChannelRecommendations req = (TLRPC.TL_channels_getChannelRecommendations) request;
            TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
            java.util.HashSet<Long> joined = new java.util.HashSet<>();
            for (PrivateChat c : client.listChats()) joined.add(c.getId());
            long contextChannel = req.channel == null ? 0 : req.channel.channel_id;
            // The server's public channel directory is the real recommendation pool. Exclude
            // channels already in the user's dialog list and the channel that opened the screen.
            for (PrivateChat c : client.searchChannels("")) {
                if (c == null || !"channel".equals(c.getKind())) continue;
                if (joined.contains(c.getId()) || c.getId() == contextChannel) continue;
                if (c.getUsername() == null || c.getUsername().isEmpty()) continue;
                rememberChat(c);
                addChat(res.chats, c, selfId);
                if (res.chats.size() >= 20) break;
            }
            res.count = res.chats.size();
            return res;
        }
        if (request instanceof TLRPC.TL_channels_getChannels) {
            TLRPC.TL_channels_getChannels req = (TLRPC.TL_channels_getChannels) request;
            TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
            if (req.id != null) {
                for (TLRPC.InputChannel ic : req.id) {
                    if (ic == null || ic.channel_id == 0) continue;
                    try {
                        PrivateChatDetail detail = client.getChatDetail(ic.channel_id);
                        rememberChat(detail.getChat());
                        addChat(res.chats, detail.getChat(), selfId);
                    } catch (Throwable ignore) {}
                }
            }
            return res;
        }
        if (request instanceof TLRPC.TL_channels_getAdminedPublicChannels) {
            TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
            for (PrivateChat c : client.listChats()) {
                rememberChat(c);
                if (!"channel".equals(c.getKind())) continue;
                if (c.getUsername() == null || c.getUsername().isEmpty()) continue;
                if (!"owner".equals(c.getMyRole()) && !"admin".equals(c.getMyRole())) continue;
                addChat(res.chats, c, selfId);
            }
            return res;
        }
        if (request instanceof TLRPC.TL_channels_editTitle) {
            TLRPC.TL_channels_editTitle req = (TLRPC.TL_channels_editTitle) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChat updated = client.updateChat(chatId, req.title, null, null);
            rememberChat(updated);
            return chatUpdates(updated, selfId);
        }
        if (request instanceof TLRPC.TL_messages_editChatTitle) {
            TLRPC.TL_messages_editChatTitle req = (TLRPC.TL_messages_editChatTitle) request;
            PrivateChat updated = client.updateChat(req.chat_id, req.title, null, null);
            rememberChat(updated);
            return chatUpdates(updated, selfId);
        }
        if (request instanceof TLRPC.TL_messages_editChatAbout) {
            TLRPC.TL_messages_editChatAbout req = (TLRPC.TL_messages_editChatAbout) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat updated = client.updateChat(chatId, null, req.about, null);
            rememberChat(updated);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_updateUsername) {
            TLRPC.TL_channels_updateUsername req = (TLRPC.TL_channels_updateUsername) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChat updated = client.updateChat(chatId, null, null, req.username == null ? "" : req.username);
            rememberChat(updated);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_checkUsername) {
            TLRPC.TL_channels_checkUsername req = (TLRPC.TL_channels_checkUsername) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            String wanted = req.username == null ? "" : req.username.trim().replace("@", "").toLowerCase();
            if (wanted.isEmpty()) return new TLRPC.TL_boolFalse();
            try {
                for (PrivateChat c : client.searchChannels(wanted)) {
                    if (c.getUsername() != null && c.getUsername().equalsIgnoreCase(wanted) && c.getId() != chatId) {
                        return new TLRPC.TL_boolFalse();
                    }
                }
            } catch (Throwable ignore) {}
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_leaveChannel) {
            TLRPC.TL_channels_leaveChannel req = (TLRPC.TL_channels_leaveChannel) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            client.removeMember(chatId, selfId);
            CHAT_CACHE.remove(chatId);
            return emptyUpdates();
        }
        if (request instanceof TLRPC.TL_channels_deleteChannel) {
            TLRPC.TL_channels_deleteChannel req = (TLRPC.TL_channels_deleteChannel) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            client.deleteChat(chatId);
            CHAT_CACHE.remove(chatId);
            return emptyUpdates();
        }
        if (request instanceof TLRPC.TL_messages_deleteChat) {
            TLRPC.TL_messages_deleteChat req = (TLRPC.TL_messages_deleteChat) request;
            client.deleteChat(req.chat_id);
            CHAT_CACHE.remove(req.chat_id);
            return emptyUpdates();
        }
        if (request instanceof TLRPC.TL_channels_editAdmin) {
            TLRPC.TL_channels_editAdmin req = (TLRPC.TL_channels_editAdmin) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            long uid = inputUserId(req.user_id, selfId);
            boolean admin = hasAnyAdminRight(req.admin_rights);
            client.setAdmin(chatId, uid, admin, adminRightsJson(req.admin_rights), req.rank);
            try {
                PrivateChatDetail detail = client.getChatDetail(chatId);
                rememberChat(detail.getChat());
                return chatUpdates(detail.getChat(), selfId);
            } catch (Throwable ignore) {
                return emptyUpdates();
            }
        }
        if (request instanceof TLRPC.TL_channels_editCreator) {
            TLRPC.TL_channels_editCreator req = (TLRPC.TL_channels_editCreator) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            long uid = inputUserId(req.user_id, selfId);
            client.transferOwner(chatId, uid);
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            return chatUpdates(detail.getChat(), selfId);
        }
        if (request instanceof TLRPC.TL_channels_editBanned) {
            TLRPC.TL_channels_editBanned req = (TLRPC.TL_channels_editBanned) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            long uid = inputPeerUserId(req.participant, selfId);
            if (uid == 0) throw new PrivateApiException(400, MygramStrings.pick("成员参数无效", "Invalid member"));
            JsonObject rights = bannedRightsJson(req.banned_rights);
            long until = req.banned_rights == null ? 0 : req.banned_rights.until_date;
            client.setBanned(chatId, uid, rights, until);
            if (uid == selfId) {
                CHAT_CACHE.remove(chatId);
            }
            try {
                PrivateChatDetail detail = client.getChatDetail(chatId);
                rememberChat(detail.getChat());
                return chatUpdates(detail.getChat(), selfId);
            } catch (Throwable ignore) {
                return emptyUpdates();
            }
        }
        if (request instanceof TLRPC.TL_messages_deleteChatUser) {
            TLRPC.TL_messages_deleteChatUser req = (TLRPC.TL_messages_deleteChatUser) request;
            long uid = inputUserId(req.user_id, selfId);
            client.removeMember(req.chat_id, uid);
            if (uid == selfId) CHAT_CACHE.remove(req.chat_id);
            return emptyUpdates();
        }
        if (request instanceof TLRPC.TL_channels_toggleSignatures) {
            TLRPC.TL_channels_toggleSignatures req = (TLRPC.TL_channels_toggleSignatures) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "signatures", req.signatures_enabled, selfId);
        }
        if (request instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory req = (TLRPC.TL_channels_readHistory) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            client.markRead(chatId, req.max_id > 0 ? (long) req.max_id : null);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_createChat) {
            TLRPC.TL_messages_createChat req = (TLRPC.TL_messages_createChat) request;
            ArrayList<Long> ids = new ArrayList<>();
            for (TLRPC.InputUser u : req.users) {
                long uid = inputUserId(u, selfId);
                if (uid > 0 && uid != selfId && !ids.contains(uid)) ids.add(uid);
            }
            PrivateChat chat = client.createGroup(req.title, ids);
            rememberChat(chat);
            return invitedUsers(chat, selfId, client);
        }
        if (request instanceof TLRPC.TL_channels_createChannel) {
            TLRPC.TL_channels_createChannel req = (TLRPC.TL_channels_createChannel) request;
            PrivateChat chat;
            if (req.megagroup || req.forum) {
                chat = client.createGroup(req.title, new ArrayList<>(), req.forum);
            } else {
                chat = client.createChannel(req.title, "", req.about == null ? "" : req.about);
            }
            rememberChat(chat);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            addChat(res.chats, chat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_channels_inviteToChannel) {
            TLRPC.TL_channels_inviteToChannel req = (TLRPC.TL_channels_inviteToChannel) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            ArrayList<Long> ids = new ArrayList<>();
            for (TLRPC.InputUser u : req.users) {
                long uid = inputUserId(u, selfId);
                if (uid > 0 && uid != selfId && !ids.contains(uid)) ids.add(uid);
            }
            if (chatId == 0 || ids.isEmpty()) throw new PrivateApiException(400, MygramStrings.pick("成员参数无效", "Invalid member parameters"));
            client.addMembers(chatId, ids);
            PrivateChat chat = chat(client, chatId);
            return invitedUsers(chat, selfId, client);
        }
        if (request instanceof TLRPC.TL_messages_addChatUser) {
            TLRPC.TL_messages_addChatUser req = (TLRPC.TL_messages_addChatUser) request;
            long uid = inputUserId(req.user_id, selfId);
            if (req.chat_id == 0 || uid == 0) throw new PrivateApiException(400, MygramStrings.pick("成员参数无效", "Invalid member parameters"));
            ArrayList<Long> ids = new ArrayList<>();
            ids.add(uid);
            client.addMembers(req.chat_id, ids);
            PrivateChat chat = chat(client, req.chat_id);
            return invitedUsers(chat, selfId, client);
        }
        if (request instanceof TLRPC.TL_channels_joinChannel) {
            TLRPC.TL_channels_joinChannel req = (TLRPC.TL_channels_joinChannel) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChat cached = CHAT_CACHE.get(chatId);
            String username = cached == null ? null : cached.getUsername();
            if (username == null || username.isEmpty()) {
                throw new PrivateApiException(400, MygramStrings.pick("频道缺少用户名", "Channel has no username"));
            }
            PrivateJoinResult joinResult = client.joinChannel(username);
            if (joinResult.getPending()) {
                throw new PrivateApiException(400, "INVITE_REQUEST_SENT");
            }
            PrivateChat joined = joinResult.getChat();
            rememberChat(joined);
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            addChat(updates.chats, joined, selfId);
            addUser(updates.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            updates.date = (int) (System.currentTimeMillis() / 1000);
            TLRPC.TL_chatInviteJoinResultOk result = new TLRPC.TL_chatInviteJoinResultOk();
            result.updates = updates;
            return result;
        }
        return null;
    }

    private static TLRPC.TL_messages_invitedUsers invitedUsers(PrivateChat chat, long selfId, PrivateApiClient client) {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        addChat(updates.chats, chat, selfId);
        addUser(updates.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        if (chat != null && chat.getPeer() != null) addUser(updates.users, chat.getPeer(), selfId);
        updates.date = (int) (System.currentTimeMillis() / 1000);
        TLRPC.TL_messages_invitedUsers res = new TLRPC.TL_messages_invitedUsers();
        res.updates = updates;
        return res;
    }

    private static TLRPC.TL_contacts_found search(PrivateApiClient client, String q, int limit, long selfId) throws Exception {
        String query = q == null ? "" : q.trim();
        TLRPC.TL_contacts_found res = new TLRPC.TL_contacts_found();
        if (query.isEmpty()) return res;
        int max = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 30));
        for (PrivateUser u : client.searchUsers(query)) {
            if (res.users.size() >= max) break;
            addUser(res.users, u, selfId);
            res.results.add(peerUserTl(u.getId()));
        }
        String lower = query.toLowerCase();
        HashSet<Long> seenChats = new HashSet<>();
        for (PrivateChat chat : client.listChats()) {
            rememberChat(chat);
            if ("dm".equals(chat.getKind())) continue;
            String title = chat.getTitle() == null ? "" : chat.getTitle().toLowerCase();
            String username = chat.getUsername() == null ? "" : chat.getUsername().toLowerCase();
            if (!title.contains(lower) && !username.contains(lower)) continue;
            if (res.chats.size() + res.users.size() >= max) break;
            seenChats.add(chat.getId());
            addChat(res.chats, chat, selfId);
            res.results.add(peer(chat));
        }
        try {
            for (PrivateChat chat : client.searchChannels(query)) {
                if (seenChats.contains(chat.getId())) continue;
                if (res.chats.size() + res.users.size() >= max) break;
                rememberChat(chat);
                seenChats.add(chat.getId());
                addChat(res.chats, chat, selfId);
                res.results.add(peer(chat));
            }
        } catch (Throwable ignore) {}
        return res;
    }


    // ---- Extended Nekogram/Telegram surface: fills gaps that block chats, groups and channels ----

    private static TLObject extendedRequest(int account, PrivateApiClient client, TLObject request, long selfId) throws Exception {
        // ---- Invite links: export / manage / preview / join ----
        if (request instanceof TLRPC.TL_messages_getExportedChatInvites) {
            TLRPC.TL_messages_getExportedChatInvites req = (TLRPC.TL_messages_getExportedChatInvites) request;
            long chatId = resolveChatId(client, req.peer);
            long adminId = inputUserId(req.admin_id, selfId);
            if (adminId == 0) adminId = selfId;
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            TLRPC.TL_messages_exportedChatInvites result = new TLRPC.TL_messages_exportedChatInvites();
            java.util.ArrayList<PrivateInvite> matching = new java.util.ArrayList<>();
            if (detail.getInvites() != null) {
                for (PrivateInvite inv : detail.getInvites()) {
                    if (inv == null) continue;
                    if (inv.getAdminId() != adminId) continue;
                    if (Boolean.TRUE.equals(inv.getRevoked()) != req.revoked) continue;
                    matching.add(inv);
                }
            }
            // Keep the admin's permanent link first (the UI uses it for the
            // "permanent link for this admin" row), then newest links first.
            java.util.Collections.sort(matching, (a, b) -> {
                boolean ap = a.getPermanent() && !a.getRevoked();
                boolean bp = b.getPermanent() && !b.getRevoked();
                if (ap != bp) return ap ? -1 : 1;
                int byDate = Long.compare(b.getDate(), a.getDate());
                if (byDate != 0) return byDate;
                String al = a.getLink() == null ? "" : a.getLink();
                String bl = b.getLink() == null ? "" : b.getLink();
                return al.compareTo(bl);
            });
            result.count = matching.size();
            // The private server returns the complete list in the detail
            // payload, so return it in one response rather than paginating.
            for (PrivateInvite inv : matching) {
                result.invites.add(inviteTl(inv));
            }
            inviteUsers(result.users, detail, selfId);
            return result;
        }
        if (request instanceof TLRPC.TL_messages_getExportedChatInvite) {
            TLRPC.TL_messages_getExportedChatInvite req = (TLRPC.TL_messages_getExportedChatInvite) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            PrivateInvite found = null;
            if (detail.getInvites() != null) {
                for (PrivateInvite inv : detail.getInvites()) {
                    if (inv != null && req.link != null && req.link.equals(inv.getLink())) { found = inv; break; }
                }
            }
            if (found == null) throw new PrivateApiException(404, "invite link not found");
            TLRPC.TL_messages_exportedChatInvite result = new TLRPC.TL_messages_exportedChatInvite();
            result.invite = inviteTl(found);
            inviteUsers(result.users, detail, selfId);
            return result;
        }
        if (request instanceof TLRPC.TL_messages_getAdminsWithInvites) {
            TLRPC.TL_messages_getAdminsWithInvites req = (TLRPC.TL_messages_getAdminsWithInvites) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChatDetail detail = client.getChatDetail(chatId);
            rememberChat(detail.getChat());
            TLRPC.TL_messages_chatAdminsWithInvites result = new TLRPC.TL_messages_chatAdminsWithInvites();
            java.util.LinkedHashMap<Long, int[]> counts = new java.util.LinkedHashMap<>();
            if (detail.getInvites() != null) {
                for (PrivateInvite inv : detail.getInvites()) {
                    if (inv == null || inv.getAdminId() <= 0) continue;
                    int[] pair = counts.computeIfAbsent(inv.getAdminId(), key -> new int[2]);
                    if (inv.getRevoked()) pair[1]++;
                    else if (!inv.getExpired()) pair[0]++;
                }
            }
            for (Map.Entry<Long, int[]> e : counts.entrySet()) {
                TLRPC.TL_chatAdminWithInvites entry = new TLRPC.TL_chatAdminWithInvites();
                entry.admin_id = e.getKey();
                entry.invites_count = e.getValue()[0];
                entry.revoked_invites_count = e.getValue()[1];
                result.admins.add(entry);
            }
            inviteUsers(result.users, detail, selfId);
            return result;
        }
        if (request instanceof TLRPC.TL_messages_exportChatInvite) {
            TLRPC.TL_messages_exportChatInvite req = (TLRPC.TL_messages_exportChatInvite) request;
            long chatId = resolveChatId(client, req.peer);
            Long expireDate = (req.flags & 1) != 0 ? (long) req.expire_date * 1000L : null;
            Long usageLimit = (req.flags & 2) != 0 ? (long) req.usage_limit : null;
            Boolean requestNeeded = (req.flags & 8) != 0 ? req.request_needed : null;
            String title = (req.flags & 16) != 0 ? (req.title == null ? "" : req.title) : null;
            PrivateInviteExport exported = client.createChatInvite(chatId, expireDate, usageLimit, requestNeeded, title, req.legacy_revoke_permanent);
            if (exported == null || exported.getInvite() == null) throw new PrivateApiException(500, "invite create returned no link");
            return inviteTl(exported.getInvite());
        }
        if (request instanceof TLRPC.TL_messages_editExportedChatInvite) {
            TLRPC.TL_messages_editExportedChatInvite req = (TLRPC.TL_messages_editExportedChatInvite) request;
            long chatId = resolveChatId(client, req.peer);
            Boolean revoked = (req.flags & 4) != 0 ? req.revoked : null;
            Long expireDate = (req.flags & 1) != 0 ? (long) req.expire_date * 1000L : null;
            Long usageLimit = (req.flags & 2) != 0 ? (long) req.usage_limit : null;
            Boolean requestNeeded = (req.flags & 8) != 0 ? req.request_needed : null;
            String title = (req.flags & 16) != 0 ? req.title : null;
            PrivateInviteExport exported = client.editChatInvite(chatId, req.link, revoked, expireDate, usageLimit, requestNeeded, title);
            if (exported == null || exported.getInvite() == null) throw new PrivateApiException(500, "invite edit returned no link");
            PrivateChatDetail detail = client.getChatDetail(chatId);
            if (exported.getNewInvite() != null) {
                TLRPC.TL_messages_exportedChatInviteReplaced result = new TLRPC.TL_messages_exportedChatInviteReplaced();
                result.invite = inviteTl(exported.getInvite());
                result.new_invite = inviteTl(exported.getNewInvite());
                inviteUsers(result.users, detail, selfId);
                return result;
            }
            TLRPC.TL_messages_exportedChatInvite result = new TLRPC.TL_messages_exportedChatInvite();
            result.invite = inviteTl(exported.getInvite());
            inviteUsers(result.users, detail, selfId);
            return result;
        }
        if (request instanceof TLRPC.TL_messages_deleteExportedChatInvite) {
            TLRPC.TL_messages_deleteExportedChatInvite req = (TLRPC.TL_messages_deleteExportedChatInvite) request;
            long chatId = resolveChatId(client, req.peer);
            client.deleteChatInvite(chatId, req.link);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_deleteRevokedExportedChatInvites) {
            TLRPC.TL_messages_deleteRevokedExportedChatInvites req = (TLRPC.TL_messages_deleteRevokedExportedChatInvites) request;
            long chatId = resolveChatId(client, req.peer);
            long adminId = inputUserId(req.admin_id, selfId);
            client.deleteRevokedChatInvites(chatId, adminId > 0 ? adminId : null);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_getChatInviteImporters) {
            return chatInviteImporters(client, (TLRPC.TL_messages_getChatInviteImporters) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_checkChatInvite) {
            return checkChatInvite(client, (TLRPC.TL_messages_checkChatInvite) request, selfId);
        }
        if (request instanceof TLRPC.TL_messages_importChatInvite) {
            TLRPC.TL_messages_importChatInvite req = (TLRPC.TL_messages_importChatInvite) request;
            PrivateInviteImport joined = client.importChatInvite(req.hash);
            if (joined.getPending()) throw new PrivateApiException(400, "INVITE_REQUEST_SENT");
            PrivateChat importedChat = joined.getChat();
            if (importedChat == null) {
                // Older servers may omit the chat on the already-member path.
                PrivateInvitePreview preview = client.checkChatInvite(req.hash);
                importedChat = preview.getChat();
            }
            if (importedChat == null) throw new PrivateApiException(404, "INVITE_HASH_EXPIRED");
            rememberChat(importedChat);
            TLRPC.TL_chatInviteJoinResultOk result = new TLRPC.TL_chatInviteJoinResultOk();
            result.updates = chatUpdates(importedChat, selfId);
            return result;
        }
        if (request instanceof TLRPC.TL_messages_sendReaction) {
            TLRPC.TL_messages_sendReaction req = (TLRPC.TL_messages_sendReaction) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat chat = chat(client, chatId);
            PrivateMessage pm = client.getMessage(req.msg_id);
            if (pm.getChatId() != chatId) throw new PrivateApiException(400, "MESSAGE_NOT_IN_CHAT");
            String emoji = "";
            if (req.reaction != null) {
                for (TLRPC.Reaction reaction : req.reaction) {
                    if (reaction instanceof TLRPC.TL_reactionEmoji && ((TLRPC.TL_reactionEmoji) reaction).emoticon != null) {
                        String value = ((TLRPC.TL_reactionEmoji) reaction).emoticon.trim();
                        if (!value.isEmpty()) { emoji = value; break; }
                    }
                }
            }
            PrivateMessage updated = client.setMessageReaction(pm.getId(), emoji);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions update = new org.telegram.tgnet.tl.TL_update.TL_updateMessageReactions();
            update.peer = peer(chat);
            update.msg_id = (int) updated.getId();
            update.reactions = reactionsTl(updated.getReactions(), selfId);
            update.updateUnreadState = false;
            res.updates.add(update);
            addChat(res.chats, chat, selfId);
            addUser(res.users, updated.getSender(), selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            res.seq = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_updatePinnedMessage) {
            TLRPC.TL_messages_updatePinnedMessage req = (TLRPC.TL_messages_updatePinnedMessage) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat chat = chat(client, chatId);
            PrivateMessage pm = client.getMessage(req.id);
            if (pm.getChatId() != chatId) throw new PrivateApiException(400, "MESSAGE_NOT_IN_CHAT");
            boolean pinned = !req.unpin;
            PrivateMessage updated = client.setMessagePinned(pm.getId(), pinned);
            TLRPC.TL_updateShort res = new TLRPC.TL_updateShort();
            if (!"dm".equals(chat.getKind())) {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedChannelMessages();
                update.pinned = pinned;
                update.channel_id = chatId;
                update.messages.add((int) updated.getId());
                res.update = update;
            } else {
                org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages update = new org.telegram.tgnet.tl.TL_update.TL_updatePinnedMessages();
                update.pinned = pinned;
                update.peer = peer(chat);
                update.messages.add((int) updated.getId());
                res.update = update;
            }
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }

        // Channel/group open calls premium.getBoostsStatus; returning an error here produced the global
        // "未知错误: Mygram 暂不支持此功能" bulletin every time a group or channel was opened.
        if (request instanceof org.telegram.tgnet.tl.TL_stories.TL_premium_getBoostsStatus) {
            org.telegram.tgnet.tl.TL_stories.TL_premium_boostsStatus res = new org.telegram.tgnet.tl.TL_stories.TL_premium_boostsStatus();
            res.level = 0;
            res.current_level_boosts = 0;
            res.boosts = 0;
            res.next_level_boosts = 0;
            res.boost_url = "";
            return res;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_stories.TL_premium_getMyBoosts) {
            org.telegram.tgnet.tl.TL_stories.TL_premium_myBoosts res = new org.telegram.tgnet.tl.TL_stories.TL_premium_myBoosts();
            return res;
        }
        if (request instanceof TLRPC.TL_channels_getMessages) {
            TLRPC.TL_channels_getMessages req = (TLRPC.TL_channels_getMessages) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            PrivateChat chat = chat(client, chatId);
            TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null || id <= 0) continue;
                    try {
                        PrivateMessage pm = client.getMessage(id.longValue());
                        if (pm == null) continue;
                        res.messages.add(message(pm, chat, selfId));
                        addUser(res.users, pm.getSender(), selfId);
                    } catch (Throwable ignored) {}
                }
            }
            res.count = res.messages.size();
            addChat(res.chats, chat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getChats) {
            TLRPC.TL_messages_getChats req = (TLRPC.TL_messages_getChats) request;
            TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
            if (req.id != null && !req.id.isEmpty()) {
                for (Long id : req.id) {
                    if (id == null || id <= 0) continue;
                    try {
                        PrivateChat chat = chat(client, id);
                        addChat(res.chats, chat, selfId);
                    } catch (Throwable ignored) {}
                }
            }
            res.count = res.chats.size();
            return res;
        }
        if (request instanceof TLRPC.TL_users_getUsers) {
            TLRPC.TL_users_getUsers req = (TLRPC.TL_users_getUsers) request;
            org.telegram.tgnet.Vector<TLRPC.User> res = new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize);
            if (req.id != null) {
                for (TLRPC.InputUser u : req.id) {
                    long uid = inputUserId(u, selfId);
                    if (uid <= 0) continue;
                    if (uid == GIF_BOT_ID) {
                        res.objects.add(gifBotUser(selfId));
                        continue;
                    }
                    try {
                        PrivateUser user = uid == selfId
                                ? PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext)
                                : client.getUser(uid);
                        if (user != null) addUser(res.objects, user, selfId);
                    } catch (Throwable ignored) {}
                }
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getPeerDialogs) {
            TLRPC.TL_messages_getPeerDialogs req = (TLRPC.TL_messages_getPeerDialogs) request;
            List<Long> ids = new ArrayList<>();
            if (req.peers != null) {
                for (TLRPC.InputDialogPeer dp : req.peers) {
                    if (dp instanceof TLRPC.TL_inputDialogPeer && ((TLRPC.TL_inputDialogPeer) dp).peer != null) {
                        try {
                            long cid = resolveChatId(client, ((TLRPC.TL_inputDialogPeer) dp).peer);
                            if (cid > 0 && !ids.contains(cid)) ids.add(cid);
                        } catch (Throwable ignored) {}
                    }
                }
            }
            return buildPeerDialogs(account, client, ids, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getPinnedDialogs) {
            return buildPeerDialogs(account, client, new ArrayList<>(), selfId);
        }
        if (request instanceof TLRPC.TL_channels_getParticipant) {
            TLRPC.TL_channels_getParticipant req = (TLRPC.TL_channels_getParticipant) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            long uid = req.participant == null ? 0 : req.participant.user_id;
            PrivateChatDetail detail = client.getChatDetail(chatId);
            PrivateChatMember found = null;
            if (detail != null && detail.getMembers() != null) {
                for (PrivateChatMember m : detail.getMembers()) {
                    if (m.getUser() != null && m.getUser().getId() == uid) { found = m; break; }
                }
            }
            if (found == null) throw new PrivateApiException(404, "USER_NOT_PARTICIPANT");
            TLRPC.TL_channels_channelParticipant res = new TLRPC.TL_channels_channelParticipant();
            res.participant = channelParticipantTl(detail.getChat(), found, selfId);
            addUser(res.users, found.getUser(), selfId);
            addChat(res.chats, detail.getChat(), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getCommonChats) {
            TLRPC.TL_messages_getCommonChats req = (TLRPC.TL_messages_getCommonChats) request;
            long targetUid = req.user_id == null ? 0 : req.user_id.user_id;
            TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
            if (targetUid > 0) {
                int limit = req.limit <= 0 ? 50 : Math.min(req.limit, 100);
                int count = 0;
                for (PrivateChat c : client.listChats()) {
                    rememberChat(c);
                    if ("dm".equals(c.getKind())) continue;
                    if (req.max_id > 0 && c.getId() >= req.max_id) continue;
                    if (count >= limit) break;
                    try {
                        PrivateChatDetail d = client.getChatDetail(c.getId());
                        boolean member = false;
                        if (d != null && d.getMembers() != null) {
                            for (PrivateChatMember m : d.getMembers()) {
                                if (m.getUser() != null && m.getUser().getId() == targetUid) { member = true; break; }
                            }
                        }
                        if (!member) continue;
                        addChat(res.chats, c, selfId);
                        count++;
                    } catch (Throwable ignored) {}
                }
                res.count = count;
            }
            return res;
        }
        if (request instanceof TLRPC.TL_photos_getUserPhotos) {
            TLRPC.TL_photos_photos res = new TLRPC.TL_photos_photos();
            res.count = 0;
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getWebPage) {
            TLRPC.TL_messages_webPage res = new TLRPC.TL_messages_webPage();
            TLRPC.TL_webPageEmpty empty = new TLRPC.TL_webPageEmpty();
            empty.id = 0;
            res.webpage = empty;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getOnlines) {
            TLRPC.TL_messages_getOnlines req = (TLRPC.TL_messages_getOnlines) request;
            TLRPC.TL_chatOnlines res = new TLRPC.TL_chatOnlines();
            long chatId = req.peer == null ? 0 : resolveChatId(client, req.peer);
            if (chatId > 0) {
                res.onlines = client.getChatOnlines(chatId);
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getMessageReadParticipants) {
            TLRPC.TL_messages_getMessageReadParticipants req = (TLRPC.TL_messages_getMessageReadParticipants) request;
            org.telegram.tgnet.Vector<TLRPC.TL_readParticipantDate> result =
                    new org.telegram.tgnet.Vector<>(TLRPC.TL_readParticipantDate::TLdeserialize);
            long chatId = req.peer == null ? 0 : resolveChatId(client, req.peer);
            if (chatId > 0) {
                PrivateReadState readState = client.getMessageReadState(chatId, req.msg_id);
                if (readState.getReaders() != null) {
                    for (PrivateReadParticipant participant : readState.getReaders()) {
                        if (participant == null) continue;
                        TLRPC.TL_readParticipantDate row = new TLRPC.TL_readParticipantDate();
                        row.user_id = participant.getUserId();
                        row.date = (int) Math.max(0, participant.getDate());
                        result.objects.add(row);
                    }
                }
            }
            return result;
        }
        if (request instanceof TLRPC.TL_messages_getMessagesViews) {
            TLRPC.TL_messages_getMessagesViews req = (TLRPC.TL_messages_getMessagesViews) request;
            TLRPC.TL_messages_messageViews res = new TLRPC.TL_messages_messageViews();
            long chatId = req.peer == null ? 0 : resolveChatId(client, req.peer);
            List<Long> ids = new ArrayList<>();
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id != null) ids.add(id.longValue());
                }
            }
            Map<Long, PrivateMessageViews> byId = new LinkedHashMap<>();
            if (chatId > 0 && !ids.isEmpty()) {
                for (PrivateMessageViews item : client.getMessageViews(chatId, ids)) {
                    if (item != null) byId.put(item.getMessageId(), item);
                }
            }
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    PrivateMessageViews actual = byId.get(id.longValue());
                    TLRPC.TL_messageViews v = new TLRPC.TL_messageViews();
                    v.views = actual == null ? 0 : (int) Math.max(0, actual.getViews());
                    v.forwards = actual == null ? 0 : (int) Math.max(0, actual.getForwards());
                    v.flags = 0;
                    res.views.add(v);
                }
            }
            if (chatId > 0) {
                try {
                    PrivateChat c = chat(client, chatId);
                    addChat(res.chats, c, selfId);
                    addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
                } catch (Throwable ignored) {}
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_readMessageContents) {
            TLRPC.TL_messages_readMessageContents req = (TLRPC.TL_messages_readMessageContents) request;
            int max = 0;
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    try {
                        PrivateMessage pm = client.getMessage(id.longValue());
                        client.markRead(pm.getChatId(), id.longValue());
                    } catch (Throwable ignored) {}
                    max = Math.max(max, id);
                }
            }
            TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
            res.pts = max;
            res.pts_count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_channels_readMessageContents) {
            TLRPC.TL_channels_readMessageContents req = (TLRPC.TL_channels_readMessageContents) request;
            int max = 0;
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    max = Math.max(max, id);
                }
            }
            if (req.channel != null && max > 0) {
                try {
                    long cid = req.channel.channel_id;
                    if (cid > 0) client.markRead(cid, (long) max);
                } catch (Throwable ignored) {}
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_getAdminLog) {
            TLRPC.TL_channels_getAdminLog req = (TLRPC.TL_channels_getAdminLog) request;
            TLRPC.TL_channels_adminLogResults res = new TLRPC.TL_channels_adminLogResults();
            if (req.channel != null) {
                try {
                    long chatId = req.channel.channel_id;
                    PrivateChat c = chat(client, chatId);
                    addChat(res.chats, c, selfId);
                    StringBuilder actions = new StringBuilder();
                    TLRPC.TL_channelAdminLogEventsFilter filter = req.events_filter;
                    if (filter != null) {
                        if (filter.info) appendCsv(actions, "title,about,username,participantJoin,participantLeave,editMessage,deleteMessage,pinMessage");
                        if (filter.settings) appendCsv(actions, "slowMode,noForwards,signatures,forum");
                        if (actions.length() == 0) actions.append("__none__");
                    }
                    StringBuilder actors = new StringBuilder();
                    if (req.admins != null) {
                        for (TLRPC.InputUser u : req.admins) {
                            long actorId = inputUserId(u, selfId);
                            if (actorId != 0) appendCsv(actors, String.valueOf(actorId));
                        }
                    }
                    PrivateAdminLogPage page = client.getChatAdminLog(chatId, req.limit > 0 ? req.limit : 50,
                            req.max_id, req.min_id, req.q == null ? "" : req.q, actions.toString(), actors.toString());
                    for (PrivateAdminLogEvent e : page.getEvents()) {
                        TLRPC.ChannelAdminLogEventAction action = adminLogAction(e, client, c, selfId);
                        if (action == null) continue;
                        TLRPC.TL_channelAdminLogEvent event = new TLRPC.TL_channelAdminLogEvent();
                        event.id = e.getId();
                        event.date = (int) Math.max(0, e.getCreatedAt() / 1000L);
                        event.user_id = e.getActorId();
                        event.action = action;
                        res.events.add(event);
                        try {
                            addUser(res.users, client.getUser(e.getActorId()), selfId);
                        } catch (Throwable ignored) {}
                        if ("participantJoin".equals(e.getAction()) || "participantLeave".equals(e.getAction())) {
                            try {
                                addUser(res.users, client.getUser(adminLogInt(e.getPayload(), "userId")), selfId);
                            } catch (Throwable ignored) {}
                        } else if (action instanceof TLRPC.TL_channelAdminLogEventActionDeleteMessage) {
                            addAdminLogMessageUser(res.users, client, ((TLRPC.TL_channelAdminLogEventActionDeleteMessage) action).message, selfId);
                        } else if (action instanceof TLRPC.TL_channelAdminLogEventActionEditMessage) {
                            TLRPC.TL_channelAdminLogEventActionEditMessage edit = (TLRPC.TL_channelAdminLogEventActionEditMessage) action;
                            addAdminLogMessageUser(res.users, client, edit.prev_message, selfId);
                            addAdminLogMessageUser(res.users, client, edit.new_message, selfId);
                        } else if (action instanceof TLRPC.TL_channelAdminLogEventActionUpdatePinned) {
                            addAdminLogMessageUser(res.users, client, ((TLRPC.TL_channelAdminLogEventActionUpdatePinned) action).message, selfId);
                        }
                    }
                } catch (Throwable t) {
                    FileLog.e("MygramRouter getAdminLog: " + t);
                }
            }
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            return res;
        }
        if (request instanceof TLRPC.TL_channels_getSendAs) {
            TLRPC.TL_channels_getSendAs req = (TLRPC.TL_channels_getSendAs) request;
            TLRPC.TL_channels_sendAsPeers res = new TLRPC.TL_channels_sendAsPeers();
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            if (req.peer != null) {
                try {
                    long cid = resolveChatId(client, req.peer);
                    if (cid > 0) addChat(res.chats, chat(client, cid), selfId);
                } catch (Throwable ignored) {}
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_searchGlobal) {
            return searchGlobal(client, (TLRPC.TL_messages_searchGlobal) request, selfId);
        }
        if (request instanceof TLRPC.TL_channels_deleteMessages) {
            TLRPC.TL_channels_deleteMessages req = (TLRPC.TL_channels_deleteMessages) request;
            int max = 0;
            if (req.id != null) {
                for (Integer id : req.id) {
                    if (id == null) continue;
                    // Channel deletions are always for everyone. Surface permission/server errors.
                    client.deleteMessage(id.longValue());
                    max = Math.max(max, id);
                }
            }
            TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
            res.pts = max;
            res.pts_count = 0;
            return res;
        }
        // Sticker sets are persisted by Mygram; saved GIFs, reactions and recent stickers use
        // the separate stores below. Unsupported collections return valid empty objects.
        if (request instanceof TLRPC.TL_messages_getStickerSet) {
            TLRPC.TL_messages_getStickerSet req = (TLRPC.TL_messages_getStickerSet) request;
            return stickerSetResponse(client, req.stickerset);
        }
        if (request instanceof TLRPC.TL_messages_getAllStickers
                || request instanceof TLRPC.TL_messages_getMaskStickers) {
            TLRPC.TL_messages_allStickers res = new TLRPC.TL_messages_allStickers();
            long hash = 17;
            for (PrivateStickerSet source : client.listStickerSets("")) {
                if (!source.getInstalled()) continue;
                res.sets.add(stickerSetTl(source));
                hash = hash * 31 + source.getId();
            }
            res.hash2 = hash;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiStickers) {
            TLRPC.TL_messages_allStickers res = new TLRPC.TL_messages_allStickers();
            res.hash2 = 1;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getFeaturedStickers
                || request instanceof TLRPC.TL_messages_getFeaturedEmojiStickers) {
            TLRPC.TL_messages_featuredStickers res = new TLRPC.TL_messages_featuredStickers();
            res.hash = 1;
            res.count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getArchivedStickers) {
            TLRPC.TL_messages_archivedStickers res = new TLRPC.TL_messages_archivedStickers();
            res.count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getRecentStickers) {
            TLRPC.TL_messages_recentStickers res = new TLRPC.TL_messages_recentStickers();
            int now = (int) (System.currentTimeMillis() / 1000);
            for (PrivateMedia media : client.getSavedMedia("recent")) {
                res.stickers.add(documentTl(media, "file"));
                res.dates.add(now);
            }
            res.hash = res.stickers.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getFavedStickers) {
            TLRPC.TL_messages_favedStickers res = new TLRPC.TL_messages_favedStickers();
            for (PrivateMedia media : client.getSavedMedia("fav")) res.stickers.add(documentTl(media, "file"));
            res.hash = res.stickers.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getSavedGifs) {
            TLRPC.TL_messages_savedGifs res = new TLRPC.TL_messages_savedGifs();
            for (PrivateMedia media : client.getSavedMedia("gif")) res.gifs.add(documentTl(media, "gif"));
            res.hash = res.gifs.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getStickers) {
            TLRPC.TL_messages_getStickers req = (TLRPC.TL_messages_getStickers) request;
            TLRPC.TL_messages_stickers res = new TLRPC.TL_messages_stickers();
            try {
                for (PrivateStickerSet summary : client.listStickerSets("")) {
                    if (!summary.getInstalled()) continue;
                    PrivateStickerSet detail = client.getStickerSet(summary.getId());
                    for (int i = 0; i < detail.getItems().size(); i++) {
                        PrivateStickerItem item = detail.getItems().get(i);
                        if (req.emoticon != null && !req.emoticon.isEmpty() && !req.emoticon.equals(item.getEmoticon())) continue;
                        res.stickers.add(stickerDocumentTl(item.getMedia(), detail, item.getEmoticon(), i));
                    }
                }
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "GET_STICKERS_FAILED" : e.getMessage()); }
            res.hash = res.stickers.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getAttachedStickers) {
            return new org.telegram.tgnet.Vector<TLRPC.StickerSetCovered>(TLRPC.StickerSetCovered::TLdeserialize);
        }
        if (request instanceof TLRPC.TL_messages_getAvailableReactions) {
            return new TLRPC.TL_messages_availableReactionsNotModified();
        }
        if (request instanceof TLRPC.TL_messages_getTopReactions
                || request instanceof TLRPC.TL_messages_getRecentReactions
                || request instanceof TLRPC.TL_messages_getDefaultTagReactions) {
            TLRPC.TL_messages_reactions res = new TLRPC.TL_messages_reactions();
            res.hash = 1;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getSavedReactionTags) {
            return new TLRPC.TL_messages_savedReactionsTagsNotModified();
        }
        if (request instanceof TLRPC.TL_messages_getAvailableEffects) {
            return new TLRPC.TL_messages_availableEffectsNotModified();
        }
        if (request instanceof TLRPC.TL_messages_getEmojiGameInfo) {
            return new TLRPC.TL_emojiGameUnavailable();
        }
        if (request instanceof TLRPC.TL_messages_getEmojiKeywords) {
            TLRPC.TL_messages_getEmojiKeywords req = (TLRPC.TL_messages_getEmojiKeywords) request;
            TLRPC.TL_emojiKeywordsDifference res = new TLRPC.TL_emojiKeywordsDifference();
            res.lang_code = req.lang_code == null ? "en" : req.lang_code;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getEmojiKeywordsDifference) {
            TLRPC.TL_messages_getEmojiKeywordsDifference req = (TLRPC.TL_messages_getEmojiKeywordsDifference) request;
            TLRPC.TL_emojiKeywordsDifference res = new TLRPC.TL_emojiKeywordsDifference();
            res.lang_code = req.lang_code == null ? "en" : req.lang_code;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getDialogFilters) {
            TLRPC.TL_messages_dialogFilters res = new TLRPC.TL_messages_dialogFilters();
            res.tags_enabled = false;
            for (PrivateDialogFilter f : client.listDialogFilters()) {
                res.filters.add(dialogFilterTl(f, selfId));
            }
            return res;
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFilter) {
            TLRPC.TL_messages_updateDialogFilter req = (TLRPC.TL_messages_updateDialogFilter) request;
            if ((req.flags & 1) == 0 || req.filter == null) {
                client.deleteDialogFilter(req.id);
            } else {
                PrivateDialogFilter out = dialogFilterPrivate(req.filter, req.id, selfId);
                client.saveDialogFilter(out);
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            TLRPC.TL_messages_updateDialogFiltersOrder req = (TLRPC.TL_messages_updateDialogFiltersOrder) request;
            List<Integer> order = new ArrayList<>();
            for (Integer id : req.order) {
                if (id != null) order.add(id);
            }
            client.reorderDialogFilters(order);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_getSuggestedDialogFilters) {
            return new org.telegram.tgnet.Vector<TLRPC.TL_dialogFilterSuggested>(TLRPC.TL_dialogFilterSuggested::TLdeserialize);
        }
        if (request instanceof TLRPC.TL_messages_getDialogUnreadMarks) {
            return new org.telegram.tgnet.Vector<TLRPC.DialogPeer>(TLRPC.DialogPeer::TLdeserialize);
        }
        if (request instanceof TLRPC.TL_messages_getSponsoredMessages) {
            return new TLRPC.TL_messages_sponsoredMessagesEmpty();
        }
        if (request instanceof TLRPC.TL_messages_getSavedDialogs) {
            return new TLRPC.TL_messages_savedDialogs();
        }
        if (request instanceof TLRPC.TL_messages_getQuickReplies) {
            return new TLRPC.TL_messages_quickReplies();
        }
        if (request instanceof TLRPC.TL_messages_getMyStickers) {
            TLRPC.TL_messages_myStickers res = new TLRPC.TL_messages_myStickers();
            res.count = 0;
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getAttachMenuBots) {
            return new TLRPC.TL_attachMenuBotsNotModified();
        }
        if (request instanceof TLRPC.TL_messages_getRecentLocations) {
            TLRPC.TL_messages_getRecentLocations req = (TLRPC.TL_messages_getRecentLocations) request;
            return emptyMessagesForPeer(client, req.peer, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getUnreadMentions
                || request instanceof TLRPC.TL_messages_getUnreadReactions
                || request instanceof TLRPC.TL_messages_getUnreadPollVotes) {
            TLRPC.InputPeer peer = null;
            if (request instanceof TLRPC.TL_messages_getUnreadMentions) peer = ((TLRPC.TL_messages_getUnreadMentions) request).peer;
            else if (request instanceof TLRPC.TL_messages_getUnreadPollVotes) peer = ((TLRPC.TL_messages_getUnreadPollVotes) request).peer;
            else if (request instanceof TLRPC.TL_messages_getUnreadReactions) peer = ((TLRPC.TL_messages_getUnreadReactions) request).peer;
            return emptyMessagesForPeer(client, peer, selfId);
        }
        if (request instanceof TLRPC.TL_messages_getScheduledMessages
                || request instanceof TLRPC.TL_messages_getScheduledHistory) {
            TLRPC.InputPeer requestedPeer;
            java.util.HashSet<Long> wanted = null;
            if (request instanceof TLRPC.TL_messages_getScheduledMessages) {
                TLRPC.TL_messages_getScheduledMessages req = (TLRPC.TL_messages_getScheduledMessages) request;
                requestedPeer = req.peer;
                wanted = new java.util.HashSet<>();
                if (req.id != null) for (Integer id : req.id) if (id != null) wanted.add(id.longValue());
            } else {
                requestedPeer = ((TLRPC.TL_messages_getScheduledHistory) request).peer;
            }
            long chatId = resolveChatId(client, requestedPeer);
            PrivateChat scheduledChat = chat(client, chatId);
            TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
            for (PrivateMessage scheduled : client.getScheduledMessages(chatId)) {
                if (scheduled == null || (wanted != null && !wanted.contains(scheduled.getId()))) continue;
                TLRPC.Message tl = message(scheduled, scheduledChat, selfId);
                res.messages.add(tl);
                addUser(res.users, scheduled.getSender(), selfId);
            }
            addChat(res.chats, scheduledChat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.count = res.messages.size();
            return res;
        }
        if (request instanceof TLRPC.TL_messages_sendScheduledMessages) {
            TLRPC.TL_messages_sendScheduledMessages req = (TLRPC.TL_messages_sendScheduledMessages) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat scheduledChat = chat(client, chatId);
            ArrayList<Long> ids = new ArrayList<>();
            if (req.id != null) for (Integer id : req.id) if (id != null) ids.add(id.longValue());
            List<PrivateMessage> sentMessages = client.sendScheduledMessages(chatId, ids);
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            TL_update.TL_updateDeleteScheduledMessages deleted = new TL_update.TL_updateDeleteScheduledMessages();
            deleted.peer = peer(scheduledChat);
            if (req.id != null) deleted.messages.addAll(req.id);
            if (sentMessages != null) {
                for (PrivateMessage sent : sentMessages) {
                    TLRPC.Message tl = message(sent, scheduledChat, selfId);
                    res.updates.add(newMessageUpdate(scheduledChat, tl));
                    deleted.sent_messages.add((int) sent.getId());
                    addUser(res.users, sent.getSender(), selfId);
                }
            }
            if (!deleted.sent_messages.isEmpty()) deleted.flags |= 1;
            res.updates.add(deleted);
            addChat(res.chats, scheduledChat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_deleteScheduledMessages) {
            TLRPC.TL_messages_deleteScheduledMessages req = (TLRPC.TL_messages_deleteScheduledMessages) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateChat scheduledChat = chat(client, chatId);
            if (req.id != null) for (Integer id : req.id) {
                if (id != null) client.deleteMessage(id.longValue());
            }
            TLRPC.TL_updates res = new TLRPC.TL_updates();
            TL_update.TL_updateDeleteScheduledMessages deleted = new TL_update.TL_updateDeleteScheduledMessages();
            deleted.peer = peer(scheduledChat);
            if (req.id != null) deleted.messages.addAll(req.id);
            res.updates.add(deleted);
            addChat(res.chats, scheduledChat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            res.date = (int) (System.currentTimeMillis() / 1000);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_getSavedHistory) {
            return new TLRPC.TL_messages_messages();
        }
        if (request instanceof TLRPC.TL_messages_getReplies) {
            return getForumReplies(client, (TLRPC.TL_messages_getReplies) request, selfId);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopics) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopics req = (org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopics) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateForumTopicsResult result = client.getForumTopics(chatId, req.q, req.closed, req.icon_emoji_id, req.limit > 0 ? req.limit : 50, req.offset_topic);
            return forumTopicsResult(result, client, chatId, selfId);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopicsByID) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopicsByID req = (org.telegram.tgnet.tl.TL_forum.TL_messages_getForumTopicsByID) request;
            long chatId = resolveChatId(client, req.peer);
            List<Long> ids = new ArrayList<>();
            if (req.topics != null) for (Integer id : req.topics) if (id != null && id > 0) ids.add(id.longValue());
            PrivateForumTopicsResult result = client.getForumTopicsById(chatId, ids);
            return forumTopicsResult(result, client, chatId, selfId);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_createForumTopic) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_createForumTopic req = (org.telegram.tgnet.tl.TL_forum.TL_messages_createForumTopic) request;
            long chatId = resolveChatId(client, req.peer);
            String clientMsgId = req.random_id == 0 ? null : Long.toUnsignedString(req.random_id);
            if (clientMsgId != null) rememberSend(clientMsgId);
            PrivateForumTopicResult result = client.createForumTopic(chatId, req.title == null ? "" : req.title, req.icon_color, req.icon_emoji_id, clientMsgId);
            PrivateChat chat = chat(client, chatId);
            return forumTopicUpdates(result, chat, selfId, req.random_id);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_editForumTopic) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_editForumTopic req = (org.telegram.tgnet.tl.TL_forum.TL_messages_editForumTopic) request;
            long chatId = resolveChatId(client, req.peer);
            String title = (req.flags & 1) != 0 ? req.title : null;
            Long iconEmoji = (req.flags & 2) != 0 ? Long.valueOf(req.icon_emoji_id) : null;
            Boolean closed = (req.flags & 4) != 0 ? Boolean.valueOf(req.closed) : null;
            Boolean hidden = (req.flags & 8) != 0 ? Boolean.valueOf(req.hidden) : null;
            PrivateForumTopicResult result = client.editForumTopic(chatId, req.topic_id, title, null, iconEmoji, closed, hidden);
            PrivateChat chat = chat(client, chatId);
            return forumTopicUpdates(result, chat, selfId, 0L);
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_deleteTopicHistory) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_deleteTopicHistory req = (org.telegram.tgnet.tl.TL_forum.TL_messages_deleteTopicHistory) request;
            long chatId = resolveChatId(client, req.peer);
            PrivateForumDeleteResult result = client.deleteForumTopic(chatId, req.top_msg_id);
            TLRPC.TL_messages_affectedHistory res = new TLRPC.TL_messages_affectedHistory();
            res.pts = 0;
            res.pts_count = 0;
            res.offset = result.getOffset();
            return res;
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_updatePinnedForumTopic) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_updatePinnedForumTopic req = (org.telegram.tgnet.tl.TL_forum.TL_messages_updatePinnedForumTopic) request;
            long chatId = resolveChatId(client, req.peer);
            client.pinForumTopic(chatId, req.topic_id, req.pinned);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof org.telegram.tgnet.tl.TL_forum.TL_messages_reorderPinnedForumTopics) {
            org.telegram.tgnet.tl.TL_forum.TL_messages_reorderPinnedForumTopics req = (org.telegram.tgnet.tl.TL_forum.TL_messages_reorderPinnedForumTopics) request;
            long chatId = resolveChatId(client, req.peer);
            List<Long> order = new ArrayList<>();
            if (req.order != null) for (Integer id : req.order) if (id != null) order.add(id.longValue());
            client.reorderForumTopics(chatId, order, req.force);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_getPollResults) {
            return new TLRPC.TL_updates();
        }
        if (request instanceof TLRPC.TL_messages_getMessageReactionsList) {
            TLRPC.TL_messages_getMessageReactionsList req = (TLRPC.TL_messages_getMessageReactionsList) request;
            TLRPC.TL_messages_messageReactionsList res = new TLRPC.TL_messages_messageReactionsList();
            try {
                long chatId = resolveChatId(client, req.peer);
                PrivateChat chat = chat(client, chatId);
                PrivateMessage pm = client.getMessage(req.id);
                if (pm.getChatId() != chatId) throw new PrivateApiException(400, "MESSAGE_NOT_IN_CHAT");
                int total = 0;
                for (PrivateMessageReactionUser item : client.getMessageReactionUsers(pm.getId())) {
                    if (item == null || item.getUser() == null) continue;
                    PrivateUser user = item.getUser();
                    TLRPC.TL_messagePeerReaction peerReaction = new TLRPC.TL_messagePeerReaction();
                    peerReaction.peer_id = new TLRPC.TL_peerUser();
                    peerReaction.peer_id.user_id = user.getId();
                    peerReaction.date = (int) (item.getDate() / 1000);
                    TLRPC.TL_reactionEmoji emoji = new TLRPC.TL_reactionEmoji();
                    emoji.emoticon = item.getReaction() == null ? "" : item.getReaction();
                    peerReaction.reaction = emoji;
                    res.reactions.add(peerReaction);
                    addUser(res.users, user, selfId);
                    total++;
                }
                res.count = total;
                addChat(res.chats, chat, selfId);
            } catch (Throwable ignored) {}
            return res;
        }
        if (request instanceof TLRPC.TL_messages_hidePeerSettingsBar
                || request instanceof TLRPC.TL_messages_reportSpam
                || request instanceof TLRPC.TL_messages_reportNotSpam
                || request instanceof TLRPC.TL_messages_report) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_saveGif) {
            TLRPC.TL_messages_saveGif req = (TLRPC.TL_messages_saveGif) request;
            if (req.id == null || req.id.id <= 0) throw new PrivateApiException(400, "INVALID_DOCUMENT");
            try {
                if (req.unsave) client.unsaveSavedMedia("gif", req.id.id);
                else client.saveSavedMedia("gif", req.id.id);
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "SAVE_GIF_FAILED" : e.getMessage()); }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_saveRecentSticker) {
            TLRPC.TL_messages_saveRecentSticker req = (TLRPC.TL_messages_saveRecentSticker) request;
            if (req.id == null || req.id.id <= 0) throw new PrivateApiException(400, "INVALID_DOCUMENT");
            try {
                if (req.unsave) client.unsaveSavedMedia("recent", req.id.id);
                else client.saveSavedMedia("recent", req.id.id);
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "SAVE_STICKER_FAILED" : e.getMessage()); }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_faveSticker) {
            TLRPC.TL_messages_faveSticker req = (TLRPC.TL_messages_faveSticker) request;
            if (req.id == null || req.id.id <= 0) throw new PrivateApiException(400, "INVALID_DOCUMENT");
            try {
                if (req.unfave) client.unsaveSavedMedia("fav", req.id.id);
                else client.saveSavedMedia("fav", req.id.id);
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "FAVE_STICKER_FAILED" : e.getMessage()); }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_clearRecentStickers) {
            try { client.clearSavedMedia("recent"); }
            catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "CLEAR_STICKERS_FAILED" : e.getMessage()); }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_readFeaturedStickers) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_stickers_createStickerSet) {
            TLRPC.TL_stickers_createStickerSet req = (TLRPC.TL_stickers_createStickerSet) request;
            java.util.ArrayList<Long> mediaIds = new java.util.ArrayList<>();
            java.util.ArrayList<String> emoticons = new java.util.ArrayList<>();
            for (TLRPC.TL_inputStickerSetItem item : req.stickers) {
                mediaIds.add(item.document == null ? 0 : item.document.id);
                emoticons.add(item.emoji == null ? "🙂" : item.emoji);
            }
            try {
                PrivateStickerSet created = client.createStickerSet(req.title == null ? "" : req.title, mediaIds, emoticons, req.short_name == null ? "" : req.short_name);
                return stickerSetMessageTl(created);
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "CREATE_STICKER_SET_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_addStickerToSet) {
            TLRPC.TL_stickers_addStickerToSet req = (TLRPC.TL_stickers_addStickerToSet) request;
            long setId = resolveStickerSetId(client, req.stickerset);
            if (setId <= 0 || req.sticker == null || req.sticker.document == null) throw new PrivateApiException(400, "INVALID_STICKER_SET");
            try {
                return stickerSetMessageTl(client.addStickerItem(setId, req.sticker.document.id, req.sticker.emoji == null ? "🙂" : req.sticker.emoji));
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "ADD_STICKER_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_removeStickerFromSet) {
            TLRPC.TL_stickers_removeStickerFromSet req = (TLRPC.TL_stickers_removeStickerFromSet) request;
            long mediaId = req.sticker == null ? 0 : req.sticker.id;
            try {
                long setId = stickerSetIdForDocument(client, mediaId);
                if (setId <= 0) throw new PrivateApiException(404, "STICKER_NOT_FOUND");
                return stickerSetMessageTl(client.removeStickerItem(setId, mediaId));
            } catch (PrivateApiException e) { throw e; }
            catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "REMOVE_STICKER_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_changeStickerPosition) {
            TLRPC.TL_stickers_changeStickerPosition req = (TLRPC.TL_stickers_changeStickerPosition) request;
            long mediaId = req.sticker == null ? 0 : req.sticker.id;
            try {
                long setId = stickerSetIdForDocument(client, mediaId);
                if (setId <= 0) throw new PrivateApiException(404, "STICKER_NOT_FOUND");
                return stickerSetMessageTl(client.patchStickerItem(setId, mediaId, null, req.position));
            } catch (PrivateApiException e) { throw e; }
            catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "MOVE_STICKER_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_changeSticker) {
            TLRPC.TL_stickers_changeSticker req = (TLRPC.TL_stickers_changeSticker) request;
            long mediaId = req.sticker == null ? 0 : req.sticker.id;
            try {
                long setId = stickerSetIdForDocument(client, mediaId);
                if (setId <= 0) throw new PrivateApiException(404, "STICKER_NOT_FOUND");
                return stickerSetMessageTl(client.patchStickerItem(setId, mediaId, req.emoji == null ? "🙂" : req.emoji, null));
            } catch (PrivateApiException e) { throw e; }
            catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "CHANGE_STICKER_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_renameStickerSet) {
            TLRPC.TL_stickers_renameStickerSet req = (TLRPC.TL_stickers_renameStickerSet) request;
            long setId = resolveStickerSetId(client, req.stickerset);
            if (setId <= 0) throw new PrivateApiException(404, "STICKER_SET_NOT_FOUND");
            try {
                return stickerSetMessageTl(client.renameStickerSet(setId, req.title == null ? "" : req.title, null));
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "RENAME_STICKER_SET_FAILED" : e.getMessage()); }
        }
        if (request instanceof TLRPC.TL_stickers_suggestShortName) {
            TLRPC.TL_stickers_suggestShortName req = (TLRPC.TL_stickers_suggestShortName) request;
            String title = req.title == null ? "" : req.title.toLowerCase();
            StringBuilder name = new StringBuilder();
            for (int i = 0; i < title.length() && name.length() < 32; i++) {
                char c = title.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) name.append(c);
                else if (name.length() > 0 && name.charAt(name.length() - 1) != '_') name.append('_');
            }
            TLRPC.TL_stickers_suggestedShortName res = new TLRPC.TL_stickers_suggestedShortName();
            String base = name.length() == 0 ? "mygram_pack" : "pack_" + name;
            res.short_name = base + "_" + Long.toString(System.currentTimeMillis() % 100000L, 36);
            return res;
        }
        if (request instanceof TLRPC.TL_messages_installStickerSet) {
            TLRPC.TL_messages_installStickerSet req = (TLRPC.TL_messages_installStickerSet) request;
            long setId = resolveStickerSetId(client, req.stickerset);
            if (setId > 0) {
                try { client.installStickerSet(setId); }
                catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "INSTALL_STICKER_SET_FAILED" : e.getMessage()); }
            }
            return new TLRPC.TL_messages_stickerSetInstallResultSuccess();
        }
        if (request instanceof TLRPC.TL_messages_uninstallStickerSet) {
            TLRPC.TL_messages_uninstallStickerSet req = (TLRPC.TL_messages_uninstallStickerSet) request;
            long setId = resolveStickerSetId(client, req.stickerset);
            if (setId > 0) {
                try { client.uninstallStickerSet(setId); }
                catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "UNINSTALL_STICKER_SET_FAILED" : e.getMessage()); }
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_searchStickerSets) {
            TLRPC.TL_messages_searchStickerSets req = (TLRPC.TL_messages_searchStickerSets) request;
            TLRPC.TL_messages_foundStickerSets res = new TLRPC.TL_messages_foundStickerSets();
            try {
                for (PrivateStickerSet summary : client.listStickerSets(req.q == null ? "" : req.q)) {
                    res.sets.add(stickerSetCoveredTl(client.getStickerSet(summary.getId())));
                    res.hash = res.hash * 31 + summary.getId();
                    if (res.sets.size() >= 50) break;
                }
            } catch (Throwable e) { throw new PrivateApiException(0, e.getMessage() == null ? "SEARCH_STICKER_SETS_FAILED" : e.getMessage()); }
            return res;
        }
        if (request instanceof TLRPC.TL_channels_toggleParticipantsHidden
                ) {
            TLRPC.TL_channels_toggleParticipantsHidden req = (TLRPC.TL_channels_toggleParticipantsHidden) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "participantsHidden", req.enabled, selfId);
        }
        if (request instanceof TLRPC.TL_channels_toggleSlowMode) {
            TLRPC.TL_channels_toggleSlowMode req = (TLRPC.TL_channels_toggleSlowMode) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "slowMode", Math.max(0, req.seconds), selfId);
        }
        if (request instanceof TLRPC.TL_channels_toggleJoinToSend) {
            TLRPC.TL_channels_toggleJoinToSend req = (TLRPC.TL_channels_toggleJoinToSend) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "joinToSend", req.enabled, selfId);
        }
        if (request instanceof TLRPC.TL_channels_toggleJoinRequest) {
            TLRPC.TL_channels_toggleJoinRequest req = (TLRPC.TL_channels_toggleJoinRequest) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "joinByRequest", req.enabled, selfId);
        }
        if (request instanceof TLRPC.TL_channels_updateEmojiStatus) {
            TLRPC.TL_channels_updateEmojiStatus req = (TLRPC.TL_channels_updateEmojiStatus) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            long documentId = 0;
            long until = 0;
            if (req.emoji_status instanceof TLRPC.TL_emojiStatus) {
                TLRPC.TL_emojiStatus status = (TLRPC.TL_emojiStatus) req.emoji_status;
                documentId = status.document_id;
                if ((status.flags & 1) != 0 && status.until > 0) until = (long) status.until * 1000L;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("emojiStatusDocumentId", Math.max(0, documentId));
            body.put("emojiStatusUntil", until);
            return updateChatSettings(client, chatId, body, selfId);
        }
        if (request instanceof TLRPC.TL_channels_updateColor) {
            TLRPC.TL_channels_updateColor req = (TLRPC.TL_channels_updateColor) request;
            return updateChatSetting(client, req.channel == null ? 0 : req.channel.channel_id,
                    "color", Math.max(0, req.color & 0xFFFFFF), selfId);
        }
        if (request instanceof TLRPC.TL_channels_toggleUsername) {
            TLRPC.TL_channels_toggleUsername req = (TLRPC.TL_channels_toggleUsername) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            updateChatSetting(client, chatId, "usernameActive", req.active, selfId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_setChatAvailableReactions) {
            TLRPC.TL_messages_setChatAvailableReactions req = (TLRPC.TL_messages_setChatAvailableReactions) request;
            long chatId = resolveChatId(client, req.peer);
            String mode = "all";
            ArrayList<String> reactions = new ArrayList<>();
            if (req.available_reactions instanceof TLRPC.TL_chatReactionsNone) {
                mode = "none";
            } else if (req.available_reactions instanceof TLRPC.TL_chatReactionsSome) {
                mode = "some";
                TLRPC.TL_chatReactionsSome some = (TLRPC.TL_chatReactionsSome) req.available_reactions;
                if (some.reactions != null) {
                    for (TLRPC.Reaction reaction : some.reactions) {
                        if (reaction instanceof TLRPC.TL_reactionEmoji) {
                            String emoticon = ((TLRPC.TL_reactionEmoji) reaction).emoticon;
                            if (emoticon != null && !emoticon.isEmpty() && !reactions.contains(emoticon)) {
                                reactions.add(emoticon);
                            }
                        }
                    }
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionsMode", mode);
            body.put("availableReactions", reactions);
            return updateChatSettings(client, chatId, body, selfId);
        }
        if (request instanceof TLRPC.TL_messages_toggleNoForwards) {
            TLRPC.TL_messages_toggleNoForwards req = (TLRPC.TL_messages_toggleNoForwards) request;
            return updateChatSetting(client, resolveChatId(client, req.peer),
                    "noForwards", req.enabled, selfId);
        }
        if (request instanceof TLRPC.TL_messages_editChatDefaultBannedRights) {
            TLRPC.TL_messages_editChatDefaultBannedRights req = (TLRPC.TL_messages_editChatDefaultBannedRights) request;
            return updateChatSetting(client, resolveChatId(client, req.peer),
                    "defaultBannedRights", bannedRightsJson(req.banned_rights), selfId);
        }
        if (request instanceof TLRPC.TL_messages_setChatWallPaper) {
            TLRPC.TL_messages_setChatWallPaper req = (TLRPC.TL_messages_setChatWallPaper) request;
            long chatId = resolveChatId(client, req.peer);
            return updateChatSetting(client, chatId, "wallpaper",
                    req.revert ? com.google.gson.JsonNull.INSTANCE : wallpaperInput(req.wallpaper), selfId);
        }
        if (request instanceof TLRPC.TL_channels_setDiscussionGroup
                ) {
            TLRPC.TL_channels_setDiscussionGroup req = (TLRPC.TL_channels_setDiscussionGroup) request;
            long chatId = req.broadcast == null ? 0 : req.broadcast.channel_id;
            long linked = req.group == null ? 0 : req.group.channel_id;
            updateChatSetting(client, chatId, "discussionChatId", Math.max(0, linked), selfId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_editLocation) {
            TLRPC.TL_channels_editLocation req = (TLRPC.TL_channels_editLocation) request;
            long chatId = req.channel == null ? 0 : req.channel.channel_id;
            updateChatSetting(client, chatId, "location", req.address == null ? "" : req.address, selfId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_channels_setEmojiStickers) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_contacts_block) {
            TLRPC.TL_contacts_block req = (TLRPC.TL_contacts_block) request;
            long userId = req.id == null ? 0 : req.id.user_id;
            if (userId == 0 || userId == selfId) throw new PrivateApiException(400, MygramStrings.pick("无效的用户", "Invalid user"));
            client.blockUser(userId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_contacts_unblock) {
            TLRPC.TL_contacts_unblock req = (TLRPC.TL_contacts_unblock) request;
            long userId = req.id == null ? 0 : req.id.user_id;
            if (userId == 0) throw new PrivateApiException(400, MygramStrings.pick("无效的用户", "Invalid user"));
            client.unblockUser(userId);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_help_dismissSuggestion
                || request instanceof TLRPC.TL_help_hidePromoData) {
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_setEncryptedTyping) {
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    private static TLRPC.TL_dialog dialogFor(int account, PrivateChat chat, long selfId) {
        PrivateMessage last = chat.getLastMessage();
        TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
        dialog.id = dialogId(chat);
        dialog.peer = peer(chat);
        dialog.top_message = last == null ? 0 : (int) last.getId();
        dialog.read_inbox_max_id = (int) chat.getLastReadId();
        dialog.read_outbox_max_id = (int) chat.getPeerLastReadId();
        dialog.unread_count = chat.getUnreadCount();
        dialog.notify_settings = buildPeerNotifySettings(account, dialog.id, 0);
        dialog.last_message_date = last == null ? (int) (chat.getUpdatedAt() / 1000) : (int) (last.getCreatedAt() / 1000);
        // The Mygram sync stream is global for DMs, groups and channels. A
        // channel PTS copied from the message id would make Telegram filter the
        // channel updates we return from updates.getDifference.
        dialog.pts = 0;
        dialog.ttl_period = (int) chat.getTtlPeriod();
        return dialog;
    }

    private static TLRPC.TL_messages_peerDialogs buildPeerDialogs(int account, PrivateApiClient client, List<Long> ids, long selfId) throws Exception {
        TLRPC.TL_messages_peerDialogs res = new TLRPC.TL_messages_peerDialogs();
        PrivateSyncState sync = client.getSyncState();
        res.state = new TLRPC.TL_updates_state();
        res.state.date = (int) sync.getDate();
        res.state.pts = sync.getPts();
        res.state.qts = 0;
        res.state.seq = 1;
        res.state.unread_count = 0;
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        for (Long cid : ids) {
            if (cid == null || cid <= 0) continue;
            try {
                PrivateChat chat = chat(client, cid);
                TLRPC.TL_dialog dialog = dialogFor(account, chat, selfId);
                res.dialogs.add(dialog);
                PrivateMessage last = chat.getLastMessage();
                if (last != null) {
                    res.messages.add(message(last, chat, selfId));
                    addUser(res.users, last.getSender(), selfId);
                }
                addChat(res.chats, chat, selfId);
                addUser(res.users, chat.getPeer(), selfId);
            } catch (Throwable ignored) {}
        }
        return res;
    }

    private static TLRPC.ChannelParticipant channelParticipantTl(PrivateChat chat, PrivateChatMember m, long selfId) {
        long uid = m.getUser().getId();
        int date = (int) (m.getJoinedAt() / 1000);
        if ("owner".equals(m.getRole())) {
            TLRPC.TL_channelParticipantCreator creator = new TLRPC.TL_channelParticipantCreator();
            creator.peer = peerUserTl(uid);
            creator.admin_rights = fullAdminRights();
            return creator;
        }
        if ("admin".equals(m.getRole())) {
            TLRPC.TL_channelParticipantAdmin admin = new TLRPC.TL_channelParticipantAdmin();
            admin.peer = peerUserTl(uid);
            admin.inviter_id = chat.getOwnerId();
            admin.promoted_by = chat.getOwnerId();
            admin.date = date;
            admin.admin_rights = adminRights();
            admin.can_edit = chat.getOwnerId() == selfId;
            admin.self = uid == selfId;
            admin.flags = (admin.can_edit ? 1 : 0) | (admin.self ? 2 : 0);
            return admin;
        }
        TLRPC.TL_channelParticipant member = new TLRPC.TL_channelParticipant();
        member.peer = peerUserTl(uid);
        member.date = date;
        member.flags = 0;
        return member;
    }

    private static TLRPC.TL_messages_messages emptyMessagesForPeer(PrivateApiClient client, TLRPC.InputPeer peer, long selfId) throws Exception {
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        res.count = 0;
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        if (peer != null) {
            try {
                long cid = resolveChatId(client, peer);
                if (cid > 0) addChat(res.chats, chat(client, cid), selfId);
            } catch (Throwable ignored) {}
        }
        return res;
    }

    private static TLRPC.TL_messages_messages searchGlobal(PrivateApiClient client, TLRPC.TL_messages_searchGlobal req, long selfId) throws Exception {
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        String query = req.q == null ? "" : req.q.trim().toLowerCase(Locale.ROOT);
        boolean hasFilter = req.filter != null && !(req.filter instanceof TLRPC.TL_inputMessagesFilterEmpty);
        if (query.isEmpty() && !hasFilter) return res;
        int limit = Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100));
        ArrayList<PrivateMessage> matches = new ArrayList<>();
        ArrayList<PrivateChat> matchChats = new ArrayList<>();
        for (PrivateChat c : client.listChats()) {
            rememberChat(c);
            if (req.broadcasts_only && !"channel".equals(c.getKind())) continue;
            if (req.users_only && !"dm".equals(c.getKind())) continue;
            if (req.groups_only && !"group".equals(c.getKind())) continue;
            List<PrivateMessage> all;
            try { all = loadAllMessages(client, c.getId()); } catch (Throwable t) { continue; }
            for (PrivateMessage m : all) {
                if (req.offset_id > 0 && m.getId() >= req.offset_id) continue;
                long ts = m.getCreatedAt() / 1000;
                if (req.min_date > 0 && ts < req.min_date) continue;
                if (req.max_date > 0 && ts > req.max_date) continue;
                if (!matchesMediaFilter(req.filter, m)) continue;
                if (!query.isEmpty()) {
                    String text = m.getText() == null ? "" : m.getText().toLowerCase(Locale.ROOT);
                    if (!text.contains(query)) continue;
                }
                matches.add(m);
                matchChats.add(c);
            }
        }
        // Sort newest first using global message ids (monotonic on the server).
        ArrayList<Integer> order = new ArrayList<>();
        for (int i = 0; i < matches.size(); i++) order.add(i);
        order.sort((a, b) -> Long.compare(matches.get(b).getId(), matches.get(a).getId()));
        HashSet<Long> addedChats = new HashSet<>();
        for (int i = 0; i < order.size() && res.messages.size() < limit; i++) {
            int idx = order.get(i);
            PrivateMessage m = matches.get(idx);
            PrivateChat c = matchChats.get(idx);
            res.messages.add(message(m, c, selfId));
            addUser(res.users, m.getSender(), selfId);
            if (addedChats.add(c.getId())) addChat(res.chats, c, selfId);
        }
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        res.count = matches.size();
        return res;
    }

    private static TLRPC.messages_Dialogs getDialogs(int account, PrivateApiClient client, TLRPC.TL_messages_getDialogs req, long selfId) throws Exception {
        List<PrivateChat> all = client.listChats();
        for (PrivateChat c : all) rememberChat(c);
        if (req.offset_id == 0) cleanupStaleDialogs(account, all);
        int start = 0;
        if (req.offset_id > 0) {
            for (int i = 0; i < all.size(); i++) {
                PrivateMessage last = all.get(i).getLastMessage();
                if (last != null && last.getId() == req.offset_id) {
                    start = i + 1;
                    break;
                }
            }
        }
        int limit = Math.max(1, Math.min(req.limit <= 0 ? 100 : req.limit, 100));
        int end = Math.min(all.size(), start + limit);
        boolean hasMore = end < all.size();
        TLRPC.messages_Dialogs res = hasMore ? new TLRPC.TL_messages_dialogsSlice() : new TLRPC.TL_messages_dialogs();
        if (hasMore) res.count = all.size();
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        for (int i = start; i < end; i++) {
            PrivateChat chat = all.get(i);
            PrivateMessage last = chat.getLastMessage();
            TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
            dialog.id = dialogId(chat);
            dialog.peer = peer(chat);
            dialog.top_message = last == null ? 0 : (int) last.getId();
            dialog.read_inbox_max_id = (int) chat.getLastReadId();
            dialog.read_outbox_max_id = (int) chat.getPeerLastReadId();
            dialog.unread_count = chat.getUnreadCount();
            dialog.notify_settings = buildPeerNotifySettings(account, dialog.id, 0);
            dialog.last_message_date = last == null ? (int) (chat.getUpdatedAt() / 1000) : (int) (last.getCreatedAt() / 1000);
            dialog.pts = 0;
            dialog.ttl_period = (int) chat.getTtlPeriod();
            res.dialogs.add(dialog);
            if (last != null) {
                res.messages.add(message(last, chat, selfId));
                addUser(res.users, last.getSender(), selfId);
            }
            addChat(res.chats, chat, selfId);
            addUser(res.users, chat.getPeer(), selfId);
        }
        return res;
    }

    /** Removes local dialogs that no longer exist on the Mygram server (e.g. old peer ids from another account). */
    static void cleanupStaleDialogs(int account, List<PrivateChat> all) {
        try {
            HashSet<Long> valid = new HashSet<>();
            for (PrivateChat c : all) valid.add(dialogId(c));
            MessagesController mc = MessagesController.getInstance(account);
            ArrayList<Long> stale = new ArrayList<>();
            for (int i = 0; i < mc.dialogs_dict.size(); i++) {
                long did = mc.dialogs_dict.keyAt(i);
                if (DialogObject.isFolderDialogId(did) || DialogObject.isEncryptedDialog(did) || did == 777000L) continue;
                if (!valid.contains(did)) stale.add(did);
            }
            if (stale.isEmpty()) return;
            CountDownLatch latch = new CountDownLatch(1);
            AndroidUtilities.runOnUIThread(() -> {
                for (long did : stale) {
                    mc.dialogs_dict.remove(did);
                    mc.dialogMessage.remove(did);
                }
                latch.countDown();
            });
            latch.await(2, TimeUnit.SECONDS);
            for (long did : stale) {
                MessagesStorage.getInstance(account).deleteDialog(did, 0);
                FileLog.d("MygramRouter purged stale dialog " + did);
            }
            AndroidUtilities.runOnUIThread(() -> {
                mc.sortDialogs(null);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
            });
        } catch (Throwable t) {
            FileLog.e("MygramRouter stale dialog cleanup failed: " + t);
        }
    }

    private static long resolveChatId(PrivateApiClient client, TLRPC.InputPeer peer) throws Exception {
        if (peer == null) throw new PrivateApiException(400, MygramStrings.pick("缺少会话", "Missing chat"));
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            PrivateUser selfUser = PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext);
            long selfId = selfUser == null ? 0 : selfUser.getId();
            if (selfId == 0) throw new PrivateApiException(400, MygramStrings.pick("未登录", "Not signed in"));
            for (PrivateChat chat : client.listChats()) {
                rememberChat(chat);
                if ("dm".equals(chat.getKind()) && chat.getPeer() != null && chat.getPeer().getId() == selfId) return chat.getId();
            }
            PrivateChat created = client.createDm(selfId);
            rememberChat(created);
            return created.getId();
        }
        if (peer.chat_id != 0) return peer.chat_id;
        if (peer.channel_id != 0) return peer.channel_id;
        if (peer.user_id != 0) {
            for (PrivateChat chat : client.listChats()) {
                rememberChat(chat);
                if ("dm".equals(chat.getKind()) && chat.getPeer() != null && chat.getPeer().getId() == peer.user_id) return chat.getId();
            }
            PrivateChat created = client.createDm(peer.user_id);
            rememberChat(created);
            return created.getId();
        }
        throw new PrivateApiException(400, MygramStrings.pick("不支持的会话类型", "Unsupported chat type"));
    }

    private static PrivateChat chat(PrivateApiClient client, long chatId) throws Exception {
        for (PrivateChat chat : client.listChats()) {
            rememberChat(chat);
            if (chat.getId() == chatId) return chat;
        }
        throw new PrivateApiException(404, MygramStrings.pick("会话不存在", "Chat not found"));
    }


    // ---- Notification settings: persisted in the exact SharedPreferences shape used by NotificationsController ----

    private static SharedPreferences notificationPrefs(int account) {
        return MessagesController.getNotificationsSettings(account);
    }

    private static long inputNotifyDialogId(TLRPC.InputPeer peer) {
        if (peer == null) return 0;
        if (peer.user_id != 0) return peer.user_id;
        if (peer.chat_id != 0) return -peer.chat_id;
        if (peer.channel_id != 0) return -peer.channel_id;
        return 0;
    }

    private static int inputNotifyType(TLRPC.InputNotifyPeer peer) {
        if (peer instanceof TLRPC.TL_inputNotifyChats) return NotificationsController.TYPE_GROUP;
        if (peer instanceof TLRPC.TL_inputNotifyBroadcasts) return NotificationsController.TYPE_CHANNEL;
        return NotificationsController.TYPE_PRIVATE;
    }

    private static String notifyPreviewKey(int type) {
        if (type == NotificationsController.TYPE_GROUP) return "EnablePreviewGroup";
        if (type == NotificationsController.TYPE_CHANNEL) return "EnablePreviewChannel";
        return "EnablePreviewAll";
    }

    private static String notifyMuteKey(int type) {
        if (type == NotificationsController.TYPE_GROUP) return "EnableGroup2";
        if (type == NotificationsController.TYPE_CHANNEL) return "EnableChannel2";
        return "EnableAll2";
    }

    private static String notifySoundPathKey(int type) {
        if (type == NotificationsController.TYPE_GROUP) return "GroupSoundPath";
        if (type == NotificationsController.TYPE_CHANNEL) return "ChannelSoundPath";
        return "GlobalSoundPath";
    }

    private static String notifySoundTitleKey(int type) {
        if (type == NotificationsController.TYPE_GROUP) return "GroupSound";
        if (type == NotificationsController.TYPE_CHANNEL) return "ChannelSound";
        return "GlobalSound";
    }

    private static String notifySoundDocKey(int type) {
        if (type == NotificationsController.TYPE_GROUP) return "GroupSoundDocId";
        if (type == NotificationsController.TYPE_CHANNEL) return "ChannelSoundDocId";
        return "GlobalSoundDocId";
    }

    private static TLRPC.NotificationSound soundFromPrefs(SharedPreferences prefs, String pathKey, String titleKey, String docKey) {
        long doc = prefs.getLong(docKey, 0L);
        if (doc != 0L) {
            TLRPC.TL_notificationSoundRingtone ringtone = new TLRPC.TL_notificationSoundRingtone();
            ringtone.id = doc;
            return ringtone;
        }
        String path = prefs.getString(pathKey, null);
        if (path == null) return new TLRPC.TL_notificationSoundDefault();
        if ("NoSound".equalsIgnoreCase(path)) return new TLRPC.TL_notificationSoundNone();
        TLRPC.TL_notificationSoundLocal local = new TLRPC.TL_notificationSoundLocal();
        local.title = prefs.getString(titleKey, "Sound");
        local.data = path;
        return local;
    }

    private static void saveSoundPrefs(SharedPreferences.Editor ed, TLRPC.NotificationSound sound, String pathKey, String titleKey, String docKey) {
        if (sound == null || sound instanceof TLRPC.TL_notificationSoundDefault) {
            ed.remove(pathKey).remove(titleKey).remove(docKey);
        } else if (sound instanceof TLRPC.TL_notificationSoundNone) {
            ed.putString(pathKey, "NoSound").remove(titleKey).remove(docKey);
        } else if (sound instanceof TLRPC.TL_notificationSoundLocal) {
            TLRPC.TL_notificationSoundLocal local = (TLRPC.TL_notificationSoundLocal) sound;
            ed.putString(pathKey, local.data).putString(titleKey, local.title).remove(docKey);
        } else if (sound instanceof TLRPC.TL_notificationSoundRingtone) {
            ed.putLong(docKey, ((TLRPC.TL_notificationSoundRingtone) sound).id).remove(pathKey);
        }
    }

    private static void applyDialogMute(SharedPreferences.Editor ed, String notifyKey, String untilKey, int muteUntil) {
        int now = (int) (System.currentTimeMillis() / 1000L);
        if (muteUntil > now) {
            if (muteUntil > now + 60 * 60 * 24 * 365) {
                ed.putInt(notifyKey, 2);
                ed.remove(untilKey);
            } else {
                ed.putInt(notifyKey, 3);
                ed.putInt(untilKey, muteUntil);
            }
        } else {
            ed.putInt(notifyKey, 0);
            ed.remove(untilKey);
        }
    }

    static TLRPC.TL_peerNotifySettings buildPeerNotifySettings(int account, long dialogId, long topicId) {
        TLRPC.TL_peerNotifySettings res = new TLRPC.TL_peerNotifySettings();
        if (dialogId == 0) return res;
        SharedPreferences prefs = notificationPrefs(account);
        String key = NotificationsController.getSharedPrefKey(dialogId, topicId, true);
        res.flags = 1 | 2 | 4 | 32;
        res.show_previews = prefs.getBoolean("content_preview_" + key, true);
        res.silent = prefs.getBoolean("silent_" + key, false);
        int mute = prefs.getInt("notify2_" + key, -1);
        if (mute == 2) {
            res.mute_until = Integer.MAX_VALUE;
        } else if (mute == 3) {
            res.mute_until = prefs.getInt("notifyuntil_" + key, 0);
        } else {
            res.mute_until = 0;
        }
        res.other_sound = soundFromPrefs(prefs, "sound_path_" + key, "sound_" + key, "sound_document_id_" + key);
        return res;
    }

    private static TLRPC.TL_peerNotifySettings notifySettingsForAccount(int account, TLRPC.InputNotifyPeer peer) {
        SharedPreferences prefs = notificationPrefs(account);
        if (peer instanceof TLRPC.TL_inputNotifyPeer) {
            long did = inputNotifyDialogId(((TLRPC.TL_inputNotifyPeer) peer).peer);
            return did == 0 ? new TLRPC.TL_peerNotifySettings() : buildPeerNotifySettings(account, did, 0);
        }
        if (peer instanceof TLRPC.TL_inputNotifyForumTopic) {
            TLRPC.TL_inputNotifyForumTopic topic = (TLRPC.TL_inputNotifyForumTopic) peer;
            long did = inputNotifyDialogId(topic.peer);
            return did == 0 ? new TLRPC.TL_peerNotifySettings() : buildPeerNotifySettings(account, did, topic.top_msg_id);
        }
        if (peer instanceof TLRPC.TL_inputNotifyCommunity) {
            TLRPC.TL_inputNotifyCommunity community = (TLRPC.TL_inputNotifyCommunity) peer;
            long did = community.community == null ? 0 : -community.community.channel_id;
            return did == 0 ? new TLRPC.TL_peerNotifySettings() : buildPeerNotifySettings(account, did, 0);
        }
        int type = inputNotifyType(peer);
        TLRPC.TL_peerNotifySettings res = new TLRPC.TL_peerNotifySettings();
        res.flags = 1 | 2 | 4 | 32;
        res.show_previews = prefs.getBoolean(notifyPreviewKey(type), true);
        res.silent = false;
        res.mute_until = prefs.getInt(notifyMuteKey(type), 0);
        res.other_sound = soundFromPrefs(prefs, notifySoundPathKey(type), notifySoundTitleKey(type), notifySoundDocKey(type));
        if (type == NotificationsController.TYPE_PRIVATE) {
            res.flags |= 64;
            res.stories_muted = !prefs.getBoolean("EnableAllStories", true);
        }
        return res;
    }

    private static void updateNotifySettingsForAccount(int account, TLRPC.InputNotifyPeer peer, TLRPC.TL_inputPeerNotifySettings settings, long selfId) {
        if (peer == null || settings == null) return;
        SharedPreferences preferences = notificationPrefs(account);
        SharedPreferences.Editor ed = preferences.edit();
        long dialogId = 0;
        long topicId = 0;
        int globalType = -1;
        if (peer instanceof TLRPC.TL_inputNotifyPeer) {
            dialogId = inputNotifyDialogId(((TLRPC.TL_inputNotifyPeer) peer).peer);
        } else if (peer instanceof TLRPC.TL_inputNotifyForumTopic) {
            TLRPC.TL_inputNotifyForumTopic topic = (TLRPC.TL_inputNotifyForumTopic) peer;
            dialogId = inputNotifyDialogId(topic.peer);
            topicId = topic.top_msg_id;
        } else if (peer instanceof TLRPC.TL_inputNotifyCommunity) {
            TLRPC.TL_inputNotifyCommunity community = (TLRPC.TL_inputNotifyCommunity) peer;
            dialogId = community.community == null ? 0 : -community.community.channel_id;
        } else {
            globalType = inputNotifyType(peer);
        }
        if (dialogId != 0) {
            String key = NotificationsController.getSharedPrefKey(dialogId, topicId, true);
            if ((settings.flags & 1) != 0) ed.putBoolean("content_preview_" + key, settings.show_previews);
            if ((settings.flags & 2) != 0) ed.putBoolean("silent_" + key, settings.silent);
            if ((settings.flags & 4) != 0) applyDialogMute(ed, "notify2_" + key, "notifyuntil_" + key, settings.mute_until);
            if ((settings.flags & 8) != 0) saveSoundPrefs(ed, settings.sound, "sound_path_" + key, "sound_" + key, "sound_document_id_" + key);
            if ((settings.flags & 64) != 0) ed.putBoolean("stories_" + key, !settings.stories_muted);
            ed.apply();
            long dialogFlags = 0;
            int notifyState = preferences.getInt("notify2_" + key, -1);
            if (notifyState == 2) {
                dialogFlags = 1L;
            } else if (notifyState == 3) {
                dialogFlags = ((long) preferences.getInt("notifyuntil_" + key, 0) << 32) | 1L;
            }
            if (topicId == 0) {
                MessagesStorage.getInstance(account).setDialogFlags(dialogId, dialogFlags);
                if ((dialogFlags & 1L) != 0) {
                    NotificationsController.getInstance(account).removeNotificationsForDialog(dialogId);
                }
            }
            final long did = dialogId;
            final long tid = topicId;
            AndroidUtilities.runOnUIThread(() -> {
                TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(did);
                if (dialog != null) dialog.notify_settings = buildPeerNotifySettings(account, did, tid);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.notificationsSettingsUpdated);
            });
        } else if (globalType != -1) {
            if ((settings.flags & 1) != 0) ed.putBoolean(notifyPreviewKey(globalType), settings.show_previews);
            if ((settings.flags & 4) != 0) ed.putInt(notifyMuteKey(globalType), settings.mute_until);
            if ((settings.flags & 8) != 0) saveSoundPrefs(ed, settings.sound, notifySoundPathKey(globalType), notifySoundTitleKey(globalType), notifySoundDocKey(globalType));
            if (globalType == NotificationsController.TYPE_PRIVATE && (settings.flags & 64) != 0) {
                ed.putBoolean("EnableAllStories", !settings.stories_muted);
            }
            ed.apply();
            AndroidUtilities.runOnUIThread(() -> {
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.notificationsSettingsUpdated);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
            });
        }
    }

    private static void resetNotifySettingsForAccount(int account) {
        SharedPreferences prefs = notificationPrefs(account);
        prefs.edit()
                .remove("EnableAll2").remove("EnableGroup2").remove("EnableChannel2").remove("EnableAllStories")
                .remove("EnablePreviewAll").remove("EnablePreviewGroup").remove("EnablePreviewChannel")
                .remove("GlobalSoundPath").remove("GlobalSound").remove("GlobalSoundDocId")
                .remove("GroupSoundPath").remove("GroupSound").remove("GroupSoundDocId")
                .remove("ChannelSoundPath").remove("ChannelSound").remove("ChannelSoundDocId")
                .apply();
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.notificationsSettingsUpdated);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        });
    }

    private static TL_account.TL_reactionsNotifySettings reactionsNotifySettings(int account) {
        TL_account.TL_reactionsNotifySettings res = new TL_account.TL_reactionsNotifySettings();
        SharedPreferences prefs = notificationPrefs(account);
        int flags = 0;
        if (prefs.getBoolean("EnableReactionsMessages", true)) {
            flags |= 1;
            res.messages_notify_from = new TL_account.TL_reactionNotificationsFromAll();
        }
        if (prefs.getBoolean("EnableReactionsStories", true)) {
            flags |= 2;
            res.stories_notify_from = new TL_account.TL_reactionNotificationsFromAll();
        }
        res.flags = flags;
        res.sound = new TLRPC.TL_notificationSoundDefault();
        res.show_previews = prefs.getBoolean("EnableReactionsPreview", true);
        return res;
    }

    private static TL_account.TL_reactionsNotifySettings saveReactionsNotifySettings(int account, TL_account.TL_reactionsNotifySettings settings) {
        if (settings != null) {
            notificationPrefs(account).edit()
                    .putBoolean("EnableReactionsMessages", settings.messages_notify_from != null)
                    .putBoolean("EnableReactionsStories", settings.stories_notify_from != null)
                    .putBoolean("EnableReactionsPreview", settings.show_previews)
                    .apply();
            AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.notificationsSettingsUpdated));
        }
        return reactionsNotifySettings(account);
    }

    static long dialogId(PrivateChat chat) {
        if ("dm".equals(chat.getKind()) && chat.getPeer() != null) return chat.getPeer().getId();
        // MTProto peerChannel dialog ids are -channel_id (Bot API -100... prefix is not used internally).
        return -chat.getId();
    }

    static TLRPC.Peer peer(PrivateChat chat) {
        if ("dm".equals(chat.getKind())) {
            return peerUserTl(chat.getPeer() == null ? 0 : chat.getPeer().getId());
        }
        TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
        peer.channel_id = chat.getId();
        return peer;
    }

    private static TLRPC.TL_peerUser peerUserTl(long userId) {
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = userId;
        return peer;
    }

    public static TLRPC.TL_messageReactions emptyReactions() {
        return new TLRPC.TL_messageReactions();
    }

    private static TLRPC.TL_messageReactions reactionsTl(List<PrivateReaction> list, long selfId) {
        TLRPC.TL_messageReactions out = new TLRPC.TL_messageReactions();
        if (list == null) return out;
        for (PrivateReaction item : list) {
            if (item == null || item.getCount() <= 0) continue;
            String emoji = item.getReaction() == null ? "" : item.getReaction().trim();
            if (emoji.isEmpty()) continue;
            boolean chosen = item.getUserIds() != null && item.getUserIds().contains(selfId);
            TLRPC.TL_reactionCount count = new TLRPC.TL_reactionCount();
            TLRPC.TL_reactionEmoji emojiTl = new TLRPC.TL_reactionEmoji();
            emojiTl.emoticon = emoji;
            count.reaction = emojiTl;
            count.count = item.getCount();
            count.chosen = chosen;
            if (chosen) {
                count.flags |= 1;
                count.chosen_order = 0;
            }
            out.results.add(count);
        }
        out.flags |= 1 << 2;
        out.can_see_list = true;
        return out;
    }

    static TLRPC.Message message(PrivateMessage source, PrivateChat chat, long selfId) {
        boolean isService = source.getTopicAction() != null && !source.getTopicAction().isEmpty();
        TLRPC.Message msg = isService ? new TLRPC.TL_messageService() : new TLRPC.TL_message();
        msg.id = (int) source.getId();
        msg.dialog_id = dialogId(chat);
        msg.peer_id = peer(chat);
        boolean isChannel = "channel".equals(chat.getKind());
        msg.from_id = new TLRPC.TL_peerUser();
        msg.from_id.user_id = source.getSenderId();
        if (isChannel) {
            msg.post = true;
            msg.flags |= 16384;
        }
        msg.flags |= 256;
        if (Boolean.TRUE.equals(source.getSilent())) {
            msg.silent = true;
            msg.flags |= 1 << 13;
        }
        msg.out = source.getSenderId() == selfId;
        if (msg.out) msg.flags |= 2;
        msg.message = source.getText() == null ? "" : source.getText();
        boolean scheduled = source.getScheduledAt() > 0;
        msg.date = (int) ((scheduled ? source.getScheduledAt() : source.getCreatedAt()) / 1000);
        if (source.getPostAuthor() != null && !source.getPostAuthor().isEmpty()) {
            msg.post_author = source.getPostAuthor();
            msg.flags |= 1 << 16;
        }
        boolean hasForwardSource = source.getForwardFromMessageId() != null
                || (source.getForwardFromName() != null && !source.getForwardFromName().isEmpty())
                || source.getForwardDate() > 0;
        if (hasForwardSource) {
            TLRPC.TL_messageFwdHeader fwd = new TLRPC.TL_messageFwdHeader();
            if (source.getForwardFromChatId() != null && source.getForwardFromChatId() > 0) {
                TLRPC.TL_peerChannel peerChannel = new TLRPC.TL_peerChannel();
                peerChannel.channel_id = source.getForwardFromChatId();
                fwd.from_id = peerChannel;
                fwd.flags |= 1;
            }
            if (source.getForwardFromName() != null && !source.getForwardFromName().isEmpty()) {
                fwd.from_name = source.getForwardFromName();
                fwd.flags |= 1 << 5;
            }
            long forwardedAt = source.getForwardDate() > 0 ? source.getForwardDate() : source.getCreatedAt();
            fwd.date = (int) (forwardedAt / 1000);
            if (source.getForwardFromMessageId() != null) {
                fwd.channel_post = source.getForwardFromMessageId().intValue();
                fwd.flags |= 1 << 2;
            }
            if (source.getForwardAuthor() != null && !source.getForwardAuthor().isEmpty()) {
                fwd.post_author = source.getForwardAuthor();
                fwd.flags |= 1 << 3;
            }
            msg.fwd_from = fwd;
            msg.flags |= 1 << 2;
        }
        if (source.getNoForwards()) {
            msg.noforwards = true;
            msg.flags |= 1 << 26;
        }
        if (source.getTtlSeconds() != null && source.getTtlSeconds() > 0) {
            msg.ttl_period = (int) (long) source.getTtlSeconds();
        }
        if (source.getEditedAt() != null) {
            msg.edit_date = (int) (source.getEditedAt() / 1000);
            msg.flags |= 32768;
        }
        fillMessageMedia(msg, source);
        boolean topicCreateRoot = isService && source.getTopicAction().contains("\"topic_create\"");
        int topicId = (int) source.getTopicId();
        boolean hasReply = source.getReplyToId() != null;
        if (hasReply || (chat.getForum() && topicId > 0 && !topicCreateRoot)) {
            TLRPC.TL_messageReplyHeader reply = new TLRPC.TL_messageReplyHeader();
            if (hasReply) {
                reply.reply_to_msg_id = source.getReplyToId().intValue();
                reply.flags |= 16;
            } else if (topicId > 1) {
                reply.reply_to_msg_id = topicId;
                reply.flags |= 16;
            }
            if (chat.getForum()) {
                reply.forum_topic = true;
                reply.flags |= 8;
                if (topicId > 1) {
                    reply.reply_to_top_id = topicId;
                    reply.flags |= 2;
                }
            }
            if (reply.reply_to_msg_id != 0 || reply.forum_topic) {
                msg.reply_to = reply;
                msg.flags |= 8;
            }
        }
        if (isService) {
            JsonObject action = new Gson().fromJson(source.getTopicAction(), JsonObject.class);
            String kind = action != null && action.has("kind") && !action.get("kind").isJsonNull() ? action.get("kind").getAsString() : "";
            if ("topic_create".equals(kind)) {
                TLRPC.TL_messageActionTopicCreate create = new TLRPC.TL_messageActionTopicCreate();
                create.title = action.has("title") && !action.get("title").isJsonNull() ? action.get("title").getAsString() : "";
                create.icon_color = action.has("iconColor") && !action.get("iconColor").isJsonNull() ? action.get("iconColor").getAsInt() : 0;
                if (action.has("iconEmojiId") && !action.get("iconEmojiId").isJsonNull()) {
                    create.icon_emoji_id = action.get("iconEmojiId").getAsLong();
                    if (create.icon_emoji_id != 0) create.flags |= 1;
                }
                msg.action = create;
            } else if ("topic_edit".equals(kind)) {
                TLRPC.TL_messageActionTopicEdit edit = new TLRPC.TL_messageActionTopicEdit();
                if (action.has("title") && !action.get("title").isJsonNull()) {
                    edit.title = action.get("title").getAsString();
                    edit.flags |= 1;
                }
                if (action.has("iconEmojiId") && !action.get("iconEmojiId").isJsonNull()) {
                    edit.icon_emoji_id = action.get("iconEmojiId").getAsLong();
                    edit.flags |= 2;
                }
                if (action.has("closed") && !action.get("closed").isJsonNull()) {
                    edit.closed = action.get("closed").getAsBoolean();
                    edit.flags |= 4;
                }
                if (action.has("hidden") && !action.get("hidden").isJsonNull()) {
                    edit.hidden = action.get("hidden").getAsBoolean();
                    edit.flags |= 8;
                }
                msg.action = edit;
            }
        }
        if (source.getGroupedId() != null && source.getGroupedId() != 0) {
            msg.grouped_id = source.getGroupedId();
            msg.flags |= 1 << 17;
        }
        if (source.getPinned()) {
            msg.pinned = true;
            msg.flags |= 1 << 24;
        }
        TLRPC.TL_messageReactions reactions = reactionsTl(source.getReactions(), selfId);
        if (!reactions.results.isEmpty()) {
            msg.reactions = reactions;
            msg.flags |= 1 << 20;
        }
        if (scheduled) {
            msg.unread = false;
        } else if (msg.out) {
            msg.unread = source.getId() > chat.getPeerLastReadId();
        } else {
            msg.unread = source.getId() > chat.getLastReadId();
        }
        return msg;
    }

    private static final long GIF_BOT_ID = 900000001L;

    private static TLRPC.TL_user gifBotUser(long selfId) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = GIF_BOT_ID;
        user.access_hash = GIF_BOT_ID;
        user.first_name = "GIF";
        user.last_name = "";
        user.username = "gif";
        user.bot = true;
        user.flags |= 1 | 2 | 4 | 8 | 16 | 32 | 64 | 16384;
        user.phone = "";
        user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        user.self = false;
        return user;
    }

    private static TLRPC.TL_botInlineMediaResult gifInlineResult(PrivateMedia media, long selfId) {
        TLRPC.TL_botInlineMediaResult result = new TLRPC.TL_botInlineMediaResult();
        result.id = "gif:" + media.getId();
        result.type = "gif";
        result.flags |= 2 | 4 | 8;
        String filename = media.getFilename();
        result.title = filename == null || filename.isEmpty() ? "GIF" : filename;
        result.description = media.getWidth() > 0 && media.getHeight() > 0
                ? media.getWidth() + "×" + media.getHeight() : "GIF";
        result.document = documentTl(media, "gif");
        TLRPC.TL_botInlineMessageMediaAuto message = new TLRPC.TL_botInlineMessageMediaAuto();
        message.message = "";
        message.flags = 0;
        message.entities = new ArrayList<>();
        result.send_message = message;
        return result;
    }

    private static TLRPC.TL_messages_botResults inlineGifResults(PrivateApiClient client, TLRPC.TL_messages_getInlineBotResults req, long selfId) {
        TLRPC.TL_messages_botResults res = new TLRPC.TL_messages_botResults();
        long queryId = System.nanoTime() & Long.MAX_VALUE;
        res.query_id = queryId == 0 ? 1 : queryId;
        res.cache_time = 60;
        res.gallery = true;
        res.flags |= 1;
        int offset = 0;
        try {
            if (req.offset != null && !req.offset.trim().isEmpty()) offset = Math.max(0, Integer.parseInt(req.offset.trim()));
        } catch (NumberFormatException ignored) {}
        int limit = 50;
        String query = req.query == null ? "" : req.query;
        List<PrivateMedia> gifs = client.searchGifs(query, offset, limit);
        if (gifs != null) {
            for (PrivateMedia media : gifs) {
                if (media == null || media.getId() <= 0) continue;
                res.results.add(gifInlineResult(media, selfId));
            }
            if (gifs.size() >= limit) {
                res.next_offset = String.valueOf(offset + limit);
                res.flags |= 2;
            }
        }
        res.users.add(gifBotUser(selfId));
        return res;
    }

    private static TLRPC.TL_updates sendInlineGifResult(PrivateApiClient client, TLRPC.TL_messages_sendInlineBotResult req, long selfId) throws Exception {
        String resultId = req.id == null ? "" : req.id;
        long mediaId = 0;
        if (resultId.startsWith("gif:")) {
            try {
                mediaId = Long.parseLong(resultId.substring(4));
            } catch (NumberFormatException ignored) {}
        }
        if (mediaId <= 0) throw new PrivateApiException(400, "INLINE_RESULT_EXPIRED");
        long chatId = resolveChatId(client, req.peer);
        PrivateChat chat = chat(client, chatId);
        Long replyTo = replyToId(req.reply_to);
        Long topicId = replyTopicId(req.reply_to);
        String clientMsgId = Long.toUnsignedString(req.random_id);
        rememberSend(clientMsgId);
        PrivateMessage sent = client.sendMediaMessage(chatId, mediaId, "gif", "", clientMsgId, replyTo, null, null, req.silent, req.schedule_date, topicId == null ? 0L : topicId);
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        TLRPC.Message tl = message(sent, chat, selfId);
        tl.random_id = req.random_id;
        res.updates.add(messageIdUpdate(req.random_id, sent.getId()));
        res.updates.add(newMessageUpdate(chat, tl));
        addChat(res.chats, chat, selfId);
        addUser(res.users, sent.getSender(), selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        res.date = (int) (System.currentTimeMillis() / 1000);
        return res;
    }

    static TLRPC.TL_user user(PrivateUser source, long selfId) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = source.getId();
        user.access_hash = source.getId() > 0 ? source.getId() : 1L;
        user.self = source.getId() == selfId;
        if (user.self) user.flags |= 1024;
        user.first_name = source.getDisplayName() == null || source.getDisplayName().isEmpty() ? source.getUsername() : source.getDisplayName();
        user.last_name = "";
        user.username = source.getUsername() == null ? "" : source.getUsername();
        user.flags |= 1 | 2 | 4 | 8 | 16 | 32 | 64;
        user.phone = source.getPhone() == null ? "" : source.getPhone();
        if (source.getAvatarMediaId() != null && source.getAvatarMediaId() > 0) {
            user.photo = avatarProfilePhoto(source.getAvatarMediaId());
        } else {
            user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        }
        int now = (int) (System.currentTimeMillis() / 1000);
        if (user.self) {
            TLRPC.TL_userStatusOnline online = new TLRPC.TL_userStatusOnline();
            online.expires = now + 60;
            user.status = online;
            user.flags |= 64;
        } else if (source.getLastSeenAt() != null && source.getLastSeenAt() > 0) {
            TLRPC.TL_userStatusOffline offline = new TLRPC.TL_userStatusOffline();
            offline.expires = (int) (source.getLastSeenAt() / 1000);
            user.status = offline;
            user.flags |= 64;
        } else {
            TLRPC.TL_userStatusRecently recently = new TLRPC.TL_userStatusRecently();
            user.status = recently;
            user.flags |= 64;
        }
        return user;
    }

    public static TLRPC.TL_userProfilePhoto avatarProfilePhoto(long mediaId) {
        TLRPC.TL_userProfilePhoto profilePhoto = new TLRPC.TL_userProfilePhoto();
        profilePhoto.photo_id = mediaId;
        profilePhoto.dc_id = 2;
        profilePhoto.photo_small = fileLocation(mediaId, 'a');
        profilePhoto.photo_big = fileLocation(mediaId, 'a');
        return profilePhoto;
    }

    static void addUser(ArrayList<TLRPC.User> users, PrivateUser source, long selfId) {
        if (source == null) return;
        for (TLRPC.User user : users) if (user.id == source.getId()) return;
        users.add(user(source, selfId));
    }

    static void addChat(ArrayList<TLRPC.Chat> chats, PrivateChat source, long selfId) {
        if (source == null || "dm".equals(source.getKind())) return;
        for (TLRPC.Chat chat : chats) if (chat.id == source.getId()) return;
        chats.add(chatTl(source, selfId));
    }

    private static TLRPC.Chat chatTl(PrivateChat source, long selfId) {
        String kind = source.getKind();
        if ("channel".equals(kind) || "group".equals(kind)) {
            boolean isChannel = "channel".equals(kind);
            TLRPC.TL_channel chat = new TLRPC.TL_channel();
            String myRole = source.getMyRole();
            boolean isOwner = "owner".equals(myRole) || source.getOwnerId() == selfId;
            boolean isAdmin = "admin".equals(myRole);
            boolean member = myRole != null && !myRole.isEmpty();
            chat.id = source.getId();
            chat.access_hash = source.getId() > 0 ? source.getId() : 1L;
            chat.title = source.getTitle();
            chat.username = isChannel ? source.getUsername() : null;
            chat.broadcast = isChannel;
            chat.megagroup = !isChannel;
            chat.creator = isOwner;
            chat.left = !member;
            chat.participants_count = Math.max(1, source.getMemberCount());
            chat.photo = new TLRPC.TL_chatPhotoEmpty();
            chat.date = (int) (source.getCreatedAt() / 1000);
            int flags = 0;
            int flags2 = 0;
            if (isOwner) flags |= 1;
            if (!member) flags |= 4;
            if (isChannel) flags |= 32;
            if (isChannel && source.getUsername() != null && !source.getUsername().isEmpty()) {
                flags |= 64;
                chat.usernames = new ArrayList<>();
                TLRPC.TL_username un = new TLRPC.TL_username();
                un.username = source.getUsername();
                un.editable = isOwner || isAdmin;
                un.active = source.getUsernameActive();
                un.flags = (un.editable ? 1 : 0) | (un.active ? 2 : 0);
                chat.usernames.add(un);
                flags2 |= (1 << 0);
            }
            if (!isChannel) flags |= 256;
            if (isOwner || isAdmin) {
                chat.admin_rights = isOwner ? fullAdminRights() : adminRights(source.getMyRights());
                flags |= (1 << 14);
            }
            Map<String, Boolean> myBanned = source.getMyBannedRights();
            if (myBanned != null && !myBanned.isEmpty()) {
                chat.banned_rights = bannedRights(myBanned, 0);
                flags |= (1 << 15);
            }
            chat.default_banned_rights = bannedRights(source.getDefaultBannedRights(), 0);
            flags |= (1 << 18);
            chat.signatures = source.getSignatures();
            if (chat.signatures) flags |= (1 << 11);
            chat.slowmode_enabled = source.getSlowMode() > 0;
            if (chat.slowmode_enabled) flags |= (1 << 22);
            chat.noforwards = source.getNoForwards();
            if (chat.noforwards) flags |= (1 << 27);
            chat.join_to_send = source.getJoinToSend();
            if (chat.join_to_send) flags |= (1 << 28);
            chat.join_request = source.getJoinByRequest();
            if (chat.join_request) flags |= (1 << 29);
            chat.forum = source.getForum();
            if (chat.forum) flags |= (1 << 30);
            if (source.getColor() > 0) {
                TLRPC.TL_peerColor color = new TLRPC.TL_peerColor();
                color.flags = 1;
                color.color = (int) source.getColor();
                chat.color = color;
                flags2 |= (1 << 7);
            }
            if (source.getEmojiStatusDocumentId() > 0) {
                TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
                status.document_id = source.getEmojiStatusDocumentId();
                if (source.getEmojiStatusUntil() > 0) {
                    status.flags = 1;
                    status.until = (int) (source.getEmojiStatusUntil() / 1000);
                }
                chat.emoji_status = status;
                flags2 |= (1 << 9);
            }
            flags |= (1 << 17);
            chat.flags = flags;
            chat.flags2 = flags2;
            return chat;
        }
        TLRPC.TL_chat chat = new TLRPC.TL_chat();
        chat.id = source.getId();
        chat.title = source.getTitle();
        chat.creator = source.getOwnerId() == selfId;
        chat.participants_count = Math.max(1, source.getMemberCount());
        chat.photo = new TLRPC.TL_chatPhotoEmpty();
        chat.date = (int) (source.getCreatedAt() / 1000);
        chat.version = 1;
        if (chat.creator) chat.flags |= 1;
        return chat;
    }

    private static TLRPC.TL_chatAdminRights fullAdminRights() {
        TLRPC.TL_chatAdminRights r = new TLRPC.TL_chatAdminRights();
        r.change_info = true;
        r.post_messages = true;
        r.edit_messages = true;
        r.delete_messages = true;
        r.ban_users = true;
        r.invite_users = true;
        r.pin_messages = true;
        r.add_admins = true;
        r.manage_call = true;
        r.other = true;
        r.manage_topics = true;
        r.flags = 0x7fffffff;
        return r;
    }

    private static TLRPC.TL_chatAdminRights adminRights() {
        TLRPC.TL_chatAdminRights r = new TLRPC.TL_chatAdminRights();
        r.change_info = true;
        r.post_messages = true;
        r.edit_messages = true;
        r.delete_messages = true;
        r.ban_users = true;
        r.invite_users = true;
        r.pin_messages = true;
        r.other = true;
        r.flags = 0x7fffffff;
        return r;
    }

    private static TLRPC.TL_chatAdminRights adminRights(Map<String, Boolean> rights) {
        TLRPC.TL_chatAdminRights r = new TLRPC.TL_chatAdminRights();
        if (rights == null) return r;
        r.change_info = Boolean.TRUE.equals(rights.get("changeInfo"));
        r.post_messages = Boolean.TRUE.equals(rights.get("postMessages"));
        r.edit_messages = Boolean.TRUE.equals(rights.get("editMessages"));
        r.delete_messages = Boolean.TRUE.equals(rights.get("deleteMessages"));
        r.ban_users = Boolean.TRUE.equals(rights.get("banUsers"));
        r.invite_users = Boolean.TRUE.equals(rights.get("inviteUsers"));
        r.pin_messages = Boolean.TRUE.equals(rights.get("pinMessages"));
        r.add_admins = Boolean.TRUE.equals(rights.get("addAdmins"));
        r.anonymous = Boolean.TRUE.equals(rights.get("anonymous"));
        r.manage_call = Boolean.TRUE.equals(rights.get("manageCall"));
        r.other = Boolean.TRUE.equals(rights.get("other"));
        r.manage_topics = Boolean.TRUE.equals(rights.get("manageTopics"));
        r.post_stories = Boolean.TRUE.equals(rights.get("postStories"));
        r.edit_stories = Boolean.TRUE.equals(rights.get("editStories"));
        r.delete_stories = Boolean.TRUE.equals(rights.get("deleteStories"));
        r.manage_direct_messages = Boolean.TRUE.equals(rights.get("manageDirectMessages"));
        r.manage_ranks = Boolean.TRUE.equals(rights.get("manageRanks"));
        r.manage_linked_peers = Boolean.TRUE.equals(rights.get("manageLinkedPeers"));
        r.manage_welcome_messages = Boolean.TRUE.equals(rights.get("manageWelcomeMessages"));
        r.flags = 0x7fffffff;
        return r;
    }

    private static JsonObject adminRightsJson(TLRPC.TL_chatAdminRights r) {
        JsonObject o = new JsonObject();
        if (r == null) return o;
        putRight(o, "changeInfo", r.change_info);
        putRight(o, "postMessages", r.post_messages);
        putRight(o, "editMessages", r.edit_messages);
        putRight(o, "deleteMessages", r.delete_messages);
        putRight(o, "banUsers", r.ban_users);
        putRight(o, "inviteUsers", r.invite_users);
        putRight(o, "pinMessages", r.pin_messages);
        putRight(o, "addAdmins", r.add_admins);
        putRight(o, "anonymous", r.anonymous);
        putRight(o, "manageCall", r.manage_call);
        putRight(o, "other", r.other);
        putRight(o, "manageTopics", r.manage_topics);
        putRight(o, "postStories", r.post_stories);
        putRight(o, "editStories", r.edit_stories);
        putRight(o, "deleteStories", r.delete_stories);
        putRight(o, "manageDirectMessages", r.manage_direct_messages);
        putRight(o, "manageRanks", r.manage_ranks);
        putRight(o, "manageLinkedPeers", r.manage_linked_peers);
        putRight(o, "manageWelcomeMessages", r.manage_welcome_messages);
        return o;
    }

    private static void putRight(JsonObject o, String key, boolean value) {
        if (value) o.addProperty(key, true);
    }

    private static TLRPC.TL_chatBannedRights bannedRights(Map<String, Boolean> rights, int untilDate) {
        TLRPC.TL_chatBannedRights r = new TLRPC.TL_chatBannedRights();
        if (rights != null) {
            r.view_messages = Boolean.TRUE.equals(rights.get("viewMessages"));
            r.send_messages = Boolean.TRUE.equals(rights.get("sendMessages"));
            r.send_media = Boolean.TRUE.equals(rights.get("sendMedia"));
            r.send_stickers = Boolean.TRUE.equals(rights.get("sendStickers"));
            r.send_gifs = Boolean.TRUE.equals(rights.get("sendGifs"));
            r.send_games = Boolean.TRUE.equals(rights.get("sendGames"));
            r.send_inline = Boolean.TRUE.equals(rights.get("sendInline"));
            r.embed_links = Boolean.TRUE.equals(rights.get("embedLinks"));
            r.send_polls = Boolean.TRUE.equals(rights.get("sendPolls"));
            r.change_info = Boolean.TRUE.equals(rights.get("changeInfo"));
            r.invite_users = Boolean.TRUE.equals(rights.get("inviteUsers"));
            r.pin_messages = Boolean.TRUE.equals(rights.get("pinMessages"));
            r.manage_topics = Boolean.TRUE.equals(rights.get("manageTopics"));
            r.send_photos = Boolean.TRUE.equals(rights.get("sendPhotos"));
            r.send_videos = Boolean.TRUE.equals(rights.get("sendVideos"));
            r.send_roundvideos = Boolean.TRUE.equals(rights.get("sendRoundvideos"));
            r.send_audios = Boolean.TRUE.equals(rights.get("sendAudios"));
            r.send_voices = Boolean.TRUE.equals(rights.get("sendVoices"));
            r.send_docs = Boolean.TRUE.equals(rights.get("sendDocs"));
            r.send_plain = Boolean.TRUE.equals(rights.get("sendPlain"));
            r.edit_rank = Boolean.TRUE.equals(rights.get("editRank"));
            r.send_reactions = Boolean.TRUE.equals(rights.get("sendReactions"));
            r.manage_linked_peers = Boolean.TRUE.equals(rights.get("manageLinkedPeers"));
        }
        r.until_date = untilDate;
        r.flags = 0x7fffffff;
        return r;
    }

    private static JsonObject bannedRightsJson(TLRPC.TL_chatBannedRights r) {
        JsonObject o = new JsonObject();
        if (r == null) return o;
        putRight(o, "viewMessages", r.view_messages);
        putRight(o, "sendMessages", r.send_messages);
        putRight(o, "sendMedia", r.send_media);
        putRight(o, "sendStickers", r.send_stickers);
        putRight(o, "sendGifs", r.send_gifs);
        putRight(o, "sendGames", r.send_games);
        putRight(o, "sendInline", r.send_inline);
        putRight(o, "embedLinks", r.embed_links);
        putRight(o, "sendPolls", r.send_polls);
        putRight(o, "changeInfo", r.change_info);
        putRight(o, "inviteUsers", r.invite_users);
        putRight(o, "pinMessages", r.pin_messages);
        putRight(o, "manageTopics", r.manage_topics);
        putRight(o, "sendPhotos", r.send_photos);
        putRight(o, "sendVideos", r.send_videos);
        putRight(o, "sendRoundvideos", r.send_roundvideos);
        putRight(o, "sendAudios", r.send_audios);
        putRight(o, "sendVoices", r.send_voices);
        putRight(o, "sendDocs", r.send_docs);
        putRight(o, "sendPlain", r.send_plain);
        putRight(o, "editRank", r.edit_rank);
        putRight(o, "sendReactions", r.send_reactions);
        putRight(o, "manageLinkedPeers", r.manage_linked_peers);
        return o;
    }

    private static TLRPC.WallPaper wallpaperTl(JsonElement element) {
        if (element == null || !element.isJsonObject()) return null;
        JsonObject o = element.getAsJsonObject();
        if (!o.has("id") || o.get("id").isJsonNull()) return null;
        TLRPC.TL_wallPaper w = new TLRPC.TL_wallPaper();
        w.id = o.get("id").getAsLong();
        w.access_hash = o.has("accessHash") && !o.get("accessHash").isJsonNull() ? o.get("accessHash").getAsLong() : 0;
        w.slug = o.has("slug") && !o.get("slug").isJsonNull() ? o.get("slug").getAsString() : "";
        w.document = new TLRPC.TL_documentEmpty();
        w.flags = 0;
        return w;
    }

    private static Object wallpaperInput(TLRPC.InputWallPaper wallpaper) {
        if (wallpaper instanceof TLRPC.TL_inputWallPaper) {
            TLRPC.TL_inputWallPaper w = (TLRPC.TL_inputWallPaper) wallpaper;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", w.id);
            out.put("accessHash", w.access_hash);
            return out;
        }
        if (wallpaper instanceof TLRPC.TL_inputWallPaperSlug) {
            return ((TLRPC.TL_inputWallPaperSlug) wallpaper).slug;
        }
        if (wallpaper instanceof TLRPC.TL_inputWallPaperNoFile) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", ((TLRPC.TL_inputWallPaperNoFile) wallpaper).id);
            return out;
        }
        return com.google.gson.JsonNull.INSTANCE;
    }

    private static TLRPC.TL_updates updateChatSetting(PrivateApiClient client, long chatId, String key, Object value, long selfId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(key, value);
        return updateChatSettings(client, chatId, body, selfId);
    }

    private static TLRPC.TL_updates updateChatSettings(PrivateApiClient client, long chatId, Map<String, Object> body, long selfId) throws Exception {
        if (chatId == 0) throw new PrivateApiException(400, MygramStrings.pick("群组参数无效", "Invalid chat"));
        PrivateChat updated = client.updateChatSettings(chatId, body);
        rememberChat(updated);
        return chatUpdates(updated, selfId);
    }

    private static boolean hasAnyAdminRight(TLRPC.TL_chatAdminRights r) {
        return r != null && (r.change_info || r.post_messages || r.edit_messages || r.delete_messages
                || r.ban_users || r.invite_users || r.pin_messages || r.add_admins || r.anonymous
                || r.manage_call || r.other || r.manage_topics || r.post_stories || r.edit_stories
                || r.delete_stories || r.manage_direct_messages || r.manage_ranks
                || r.manage_linked_peers || r.manage_welcome_messages);
    }

    private static long inputPeerUserId(TLRPC.InputPeer peer, long selfId) {
        if (peer == null) return 0;
        if (peer instanceof TLRPC.TL_inputPeerSelf) return selfId;
        return peer.user_id;
    }

    private static PrivatePrivacyRule privacyRulePrivate(TLRPC.InputPrivacyRule rule, long selfId) {
        PrivatePrivacyRule out = new PrivatePrivacyRule();
        if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll) {
            out.setType("allow_all");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowAll) {
            out.setType("disallow_all");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts) {
            out.setType("allow_contacts");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowContacts) {
            out.setType("disallow_contacts");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowCloseFriends) {
            out.setType("allow_close_friends");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowPremium) {
            out.setType("allow_premium");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowBots) {
            out.setType("allow_bots");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowBots) {
            out.setType("disallow_bots");
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowUsers) {
            out.setType("allow_users");
            List<Long> ids = new ArrayList<>();
            for (TLRPC.InputUser user : ((TLRPC.TL_inputPrivacyValueAllowUsers) rule).users) {
                long id = user instanceof TLRPC.TL_inputUserSelf ? selfId : user.user_id;
                if (id != 0 && !ids.contains(id)) ids.add(id);
            }
            out.setUsers(ids);
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
            out.setType("disallow_users");
            List<Long> ids = new ArrayList<>();
            for (TLRPC.InputUser user : ((TLRPC.TL_inputPrivacyValueDisallowUsers) rule).users) {
                long id = user instanceof TLRPC.TL_inputUserSelf ? selfId : user.user_id;
                if (id != 0 && !ids.contains(id)) ids.add(id);
            }
            out.setUsers(ids);
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueAllowChatParticipants) {
            out.setType("allow_chat_participants");
            out.setUsers(new ArrayList<>(((TLRPC.TL_inputPrivacyValueAllowChatParticipants) rule).chats));
        } else if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowChatParticipants) {
            out.setType("disallow_chat_participants");
            out.setUsers(new ArrayList<>(((TLRPC.TL_inputPrivacyValueDisallowChatParticipants) rule).chats));
        } else {
            return null;
        }
        return out;
    }

    private static TLRPC.PrivacyRule privacyRuleOutput(PrivatePrivacyRule rule) {
        if (rule == null || rule.getType() == null) return null;
        switch (rule.getType()) {
            case "allow_all": return new TLRPC.TL_privacyValueAllowAll();
            case "disallow_all": return new TLRPC.TL_privacyValueDisallowAll();
            case "allow_contacts": return new TLRPC.TL_privacyValueAllowContacts();
            case "disallow_contacts": return new TLRPC.TL_privacyValueDisallowContacts();
            case "allow_close_friends": return new TLRPC.TL_privacyValueAllowCloseFriends();
            case "allow_premium": return new TLRPC.TL_privacyValueAllowPremium();
            case "allow_bots": return new TLRPC.TL_privacyValueAllowBots();
            case "disallow_bots": return new TLRPC.TL_privacyValueDisallowBots();
            case "allow_users": {
                TLRPC.TL_privacyValueAllowUsers out = new TLRPC.TL_privacyValueAllowUsers();
                if (rule.getUsers() != null) out.users.addAll(rule.getUsers());
                return out;
            }
            case "disallow_users": {
                TLRPC.TL_privacyValueDisallowUsers out = new TLRPC.TL_privacyValueDisallowUsers();
                if (rule.getUsers() != null) out.users.addAll(rule.getUsers());
                return out;
            }
            case "allow_chat_participants": {
                TLRPC.TL_privacyValueAllowChatParticipants out = new TLRPC.TL_privacyValueAllowChatParticipants();
                if (rule.getUsers() != null) out.chats.addAll(rule.getUsers());
                return out;
            }
            case "disallow_chat_participants": {
                TLRPC.TL_privacyValueDisallowChatParticipants out = new TLRPC.TL_privacyValueDisallowChatParticipants();
                if (rule.getUsers() != null) out.chats.addAll(rule.getUsers());
                return out;
            }
            default: return null;
        }
    }

    private static long filterCurrentUserId() {
        PrivateUser self = PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext);
        return self == null ? 0 : self.getId();
    }

    private static long filterPeerId(TLRPC.InputPeer peer, long selfId) {
        if (peer == null) return 0;
        if (peer instanceof TLRPC.TL_inputPeerSelf) return selfId;
        if (peer.user_id != 0) return peer.user_id;
        if (peer.chat_id != 0) return -peer.chat_id;
        if (peer.channel_id != 0) return -peer.channel_id;
        return 0;
    }

    private static ArrayList<Long> filterPeerIds(ArrayList<TLRPC.InputPeer> peers, long selfId) {
        ArrayList<Long> ids = new ArrayList<>();
        if (peers == null) return ids;
        for (TLRPC.InputPeer peer : peers) {
            long id = filterPeerId(peer, selfId);
            if (id != 0 && !ids.contains(id)) ids.add(id);
        }
        return ids;
    }

    private static ArrayList<TLRPC.InputPeer> filterInputPeers(List<Long> ids, long selfId) {
        ArrayList<TLRPC.InputPeer> peers = new ArrayList<>();
        if (ids == null) return peers;
        HashSet<Long> seen = new HashSet<>();
        for (Long boxed : ids) {
            if (boxed == null) continue;
            long id = boxed;
            if (id == 0 || !seen.add(id)) continue;
            if (id > 0) {
                if (id == selfId) {
                    peers.add(new TLRPC.TL_inputPeerSelf());
                } else {
                    TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
                    peer.user_id = id;
                    peer.access_hash = 0;
                    peers.add(peer);
                }
            } else {
                TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
                peer.channel_id = (int) -id;
                peer.access_hash = 0;
                peers.add(peer);
            }
        }
        return peers;
    }

    private static TLRPC.TL_dialogFilter dialogFilterTl(PrivateDialogFilter f, long selfId) {
        TLRPC.TL_dialogFilter res = new TLRPC.TL_dialogFilter();
        res.id = f.getId();
        res.title = new TLRPC.TL_textWithEntities();
        res.title.text = f.getTitle() == null ? "" : f.getTitle();
        res.title.entities = new ArrayList<>();
        res.contacts = f.getContacts();
        res.non_contacts = f.getNonContacts();
        res.groups = f.getGroups();
        res.broadcasts = f.getBroadcasts();
        res.bots = f.getBots();
        res.exclude_muted = f.getExcludeMuted();
        res.exclude_read = f.getExcludeRead();
        res.exclude_archived = f.getExcludeArchived();
        res.title_noanimate = f.getTitleNoanimate();
        if (f.getEmoticon() != null && !f.getEmoticon().isEmpty()) {
            res.flags |= 1 << 25;
            res.emoticon = f.getEmoticon();
        }
        if (f.getColor() != null) {
            res.flags |= 1 << 27;
            res.color = f.getColor();
        }
        res.pinned_peers = filterInputPeers(f.getPinnedPeers(), selfId);
        res.include_peers = filterInputPeers(f.getIncludePeers(), selfId);
        res.exclude_peers = filterInputPeers(f.getExcludePeers(), selfId);
        return res;
    }

    private static PrivateDialogFilter dialogFilterPrivate(TLRPC.DialogFilter f, int fallbackId, long selfId) {
        PrivateDialogFilter out = new PrivateDialogFilter();
        out.setId(f.id != 0 ? f.id : fallbackId);
        out.setTitle(f.title == null || f.title.text == null ? "" : f.title.text);
        out.setEmoticon((f.flags & (1 << 25)) != 0 ? f.emoticon : null);
        out.setColor((f.flags & (1 << 27)) != 0 ? f.color : null);
        out.setContacts(f.contacts);
        out.setNonContacts(f.non_contacts);
        out.setGroups(f.groups);
        out.setBroadcasts(f.broadcasts);
        out.setBots(f.bots);
        out.setExcludeMuted(f.exclude_muted);
        out.setExcludeRead(f.exclude_read);
        out.setExcludeArchived(f.exclude_archived);
        out.setTitleNoanimate(f.title_noanimate);
        out.setPinnedPeers(filterPeerIds(f.pinned_peers, selfId));
        out.setIncludePeers(filterPeerIds(f.include_peers, selfId));
        out.setExcludePeers(filterPeerIds(f.exclude_peers, selfId));
        return out;
    }

    private static TLRPC.TL_updates emptyUpdates() {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        res.date = (int) (System.currentTimeMillis() / 1000);
        return res;
    }

    private static TLRPC.TL_updates chatUpdates(PrivateChat chat, long selfId) {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        if (chat != null) {
            TL_update.TL_updateChat upd = new TL_update.TL_updateChat();
            upd.chat_id = chat.getId();
            res.updates.add(upd);
            addChat(res.chats, chat, selfId);
            addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            if (chat.getPeer() != null) addUser(res.users, chat.getPeer(), selfId);
        }
        res.date = (int) (System.currentTimeMillis() / 1000);
        return res;
    }

    private static TLRPC.TL_messages_chatFull chatFull(int account, PrivateChatDetail detail, long selfId) {
        PrivateChat chat = detail.getChat();
        TLRPC.TL_messages_chatFull res = new TLRPC.TL_messages_chatFull();
        addChat(res.chats, chat, selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        int membersCount = Math.max(1, detail.getMembers() == null ? chat.getMemberCount() : detail.getMembers().size());
        int adminCount = 0;
        if (detail.getMembers() != null) {
            for (PrivateChatMember m : detail.getMembers()) {
                addUser(res.users, m.getUser(), selfId);
                if ("owner".equals(m.getRole()) || "admin".equals(m.getRole())) adminCount++;
            }
        }
        boolean isChannel = "channel".equals(chat.getKind());
        if (isChannel || "group".equals(chat.getKind())) {
            TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
            full.id = chat.getId();
            full.about = chat.getAbout() == null ? "" : chat.getAbout();
            full.participants_count = membersCount;
            full.admins_count = adminCount;
            full.kicked_count = 0;
            full.banned_count = 0;
            full.read_inbox_max_id = (int) chat.getLastReadId();
            full.read_outbox_max_id = (int) chat.getPeerLastReadId();
            full.unread_count = chat.getUnreadCount();
            full.chat_photo = new TLRPC.TL_photoEmpty();
            full.notify_settings = buildPeerNotifySettings(account, dialogId(chat), 0);
            full.pts = 1;
            boolean owner = "owner".equals(chat.getMyRole()) || chat.getOwnerId() == selfId;
            boolean admin = owner || "admin".equals(chat.getMyRole());
            full.can_view_participants = true;
            full.can_set_username = admin && isChannel;
            full.can_delete_channel = owner;
            full.flags = (1 << 0) | (1 << 1) | (1 << 2) | (1 << 3) | (1 << 6);
            full.flags2 = owner ? (1 << 0) : 0;
            if (detail.getJoinRequests() != null && !detail.getJoinRequests().isEmpty()) {
                full.requests_pending = detail.getJoinRequests().size();
                full.recent_requesters = new ArrayList<>();
                for (PrivateJoinRequest joinRequest : detail.getJoinRequests()) {
                    if (joinRequest.getUser() != null) {
                        full.recent_requesters.add(joinRequest.getUser().getId());
                        addUser(res.users, joinRequest.getUser(), selfId);
                    }
                }
                full.flags |= (1 << 28);
            }
            if (chat.getParticipantsHidden()) {
                full.participants_hidden = true;
                full.flags2 |= (1 << 2);
            }
            if (chat.getSlowMode() > 0) {
                full.slowmode_seconds = (int) Math.min(Integer.MAX_VALUE, chat.getSlowMode());
                full.flags |= (1 << 17);
            }
            if (chat.getTtlPeriod() > 0) {
                full.ttl_period = (int) Math.min(Integer.MAX_VALUE, chat.getTtlPeriod());
                full.flags |= (1 << 24);
            }
            if (chat.getDiscussionChatId() > 0) {
                full.linked_chat_id = chat.getDiscussionChatId();
                full.flags |= (1 << 14);
            }
            String reactionsMode = chat.getReactionsMode() == null ? "all" : chat.getReactionsMode();
            if ("none".equals(reactionsMode)) {
                full.available_reactions = new TLRPC.TL_chatReactionsNone();
            } else if ("some".equals(reactionsMode)) {
                TLRPC.TL_chatReactionsSome some = new TLRPC.TL_chatReactionsSome();
                if (chat.getAvailableReactions() != null) {
                    for (String emoticon : chat.getAvailableReactions()) {
                        if (emoticon == null || emoticon.isEmpty()) continue;
                        TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
                        reaction.emoticon = emoticon;
                        some.reactions.add(reaction);
                    }
                }
                full.available_reactions = some;
            } else {
                full.available_reactions = new TLRPC.TL_chatReactionsAll();
            }
            if (detail.getInvites() != null) {
                for (PrivateInvite inv : detail.getInvites()) {
                    if (inv != null && inv.getPermanent() && !inv.getRevoked() && !inv.getExpired()) {
                        full.exported_invite = inviteTl(inv);
                        full.flags |= (1 << 23);
                        break;
                    }
                }
            }
            full.flags |= (1 << 30);
            full.reactions_limit = 100;
            full.flags2 |= (1 << 13);
            TLRPC.WallPaper wallpaper = wallpaperTl(chat.getWallpaper());
            if (wallpaper != null) {
                full.wallpaper = wallpaper;
                full.flags2 |= (1 << 7);
            }
            res.full_chat = full;
        } else {
            TLRPC.TL_chatFull full = new TLRPC.TL_chatFull();
            full.id = chat.getId();
            full.about = chat.getAbout() == null ? "" : chat.getAbout();
            TLRPC.TL_chatParticipants participants = new TLRPC.TL_chatParticipants();
            participants.chat_id = chat.getId();
            participants.version = 1;
            if (detail.getMembers() != null) {
                for (PrivateChatMember m : detail.getMembers()) {
                    TLRPC.ChatParticipant p = "owner".equals(m.getRole())
                            ? new TLRPC.TL_chatParticipantCreator() : ("admin".equals(m.getRole())
                            ? new TLRPC.TL_chatParticipantAdmin() : new TLRPC.TL_chatParticipant());
                    p.user_id = m.getUser().getId();
                    p.inviter_id = chat.getOwnerId();
                    p.date = (int) (m.getJoinedAt() / 1000);
                    participants.participants.add(p);
                }
            }
            full.participants = participants;
            full.notify_settings = buildPeerNotifySettings(account, dialogId(chat), 0);
            full.chat_photo = new TLRPC.TL_photoEmpty();
            if (detail.getInvites() != null) {
                for (PrivateInvite inv : detail.getInvites()) {
                    if (inv != null && inv.getPermanent() && !inv.getRevoked() && !inv.getExpired()) {
                        full.exported_invite = inviteTl(inv);
                        full.flags |= (1 << 13);
                        break;
                    }
                }
            }
            res.full_chat = full;
        }
        return res;
    }

    // ---- Invite link helpers ----
    // ---- Invite link helpers ----
    private static TLRPC.TL_chatInviteExported inviteTl(PrivateInvite inv) {
        TLRPC.TL_chatInviteExported out = new TLRPC.TL_chatInviteExported();
        if (inv == null) return out;
        String link = inv.getLink() == null ? "" : inv.getLink();
        out.link = link;
        out.admin_id = inv.getAdminId();
        out.date = (int) (inv.getDate() / 1000L);
        out.flags = 0;
        out.revoked = inv.getRevoked();
        if (out.revoked) out.flags |= (1 << 0);
        out.permanent = inv.getPermanent();
        if (out.permanent) out.flags |= (1 << 5);
        out.request_needed = inv.getRequestNeeded();
        if (out.request_needed) out.flags |= (1 << 6);
        if (inv.getStartDate() > 0) {
            out.start_date = (int) (inv.getStartDate() / 1000L);
            out.flags |= (1 << 4);
        }
        if (inv.getExpireDate() > 0) {
            out.expire_date = (int) (inv.getExpireDate() / 1000L);
            out.flags |= (1 << 1);
        }
        if (inv.getUsageLimit() > 0) {
            out.usage_limit = clampInt(inv.getUsageLimit());
            out.flags |= (1 << 2);
        }
        out.usage = clampInt(inv.getUsage());
        out.flags |= (1 << 3);
        out.requested = clampInt(inv.getRequested());
        if (out.requested > 0) out.flags |= (1 << 7);
        if (inv.getTitle() != null && !inv.getTitle().isEmpty()) {
            out.title = inv.getTitle();
            out.flags |= (1 << 8);
        }
        out.expired = inv.getExpired();
        return out;
    }

    private static int clampInt(long value) {
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, value));
    }

    private static void inviteUsers(ArrayList<TLRPC.User> users, PrivateChatDetail detail, long selfId) {
        addUser(users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        if (detail != null && detail.getMembers() != null) {
            for (PrivateChatMember m : detail.getMembers()) {
                if (m != null) addUser(users, m.getUser(), selfId);
            }
        }
    }

    private static TLRPC.ChatInvite checkChatInvite(PrivateApiClient client, TLRPC.TL_messages_checkChatInvite req, long selfId) throws Exception {
        PrivateInvitePreview preview = client.checkChatInvite(req.hash);
        PrivateChat previewChat = preview.getChat();
        if (preview.getAlreadyMember() && previewChat != null) {
            rememberChat(previewChat);
            TLRPC.TL_chatInviteAlready already = new TLRPC.TL_chatInviteAlready();
            already.chat = chatTl(previewChat, selfId);
            return already;
        }
        TLRPC.TL_chatInvite invite = new TLRPC.TL_chatInvite();
        boolean channel = !"group".equals(preview.getKind());
        invite.title = preview.getTitle() == null ? "" : preview.getTitle();
        String about = preview.getAbout();
        if (about != null && !about.isEmpty()) {
            invite.about = about;
            invite.flags |= (1 << 5);
        }
        invite.photo = new TLRPC.TL_photoEmpty();
        invite.participants_count = preview.getMemberCount();
        invite.color = 0;
        invite.channel = true;
        invite.broadcast = channel;
        invite.megagroup = !channel;
        if (invite.channel) invite.flags |= (1 << 0);
        if (invite.broadcast) invite.flags |= (1 << 1);
        if (!channel) invite.flags |= (1 << 3);
        String username = preview.getUsername();
        invite.isPublic = username != null && !username.isEmpty();
        if (invite.isPublic) invite.flags |= (1 << 2);
        PrivateInvite inviteInfo = preview.getInvite();
        if (inviteInfo != null && inviteInfo.getRequestNeeded()) {
            invite.request_needed = true;
            invite.flags |= (1 << 6);
        }
        return invite;
    }

    private static TLRPC.TL_messages_chatInviteImporters chatInviteImporters(PrivateApiClient client, TLRPC.TL_messages_getChatInviteImporters req, long selfId) throws Exception {
        long chatId = resolveChatId(client, req.peer);
        PrivateChatDetail detail = client.getChatDetail(chatId);
        rememberChat(detail.getChat());
        TLRPC.TL_messages_chatInviteImporters result = new TLRPC.TL_messages_chatInviteImporters();
        String linkFilter = req.link == null ? "" : req.link.trim();
        String queryText = req.q == null ? "" : req.q.trim().toLowerCase(java.util.Locale.ROOT);
        long offsetUserId = inputUserId(req.offset_user, selfId);
        boolean pastOffset = offsetUserId == 0;
        int limit = req.limit <= 0 ? 50 : req.limit;
        int total = 0;
        if (req.subscription_expired) {
            // The private server does not model paid channel subscriptions.
            result.count = 0;
            return result;
        }
        if (req.requested) {
            if (detail.getJoinRequests() != null) {
                for (PrivateJoinRequest pending : detail.getJoinRequests()) {
                    if (pending == null || pending.getUser() == null) continue;
                    if (!linkFilter.isEmpty() && !linkFilter.equals(pending.getLink())) continue;
                    PrivateUser user = pending.getUser();
                    String haystack = ((user.getDisplayName() == null ? "" : user.getDisplayName()) + " " + (user.getUsername() == null ? "" : user.getUsername())).toLowerCase(java.util.Locale.ROOT);
                    if (!queryText.isEmpty() && !haystack.contains(queryText)) continue;
                    total++;
                    if (!pastOffset) {
                        if (user.getId() == offsetUserId) pastOffset = true;
                        continue;
                    }
                    if (result.importers.size() >= limit) continue;
                    TLRPC.TL_chatInviteImporter importer = new TLRPC.TL_chatInviteImporter();
                    importer.user_id = user.getId();
                    importer.date = (int) (pending.getCreatedAt() / 1000L);
                    importer.requested = true;
                    importer.flags = 1;
                    result.importers.add(importer);
                    addUser(result.users, user, selfId);
                }
            }
        } else if (detail.getInviteImporters() != null) {
            for (PrivateInviteImporter row : detail.getInviteImporters()) {
                if (row == null || row.getUser() == null) continue;
                if (!linkFilter.isEmpty() && !linkFilter.equals(row.getLink())) continue;
                PrivateUser user = row.getUser();
                String haystack = ((user.getDisplayName() == null ? "" : user.getDisplayName()) + " " + (user.getUsername() == null ? "" : user.getUsername())).toLowerCase(java.util.Locale.ROOT);
                if (!queryText.isEmpty() && !haystack.contains(queryText)) continue;
                total++;
                if (!pastOffset) {
                    if (user.getId() == offsetUserId) pastOffset = true;
                    continue;
                }
                if (result.importers.size() >= limit) continue;
                TLRPC.TL_chatInviteImporter importer = new TLRPC.TL_chatInviteImporter();
                importer.user_id = user.getId();
                importer.date = (int) (row.getDate() / 1000L);
                importer.requested = false;
                importer.flags = 0;
                if (row.getApprovedBy() > 0) {
                    importer.approved_by = row.getApprovedBy();
                    importer.flags |= (1 << 1);
                }
                result.importers.add(importer);
                addUser(result.users, user, selfId);
            }
        }
        result.count = total;
        return result;
    }

    private static TLRPC.TL_channels_channelParticipants channelParticipants(PrivateChatDetail detail, TLRPC.TL_channels_getParticipants req, long selfId) {
        PrivateChat chat = detail.getChat();
        TLRPC.TL_channels_channelParticipants res = new TLRPC.TL_channels_channelParticipants();
        if (req.filter instanceof TLRPC.TL_channelParticipantsBots) {
            res.count = 0;
            return res;
        }
        boolean bannedFilter = req.filter instanceof TLRPC.TL_channelParticipantsBanned;
        boolean kickedFilter = req.filter instanceof TLRPC.TL_channelParticipantsKicked;
        boolean adminsOnly = req.filter instanceof TLRPC.TL_channelParticipantsAdmins;
        String query = req.filter == null || req.filter.q == null ? "" : req.filter.q.trim().toLowerCase();
        ArrayList<TLRPC.ChannelParticipant> allParts = new ArrayList<>();
        ArrayList<PrivateUser> allUsers = new ArrayList<>();
        if (bannedFilter || kickedFilter) {
            HashSet<Long> seen = new HashSet<>();
            if (detail.getMembers() != null) {
                for (PrivateChatMember m : detail.getMembers()) {
                    if (m.getBannedRights() == null || m.getBannedRights().isEmpty()) continue;
                    boolean restrictedView = Boolean.TRUE.equals(m.getBannedRights().get("viewMessages"));
                    if (kickedFilter && !restrictedView) continue;
                    if (bannedFilter && restrictedView) continue;
                    TLRPC.TL_channelParticipantBanned p = new TLRPC.TL_channelParticipantBanned();
                    p.peer = peerUserTl(m.getUser().getId());
                    p.kicked_by = chat.getOwnerId();
                    p.date = (int) (m.getJoinedAt() / 1000);
                    p.banned_rights = bannedRights(m.getBannedRights(), (int) (m.getBanUntil() / 1000));
                    p.left = false;
                    p.flags = 0;
                    if (m.getRank() != null && !m.getRank().isEmpty()) {
                        p.rank = m.getRank();
                        p.flags |= (1 << 2);
                    }
                    allParts.add(p);
                    allUsers.add(m.getUser());
                    seen.add(m.getUser().getId());
                }
            }
            if (detail.getBans() != null) {
                for (PrivateChatBan ban : detail.getBans()) {
                    if (ban.getUser() == null || seen.contains(ban.getUser().getId())) continue;
                    TLRPC.TL_channelParticipantBanned p = new TLRPC.TL_channelParticipantBanned();
                    p.peer = peerUserTl(ban.getUser().getId());
                    p.kicked_by = ban.getBannedBy();
                    p.date = (int) (ban.getBannedAt() / 1000);
                    p.banned_rights = bannedRights(ban.getRights(), (int) (ban.getUntil() / 1000));
                    p.left = true;
                    p.flags = 0;
                    allParts.add(p);
                    allUsers.add(ban.getUser());
                }
            }
        } else if (detail.getMembers() != null) {
            for (PrivateChatMember m : detail.getMembers()) {
                if (adminsOnly && !"owner".equals(m.getRole()) && !"admin".equals(m.getRole())) continue;
                long uid = m.getUser().getId();
                int date = (int) (m.getJoinedAt() / 1000);
                TLRPC.ChannelParticipant p;
                if ("owner".equals(m.getRole())) {
                    TLRPC.TL_channelParticipantCreator creator = new TLRPC.TL_channelParticipantCreator();
                    creator.peer = peerUserTl(uid);
                    creator.admin_rights = fullAdminRights();
                    p = creator;
                } else if ("admin".equals(m.getRole())) {
                    TLRPC.TL_channelParticipantAdmin admin = new TLRPC.TL_channelParticipantAdmin();
                    admin.peer = peerUserTl(uid);
                    admin.inviter_id = chat.getOwnerId();
                    admin.promoted_by = chat.getOwnerId();
                    admin.date = date;
                    admin.admin_rights = adminRights(m.getRights());
                    admin.can_edit = chat.getOwnerId() == selfId && uid != selfId;
                    admin.self = uid == selfId;
                    admin.flags = (admin.can_edit ? 1 : 0) | (admin.self ? 2 : 0);
                    p = admin;
                } else if (m.getBannedRights() != null && !m.getBannedRights().isEmpty()) {
                    TLRPC.TL_channelParticipantBanned banned = new TLRPC.TL_channelParticipantBanned();
                    banned.peer = peerUserTl(uid);
                    banned.kicked_by = chat.getOwnerId();
                    banned.date = date;
                    banned.banned_rights = bannedRights(m.getBannedRights(), (int) (m.getBanUntil() / 1000));
                    banned.left = false;
                    banned.flags = 0;
                    if (m.getRank() != null && !m.getRank().isEmpty()) {
                        banned.rank = m.getRank();
                        banned.flags |= (1 << 2);
                    }
                    p = banned;
                } else {
                    TLRPC.TL_channelParticipant member = new TLRPC.TL_channelParticipant();
                    member.peer = peerUserTl(uid);
                    member.date = date;
                    member.flags = 0;
                    p = member;
                }
                allParts.add(p);
                allUsers.add(m.getUser());
            }
        }
        ArrayList<TLRPC.ChannelParticipant> filteredParts = new ArrayList<>();
        ArrayList<PrivateUser> filteredUsers = new ArrayList<>();
        for (int i = 0; i < allParts.size(); i++) {
            PrivateUser u = allUsers.get(i);
            if (!query.isEmpty()) {
                String name = u.getDisplayName() == null ? "" : u.getDisplayName().toLowerCase(Locale.ROOT);
                String username = u.getUsername() == null ? "" : u.getUsername().toLowerCase(Locale.ROOT);
                if (!name.contains(query) && !username.contains(query)) continue;
            }
            filteredParts.add(allParts.get(i));
            filteredUsers.add(u);
        }
        res.count = filteredParts.size();
        int offset = Math.max(0, req.offset);
        int limit = req.limit <= 0 ? 200 : Math.min(req.limit, 200);
        int end = Math.min(filteredParts.size(), offset + limit);
        for (int i = offset; i < end; i++) {
            res.participants.add(filteredParts.get(i));
            addUser(res.users, filteredUsers.get(i), selfId);
        }
        addChat(res.chats, chat, selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        return res;
    }

    private static List<PrivateMessage> loadAllMessages(PrivateApiClient client, long chatId) throws Exception {
        ArrayList<PrivateMessage> all = new ArrayList<>();
        long beforeId = 0;
        for (int page = 0; page < 10; page++) {
            PrivateHistory history = client.getMessages(chatId, page == 0 ? null : beforeId, 100);
            if (history == null || history.getMessages() == null || history.getMessages().isEmpty()) break;
            List<PrivateMessage> list = history.getMessages();
            all.addAll(0, list);
            long minId = Long.MAX_VALUE;
            for (PrivateMessage m : list) {
                if (m.getId() > 0 && m.getId() < minId) minId = m.getId();
            }
            if (minId == Long.MAX_VALUE || minId <= 1 || !history.getHasMore() || beforeId == minId) break;
            beforeId = minId;
        }
        return all;
    }

    private static boolean matchesMediaFilter(TLRPC.MessagesFilter filter, PrivateMessage msg) {
        String type = msg.getType() == null ? "" : msg.getType().toLowerCase(Locale.ROOT);
        if (filter == null || filter instanceof TLRPC.TL_inputMessagesFilterEmpty) return true;
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideo) return "photo".equals(type) || "video".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotos) return "photo".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterVideo) return "video".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterGif) return "gif".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterDocument) return "file".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterPinned) return msg.getPinned();
        if (filter instanceof TLRPC.TL_inputMessagesFilterRoundVoice) return "voice".equals(type) || "video_note".equals(type);
        if (filter instanceof TLRPC.TL_inputMessagesFilterMusic) return "audio".equals(type) || "music".equals(type);
        return false;
    }

    private static TLRPC.messages_Messages searchMessages(PrivateApiClient client, TLRPC.TL_messages_search req, long selfId) throws Exception {
        long chatId = resolveChatId(client, req.peer);
        String query = req.q == null ? "" : req.q.trim().toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100));
        PrivateChat chat = chat(client, chatId);
        boolean isMediaFilter = req.filter != null && !(req.filter instanceof TLRPC.TL_inputMessagesFilterEmpty);
        if (query.isEmpty() && !isMediaFilter) {
            TLRPC.TL_messages_messages empty = new TLRPC.TL_messages_messages();
            addChat(empty.chats, chat, selfId);
            addUser(empty.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
            empty.count = 0;
            return empty;
        }
        List<PrivateMessage> all = loadAllMessages(client, chatId);
        ArrayList<PrivateMessage> matched = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0; i--) {
            PrivateMessage msg = all.get(i);
            if (msg == null || !matchesMediaFilter(req.filter, msg)) continue;
            if (!query.isEmpty()) {
                String text = msg.getText() == null ? "" : msg.getText().toLowerCase(Locale.ROOT);
                if (!text.contains(query)) continue;
            }
            matched.add(msg);
        }
        int startIndex = 0;
        if (req.offset_id > 0) {
            if (req.add_offset < 0) {
                // Telegram uses offset_id=min_id, add_offset=-count to load newer media around a jump target.
                ArrayList<PrivateMessage> newer = new ArrayList<>();
                for (PrivateMessage m : matched) {
                    if (m.getId() > req.offset_id) newer.add(m);
                }
                matched = newer;
            } else {
                while (startIndex < matched.size() && matched.get(startIndex).getId() >= req.offset_id) {
                    startIndex++;
                }
                startIndex += Math.max(0, req.add_offset);
            }
        } else if (req.add_offset > 0) {
            startIndex = req.add_offset;
        }
        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        for (int i = startIndex; i < matched.size() && res.messages.size() < limit; i++) {
            PrivateMessage msg = matched.get(i);
            res.messages.add(message(msg, chat, selfId));
            addUser(res.users, msg.getSender(), selfId);
        }
        addChat(res.chats, chat, selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        res.count = matched.size();
        return res;
    }

    private static org.telegram.tgnet.Vector<TLRPC.TL_messages_searchCounter> searchCounters(PrivateApiClient client, TLRPC.TL_messages_getSearchCounters req, long selfId) throws Exception {
        long chatId = resolveChatId(client, req.peer);
        List<PrivateMessage> all = loadAllMessages(client, chatId);
        org.telegram.tgnet.Vector<TLRPC.TL_messages_searchCounter> res =
                new org.telegram.tgnet.Vector<>(TLRPC.TL_messages_searchCounter::TLdeserialize);
        if (req.filters != null) {
            for (TLRPC.MessagesFilter filter : req.filters) {
                int count = 0;
                for (PrivateMessage msg : all) {
                    if (msg != null && matchesMediaFilter(filter, msg)) count++;
                }
                TLRPC.TL_messages_searchCounter counter = new TLRPC.TL_messages_searchCounter();
                counter.filter = filter;
                counter.count = count;
                counter.inexact = false;
                counter.flags = 0;
                res.objects.add(counter);
            }
        }
        return res;
    }

    private static TLRPC.TL_updates forwardMessages(PrivateApiClient client, TLRPC.TL_messages_forwardMessages req, long selfId) throws Exception {
        long toChatId = resolveChatId(client, req.to_peer);
        PrivateChat target = chat(client, toChatId);
        Long replyTo = replyToId(req.reply_to);
        long forwardTopicId = req.top_msg_id > 1 ? req.top_msg_id : (replyTopicId(req.reply_to) == null ? 0L : replyTopicId(req.reply_to));
        FileLog.d("MygramRouter forwardMessages to=" + toChatId + " count=" + (req.id == null ? 0 : req.id.size()));
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        int index = 0;
        long groupedId = 0L;
        if (req.id != null && req.id.size() > 1) {
            groupedId = System.currentTimeMillis() << 20 | (java.util.concurrent.ThreadLocalRandom.current().nextLong() & 0xfffffL);
            if (groupedId == 0) groupedId = 1L;
        }
        for (Integer id : req.id == null ? new ArrayList<Integer>() : req.id) {
            if (id == null) continue;
            PrivateMessage source = client.getMessage(id.longValue());
            if (source.getNoForwards()) {
                throw new PrivateApiException(403, MygramStrings.pick("该会话已禁止转发消息", "Forwarding is not allowed in this chat"));
            }
            PrivateChat sourceChat = chat(client, source.getChatId());
            if (sourceChat.getNoForwards()) {
                throw new PrivateApiException(403, MygramStrings.pick("该会话已禁止转发消息", "Forwarding is not allowed in this chat"));
            }
            long randomId = index < req.random_id.size() && req.random_id.get(index) != 0
                    ? req.random_id.get(index)
                    : (System.nanoTime() ^ (id.longValue() * 31L));
            index++;
            String clientMsgId = Long.toUnsignedString(randomId);
            rememberSend(clientMsgId);
            String text = source.getText() == null ? "" : source.getText();
            Long mediaId = source.getMedia() != null && source.getMedia().getId() > 0 ? source.getMedia().getId() : null;
            Long videoMediaId = source.getVideoMediaId() != null && source.getVideoMediaId() > 0 ? source.getVideoMediaId() : null;
            // Re-encrypt for the target chat; the server derives and verifies the attribution from the source message.
            PrivateMessage sent = client.forwardMessage(toChatId, source.getId(), text, mediaId, videoMediaId, clientMsgId, replyTo,
                    groupedId != 0L ? groupedId : null, req.silent, req.schedule_date, forwardTopicId);
            TLRPC.Message tl = message(sent, target, selfId);
            tl.random_id = randomId;
            res.updates.add(messageIdUpdate(randomId, sent.getId()));
            res.updates.add(newMessageUpdate(target, tl));
            addChat(res.chats, target, selfId);
            addChat(res.chats, sourceChat, selfId);
            addUser(res.users, sent.getSender(), selfId);
            addUser(res.users, source.getSender(), selfId);
        }
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        res.date = (int) (System.currentTimeMillis() / 1000);
        return res;
    }

    private static Long replyToId(TLRPC.InputReplyTo reply) {
        if (reply instanceof TLRPC.TL_inputReplyToMessage) {
            int id = ((TLRPC.TL_inputReplyToMessage) reply).reply_to_msg_id;
            return id > 0 ? (long) id : null;
        }
        return null;
    }

    private static Long replyTopicId(TLRPC.InputReplyTo reply) {
        if (reply instanceof TLRPC.TL_inputReplyToMessage) {
            int top = ((TLRPC.TL_inputReplyToMessage) reply).top_msg_id;
            return top > 1 ? Long.valueOf(top) : null;
        }
        return null;
    }

    private static byte[] bufferBytes(NativeByteBuffer buffer) {
        if (buffer == null || buffer.buffer == null) return new byte[0];
        buffer.buffer.position(0);
        int size = buffer.buffer.limit();
        if (size < 0) size = 0;
        byte[] data = new byte[size];
        if (size > 0) buffer.buffer.get(data, 0, size);
        buffer.buffer.position(0);
        return data;
    }

    private static void storeUploadPart(long fileId, int part, byte[] data) {
        ConcurrentHashMap<Integer, byte[]> parts = UPLOAD_PARTS.get(fileId);
        if (parts == null) {
            parts = new ConcurrentHashMap<>();
            UPLOAD_PARTS.put(fileId, parts);
        }
        parts.put(part, data);
    }

    private static byte[] assembleUpload(TLRPC.InputFile file) throws Exception {
        if (file == null || file.id == 0) {
            throw new PrivateApiException(400, MygramStrings.pick("缺少上传文件", "Missing uploaded file"));
        }
        ConcurrentHashMap<Integer, byte[]> parts = UPLOAD_PARTS.remove(file.id);
        if (parts == null || parts.isEmpty()) {
            throw new PrivateApiException(400, MygramStrings.pick("上传数据尚未就绪", "Upload data is not ready"));
        }
        int total = file.parts > 0 ? file.parts : parts.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < total; i++) {
            byte[] chunk = parts.get(i);
            if (chunk == null) {
                throw new PrivateApiException(400, MygramStrings.pick("上传分片不完整", "Upload parts are incomplete"));
            }
            out.write(chunk, 0, chunk.length);
        }
        return out.toByteArray();
    }

    private static final class UploadedMedia {
        final PrivateMedia media;
        final String type;
        final long videoMediaId;

        UploadedMedia(PrivateMedia media, String type) {
            this(media, type, 0L);
        }

        UploadedMedia(PrivateMedia media, String type, long videoMediaId) {
            this.media = media;
            this.type = type;
            this.videoMediaId = videoMediaId;
        }
    }

    private static PrivateMedia uploadInputFile(PrivateApiClient client, TLRPC.InputFile file, String mime, String fallbackName, boolean decodeImage) throws Exception {
        return uploadInputFile(client, file, mime, fallbackName, decodeImage, 0, 0, 0);
    }

    private static PrivateMedia uploadInputFile(PrivateApiClient client, TLRPC.InputFile file, String mime, String fallbackName, boolean decodeImage, int duration) throws Exception {
        return uploadInputFile(client, file, mime, fallbackName, decodeImage, duration, 0, 0);
    }

    private static PrivateMedia uploadInputFile(PrivateApiClient client, TLRPC.InputFile file, String mime, String fallbackName, boolean decodeImage, int duration, int width, int height) throws Exception {
        return uploadInputFile(client, file, mime, fallbackName, decodeImage, duration, width, height, true);
    }

    private static PrivateMedia uploadInputFile(PrivateApiClient client, TLRPC.InputFile file, String mime, String fallbackName, boolean decodeImage, int duration, int width, int height, boolean encrypt) throws Exception {
        byte[] bytes = assembleUpload(file);
        String name = file.name == null || file.name.isEmpty() ? fallbackName : file.name;
        if (mime == null || mime.isEmpty()) mime = guessMime(name, "");
        boolean wantBounds = decodeImage || (width <= 0 && height <= 0 && mime != null && mime.startsWith("image/"));
        if (wantBounds) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    width = opts.outWidth;
                    height = opts.outHeight;
                }
            } catch (Throwable ignore) {
            }
        }
        FileLog.d("MygramRouter upload name=" + name + " mime=" + mime + " bytes=" + bytes.length + " dim=" + width + "x" + height + " dur=" + duration);
        PrivateMedia media = client.uploadMedia(bytes, mime, name, width, height, duration, encrypt);
        if (media != null && media.getId() > 0 && bytes.length <= 4 * 1024 * 1024) {
            if (MEDIA_BYTES.size() > 40) MEDIA_BYTES.clear();
            MEDIA_BYTES.put(media.getId(), bytes);
        }
        return media;
    }

    private static String guessMime(String name, String fallback) {
        String lower = name == null ? "" : name.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".wav")) return "audio/wav";
        return fallback == null || fallback.isEmpty() ? "application/octet-stream" : fallback;
    }

    private static String documentType(TLRPC.TL_inputMediaUploadedDocument media) {
        boolean animated = false;
        boolean video = false;
        boolean round = false;
        boolean voice = false;
        if (media.attributes != null) {
            for (TLRPC.DocumentAttribute attr : media.attributes) {
                if (attr instanceof TLRPC.TL_documentAttributeAnimated) {
                    animated = true;
                } else if (attr instanceof TLRPC.TL_documentAttributeAudio && attr.voice) {
                    voice = true;
                } else if (attr instanceof TLRPC.TL_documentAttributeVideo) {
                    video = true;
                    if (attr.round_message) round = true;
                }
            }
        }
        if (animated && !round) return "gif";
        if (voice) return "voice";
        if (video) return round ? "video_note" : "video";
        return "file";
    }

    private static UploadedMedia uploadInputMedia(PrivateApiClient client, TLRPC.InputMedia input) throws Exception {
        if (input instanceof TLRPC.TL_inputMediaUploadedPhoto) {
            TLRPC.TL_inputMediaUploadedPhoto photo = (TLRPC.TL_inputMediaUploadedPhoto) input;
            String filename = photo.file != null && photo.file.name != null && !photo.file.name.isEmpty() ? photo.file.name : "photo.jpg";
            String mime = guessMime(filename, "image/jpeg");
            PrivateMedia uploaded = uploadInputFile(client, photo.file, mime, filename, true, 0, 0, 0);
            if (uploaded != null && uploaded.getId() > 0) UPLOADED_TYPES.put(uploaded.getId(), "photo");
            long videoMediaId = 0L;
            if (photo.live_photo && photo.video != null && photo.video.id > 0) {
                videoMediaId = photo.video.id;
            }
            return new UploadedMedia(uploaded, "photo", videoMediaId);
        }
        if (input instanceof TLRPC.TL_inputMediaUploadedDocument) {
            TLRPC.TL_inputMediaUploadedDocument doc = (TLRPC.TL_inputMediaUploadedDocument) input;
            String type = documentType(doc);
            String filename = doc.file != null && doc.file.name != null && !doc.file.name.isEmpty() ? doc.file.name : null;
            String mime = doc.mime_type == null || doc.mime_type.isEmpty() ? guessMime(filename, "application/octet-stream") : doc.mime_type;
            if (filename == null || filename.isEmpty()) {
                if ("video".equals(type)) filename = "video.mp4";
                else if ("video_note".equals(type)) filename = "video_note.mp4";
                else if ("voice".equals(type)) filename = "voice.ogg";
                else if ("gif".equals(type)) filename = "video/mp4".equals(mime) ? "animation.mp4" : "animation.gif";
                else filename = "file.bin";
            }
            int duration = 0, width = 0, height = 0;
            if (doc.attributes != null) {
                for (TLRPC.DocumentAttribute attr : doc.attributes) {
                    if (attr instanceof TLRPC.TL_documentAttributeAudio && duration == 0) {
                        duration = (int) ((TLRPC.TL_documentAttributeAudio) attr).duration;
                    } else if (attr instanceof TLRPC.TL_documentAttributeVideo) {
                        TLRPC.TL_documentAttributeVideo v = (TLRPC.TL_documentAttributeVideo) attr;
                        duration = (int) v.duration;
                        width = v.w;
                        height = v.h;
                    } else if (attr instanceof TLRPC.TL_documentAttributeImageSize) {
                        if (width <= 0) width = attr.w;
                        if (height <= 0) height = attr.h;
                    }
                }
            }
            PrivateMedia uploaded = uploadInputFile(client, doc.file, mime, filename, false, duration, width, height);
            if (uploaded != null && uploaded.getId() > 0) UPLOADED_TYPES.put(uploaded.getId(), type);
            return new UploadedMedia(uploaded, type);
        }
        if (input instanceof TLRPC.TL_inputMediaPhoto) {
            TLRPC.TL_inputMediaPhoto photo = (TLRPC.TL_inputMediaPhoto) input;
            long mediaId = photo.id != null ? photo.id.id : 0;
            if (mediaId <= 0) throw new PrivateApiException(400, MygramStrings.pick("缺少媒体", "Missing media"));
            String storedType = UPLOADED_TYPES.get(mediaId);
            return new UploadedMedia(new PrivateMedia(mediaId, "photo.jpg", "image/jpeg", 0, "", 0, 0, 0), storedType == null ? "photo" : storedType);
        }
        if (input instanceof TLRPC.TL_inputMediaDocument) {
            TLRPC.TL_inputMediaDocument doc = (TLRPC.TL_inputMediaDocument) input;
            long mediaId = doc.id != null ? doc.id.id : 0;
            if (mediaId <= 0) throw new PrivateApiException(400, MygramStrings.pick("缺少媒体", "Missing media"));
            String storedType = UPLOADED_TYPES.get(mediaId);
            return new UploadedMedia(new PrivateMedia(mediaId, "", "", 0, "", 0, 0, 0), storedType == null ? "file" : storedType);
        }
        throw new PrivateApiException(501, "MYGRAM_UNSUPPORTED_MEDIA: " + (input == null ? "null" : input.getClass().getSimpleName()));
    }

    private static PrivateMessage sendSingleMedia(PrivateApiClient client, PrivateChat chat, TLRPC.InputMedia input, String caption, long randomId, Long replyTo, long groupedId, boolean silent, long scheduleDate, long topicId) throws Exception {
        UploadedMedia uploaded = uploadInputMedia(client, input);
        if (uploaded == null || uploaded.media == null || uploaded.media.getId() <= 0) {
            throw new PrivateApiException(500, MygramStrings.pick("媒体上传失败", "Media upload failed"));
        }
        String clientMsgId = Long.toUnsignedString(randomId);
        rememberSend(clientMsgId);
        return client.sendMediaMessage(chat.getId(), uploaded.media.getId(), uploaded.type, caption == null ? "" : caption, clientMsgId, replyTo, groupedId == 0L ? null : groupedId, uploaded.videoMediaId > 0L ? uploaded.videoMediaId : null, silent, scheduleDate, topicId);
    }

    private static TL_update.TL_updateMessageID messageIdUpdate(long randomId, long messageId) {
        TL_update.TL_updateMessageID update = new TL_update.TL_updateMessageID();
        update.random_id = randomId;
        update.id = (int) messageId;
        return update;
    }

    /**
     * Rebuilds the user's missed durable updates from the server PTS log and
     * returns Telegram's native difference response to updates.getDifference().
     */
    private static TLRPC.updates_Difference syncDifference(int account, PrivateApiClient client,
                                                           TLRPC.TL_updates_getDifference request, long selfId) throws Exception {
        Gson gson = new Gson();
        PrivateSyncDifference diff = client.getSyncDifference(request.pts, 200);
        LinkedHashMap<Long, PrivateChat> chatsById = new LinkedHashMap<>();
        for (PrivateChat item : client.listChats()) {
            if (item != null) {
                rememberChat(item);
                chatsById.put(item.getId(), item);
            }
        }
        ArrayList<TLRPC.Update> updates = new ArrayList<>();
        ArrayList<TLRPC.User> users = new ArrayList<>();
        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        PrivateUser self = PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext);
        boolean needResync = false;
        List<PrivateSyncEvent> events = diff.getEvents();
        if (events != null) {
            for (PrivateSyncEvent event : events) {
                if (event == null || event.getData() == null) {
                    continue;
                }
                String type = event.getType();
                int pts = event.getPts();
                JsonObject data = event.getData();
                if ("message.new".equals(type) || "message.edit".equals(type)) {
                    if (!data.has("chatId") || !data.has("message") || data.get("message").isJsonNull()) {
                        continue;
                    }
                    PrivateChat chat = chatsById.get(data.get("chatId").getAsLong());
                    if (chat == null) {
                        needResync = true;
                        continue;
                    }
                    PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
                    if (source == null) {
                        continue;
                    }
                    TLRPC.Message tl = message(source, chat, selfId);
                    if ("message.new".equals(type)) {
                        if ("dm".equals(chat.getKind())) {
                            TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
                            update.message = tl;
                            update.pts = pts;
                            update.pts_count = 1;
                            updates.add(update);
                        } else {
                            TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
                            update.message = tl;
                            update.pts = pts;
                            update.pts_count = 1;
                            updates.add(update);
                        }
                    } else if ("dm".equals(chat.getKind())) {
                        TL_update.TL_updateEditMessage update = new TL_update.TL_updateEditMessage();
                        update.message = tl;
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    } else {
                        TL_update.TL_updateEditChannelMessage update = new TL_update.TL_updateEditChannelMessage();
                        update.message = tl;
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    }
                    addUser(users, source.getSender(), selfId);
                    addUser(users, self, selfId);
                    addChat(chats, chat, selfId);
                    addUser(users, chat.getPeer(), selfId);
                } else if ("message.delete".equals(type)) {
                    if (!data.has("chatId") || !data.has("messageId")) {
                        continue;
                    }
                    long chatId = data.get("chatId").getAsLong();
                    int messageId = data.get("messageId").getAsInt();
                    PrivateChat chat = chatsById.get(chatId);
                    if (chat != null && !"dm".equals(chat.getKind())) {
                        TL_update.TL_updateDeleteChannelMessages update = new TL_update.TL_updateDeleteChannelMessages();
                        update.channel_id = chatId;
                        update.messages.add(messageId);
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                        addChat(chats, chat, selfId);
                        addUser(users, chat.getPeer(), selfId);
                    } else {
                        TL_update.TL_updateDeleteMessages update = new TL_update.TL_updateDeleteMessages();
                        update.messages.add(messageId);
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                        if (chat != null) {
                            addChat(chats, chat, selfId);
                        }
                    }
                } else if ("message.reactions".equals(type)) {
                    if (!data.has("chatId") || !data.has("message") || data.get("message").isJsonNull()) {
                        continue;
                    }
                    PrivateChat chat = chatsById.get(data.get("chatId").getAsLong());
                    PrivateMessage source = gson.fromJson(data.get("message"), PrivateMessage.class);
                    if (chat == null || source == null) {
                        needResync = true;
                        continue;
                    }
                    TLRPC.Message tl = message(source, chat, selfId);
                    TL_update.TL_updateMessageReactions update = new TL_update.TL_updateMessageReactions();
                    update.peer = peer(chat);
                    update.msg_id = (int) source.getId();
                    update.reactions = tl.reactions != null ? (TLRPC.TL_messageReactions) tl.reactions : emptyReactions();
                    update.updateUnreadState = false;
                    updates.add(update);
                    addUser(users, source.getSender(), selfId);
                    addUser(users, self, selfId);
                    addChat(chats, chat, selfId);
                } else if ("message.pin".equals(type)) {
                    if (!data.has("chatId") || !data.has("messageId") || !data.has("pinned")) {
                        continue;
                    }
                    PrivateChat chat = chatsById.get(data.get("chatId").getAsLong());
                    if (chat == null) {
                        needResync = true;
                        continue;
                    }
                    int messageId = data.get("messageId").getAsInt();
                    boolean pinned = data.get("pinned").getAsBoolean();
                    if ("dm".equals(chat.getKind())) {
                        TL_update.TL_updatePinnedMessages update = new TL_update.TL_updatePinnedMessages();
                        update.pinned = pinned;
                        update.peer = peer(chat);
                        update.messages.add(messageId);
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    } else {
                        TL_update.TL_updatePinnedChannelMessages update = new TL_update.TL_updatePinnedChannelMessages();
                        update.pinned = pinned;
                        update.channel_id = chat.getId();
                        update.messages.add(messageId);
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    }
                    addChat(chats, chat, selfId);
                } else if ("read.update".equals(type)) {
                    if (!data.has("chatId") || !data.has("lastReadId")) {
                        continue;
                    }
                    PrivateChat chat = chatsById.get(data.get("chatId").getAsLong());
                    if (chat == null) {
                        needResync = true;
                        continue;
                    }
                    long userId = data.has("userId") && !data.get("userId").isJsonNull()
                            ? data.get("userId").getAsLong() : 0L;
                    int lastReadId = data.get("lastReadId").getAsInt();
                    if (!"dm".equals(chat.getKind())) {
                        if (userId == selfId) {
                            TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();
                            update.channel_id = chat.getId();
                            update.max_id = lastReadId;
                            update.still_unread_count = 0;
                            update.pts = pts;
                            updates.add(update);
                        } else {
                            TL_update.TL_updateReadChannelOutbox update = new TL_update.TL_updateReadChannelOutbox();
                            update.channel_id = chat.getId();
                            update.max_id = lastReadId;
                            updates.add(update);
                        }
                    } else if (userId == selfId) {
                        TL_update.TL_updateReadHistoryInbox update = new TL_update.TL_updateReadHistoryInbox();
                        update.peer = peer(chat);
                        update.max_id = lastReadId;
                        update.still_unread_count = 0;
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    } else {
                        TL_update.TL_updateReadHistoryOutbox update = new TL_update.TL_updateReadHistoryOutbox();
                        update.peer = peer(chat);
                        update.max_id = lastReadId;
                        update.pts = pts;
                        update.pts_count = 1;
                        updates.add(update);
                    }
                    addChat(chats, chat, selfId);
                } else if ("joinRequest.update".equals(type)) {
                    if (!data.has("chatId")) {
                        continue;
                    }
                    long chatId = data.get("chatId").getAsLong();
                    try {
                        PrivateChatDetail detail = client.getChatDetail(chatId);
                        List<PrivateJoinRequest> requests = detail.getJoinRequests();
                        ArrayList<Long> recent = new ArrayList<>();
                        int pending = 0;
                        if (requests != null) {
                            pending = requests.size();
                            for (PrivateJoinRequest item : requests) {
                                if (item != null && item.getUser() != null) {
                                    recent.add(item.getUser().getId());
                                    addUser(users, item.getUser(), selfId);
                                }
                            }
                        }
                        TL_update.TL_updatePendingJoinRequests update = new TL_update.TL_updatePendingJoinRequests();
                        TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                        peer.channel_id = chatId;
                        update.peer = peer;
                        update.requests_pending = pending;
                        update.recent_requesters = recent;
                        updates.add(update);
                    } catch (Throwable ignored) {
                        // The user may have lost admin access since this event was
                        // logged. The current dialog list is authoritative.
                    }
                    needResync = true;
                } else if ("chat.new".equals(type) || "chat.update".equals(type)) {
                    if (data.has("chat") && data.get("chat").isJsonObject()) {
                        PrivateChat chat = gson.fromJson(data.get("chat"), PrivateChat.class);
                        if (chat != null) {
                            addChat(chats, chat, selfId);
                            addUser(users, chat.getPeer(), selfId);
                            addUser(users, self, selfId);
                        }
                    }
                    needResync = true;
                } else {
                    // Chat removal/membership changes do not have a suitable
                    // Telegram update; refresh dialogs after the difference state
                    // has been persisted.
                    needResync = true;
                }
            }
        }
        int current = diff.getPts();
        int next = Math.max(request.pts, diff.getNextPts());
        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.pts = diff.getHasMore() ? next : current;
        state.date = (int) diff.getDate();
        state.qts = 0;
        state.seq = 1;
        state.unread_count = 0;
        TLRPC.updates_Difference res;
        if (diff.getHasMore()) {
            TLRPC.TL_updates_differenceSlice slice = new TLRPC.TL_updates_differenceSlice();
            slice.intermediate_state = state;
            res = slice;
        } else {
            TLRPC.TL_updates_difference full = new TLRPC.TL_updates_difference();
            full.state = state;
            res = full;
        }
        res.new_messages = new ArrayList<>();
        res.new_encrypted_messages = new ArrayList<>();
        res.other_updates = updates;
        res.chats = chats;
        res.users = users;
        if (needResync) {
            MygramRealtime.onDifferenceResync(account);
        }
        return res;
    }

    private static TLRPC.messages_Messages getForumReplies(PrivateApiClient client, TLRPC.TL_messages_getReplies req, long selfId) throws Exception {
        long chatId = resolveChatId(client, req.peer);
        int pageLimit = Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100));
        PrivateRepliesResult page = client.getReplies(chatId, req.msg_id, req.offset_id, req.add_offset, pageLimit);
        PrivateChat chat = chat(client, chatId);
        List<PrivateMessage> messages = page.getMessages() == null ? new ArrayList<>() : page.getMessages();
        TLRPC.messages_Messages res = page.getHasMore() ? new TLRPC.TL_messages_messagesSlice() : new TLRPC.TL_messages_messages();
        res.count = (int) Math.min(Integer.MAX_VALUE, page.getTotal() > 0 ? page.getTotal() : messages.size());
        for (int i = messages.size() - 1; i >= 0; i--) {
            PrivateMessage pm = messages.get(i);
            res.messages.add(message(pm, chat, selfId));
            addUser(res.users, pm.getSender(), selfId);
        }
        addChat(res.chats, chat, selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        return res;
    }

    private static TLRPC.TL_forumTopic forumTopicTl(PrivateForumTopic source, PrivateChat chat, long selfId) {
        TLRPC.TL_forumTopic topic = new TLRPC.TL_forumTopic();
        topic.id = (int) source.getId();
        topic.date = (int) (source.getCreatedAt() / 1000);
        topic.title = source.getTitle() == null ? "" : source.getTitle();
        topic.icon_color = (int) source.getIconColor();
        if (source.getIconEmojiId() > 0) {
            topic.icon_emoji_id = source.getIconEmojiId();
            topic.flags |= 1;
        }
        topic.top_message = (int) source.getTopMessageId();
        topic.read_inbox_max_id = topic.top_message;
        topic.read_outbox_max_id = topic.top_message;
        topic.unread_count = 0;
        topic.peer = peer(chat);
        topic.from_id = peerUserTl(source.getCreatorId());
        topic.notify_settings = new TLRPC.TL_peerNotifySettings();
        topic.my = source.getCreatorId() == selfId;
        topic.closed = source.getClosed();
        topic.pinned = source.getPinned();
        topic.isShort = source.isShort();
        topic.hidden = source.getHidden();
        if (topic.my) topic.flags |= 1;
        if (topic.closed) topic.flags |= 2;
        if (topic.pinned) topic.flags |= 4;
        if (topic.isShort) topic.flags |= 16;
        if (topic.hidden) topic.flags |= 32;
        topic.pinnedOrder = source.getPinnedOrder();
        return topic;
    }

    private static TLRPC.TL_messages_forumTopics forumTopicsResult(PrivateForumTopicsResult result, PrivateApiClient client, long chatId, long selfId) throws Exception {
        PrivateChat chat = chat(client, chatId);
        TLRPC.TL_messages_forumTopics res = new TLRPC.TL_messages_forumTopics();
        res.count = result.getCount() > 0 ? result.getCount() : (result.getTopics() == null ? 0 : result.getTopics().size());
        res.top_icons = new ArrayList<>();
        res.pts = 0;
        if (result.getTopics() != null) {
            for (PrivateForumTopic topic : result.getTopics()) {
                res.topics.add(forumTopicTl(topic, chat, selfId));
                if (topic.getCreatorId() > 0) {
                    try { addUser(res.users, client.getUser(topic.getCreatorId()), selfId); } catch (Exception ignored) {}
                }
            }
        }
        if (result.getMessages() != null) {
            for (PrivateMessage pm : result.getMessages()) {
                res.messages.add(message(pm, chat, selfId));
                addUser(res.users, pm.getSender(), selfId);
            }
        }
        addChat(res.chats, chat, selfId);
        if (chat.getPeer() != null) addUser(res.users, chat.getPeer(), selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        return res;
    }

    private static TLRPC.TL_updates forumTopicUpdates(PrivateForumTopicResult result, PrivateChat chat, long selfId, long randomId) throws Exception {
        TLRPC.TL_updates res = new TLRPC.TL_updates();
        PrivateMessage pm = result.getMessage();
        if (pm != null) {
            TLRPC.Message tl = message(pm, chat, selfId);
            if (randomId != 0) {
                tl.random_id = randomId;
                res.updates.add(messageIdUpdate(randomId, pm.getId()));
            }
            res.updates.add(newMessageUpdate(chat, tl));
            addUser(res.users, pm.getSender(), selfId);
        }
        addChat(res.chats, chat, selfId);
        addUser(res.users, PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext), selfId);
        res.date = (int) (System.currentTimeMillis() / 1000);
        return res;
    }

    private static TLRPC.Update newMessageUpdate(PrivateChat chat, TLRPC.Message message) {
        int pts = message.id;
        if (!"dm".equals(chat.getKind())) {
            TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
            update.message = message;
            update.pts = pts;
            update.pts_count = 1;
            return update;
        }
        TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
        update.message = message;
        update.pts = pts;
        update.pts_count = 1;
        return update;
    }

    private static TLRPC.TL_photos_photo photosPhoto(PrivateUser user, PrivateMedia media, long selfId) {
        TLRPC.TL_photos_photo res = new TLRPC.TL_photos_photo();
        long mediaId = media != null ? media.getId() : (user.getAvatarMediaId() == null ? 0 : user.getAvatarMediaId());
        int w = media != null && media.getWidth() > 0 ? (int) media.getWidth() : 640;
        int h = media != null && media.getHeight() > 0 ? (int) media.getHeight() : 640;
        long size = media != null ? media.getSize() : 0;
        res.photo = photoTl(mediaId, w, h, size);
        res.users.add(user(user, selfId));
        return res;
    }

    private static TLRPC.TL_fileLocationToBeDeprecated fileLocation(long mediaId, int localId) {
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.dc_id = 2;
        location.volume_id = -mediaId;
        location.local_id = localId;
        location.secret = 0;
        location.file_reference = new byte[0];
        return location;
    }

    private static TLRPC.TL_photo photoTl(long mediaId, int width, int height, long size) {
        return photoTl(mediaId, width, height, size, null);
    }

    private static TLRPC.TL_photo photoTl(long mediaId, int width, int height, long size, PrivateMedia videoMedia) {
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = mediaId;
        photo.access_hash = 0;
        photo.file_reference = new byte[0];
        photo.date = (int) (System.currentTimeMillis() / 1000);
        photo.dc_id = 2;
        int w = width > 0 ? width : 1280;
        int h = height > 0 ? height : 1280;
        int maxSide = Math.max(w, h);
        int fullSize = (int) Math.min(Math.max(size, 0), Integer.MAX_VALUE);
        int smallW = w;
        int smallH = h;
        if (maxSide > 90) {
            float scale = 90f / maxSide;
            smallW = Math.max(1, Math.round(w * scale));
            smallH = Math.max(1, Math.round(h * scale));
        }
        TLRPC.TL_photoSize small = new TLRPC.TL_photoSize();
        small.type = "s";
        small.w = smallW;
        small.h = smallH;
        small.size = fullSize;
        small.location = fileLocation(mediaId, 'w');
        photo.sizes.add(small);
        String bigType;
        int bigLocalId;
        if (maxSide > 1280) {
            // 1280px intermediate size so non-HD resend picks this instead of falling back to the 90px thumb.
            int midW = Math.max(1, Math.round(w * (1280f / maxSide)));
            int midH = Math.max(1, Math.round(h * (1280f / maxSide)));
            TLRPC.TL_photoSize mid = new TLRPC.TL_photoSize();
            mid.type = "y";
            mid.w = midW;
            mid.h = midH;
            mid.size = fullSize;
            mid.location = fileLocation(mediaId, 'w');
            photo.sizes.add(mid);
            bigType = "w";
            bigLocalId = 'w';
        } else if (maxSide > 800) {
            bigType = "y";
            bigLocalId = 'y';
        } else {
            bigType = "x";
            bigLocalId = 'x';
        }
        TLRPC.TL_photoSize big = new TLRPC.TL_photoSize();
        big.type = bigType;
        big.w = w;
        big.h = h;
        big.size = fullSize;
        big.location = fileLocation(mediaId, bigLocalId);
        photo.sizes.add(big);
        if (videoMedia != null && videoMedia.getId() > 0L) {
            rememberLiveVideo(mediaId, videoMedia.getId());
            TLRPC.TL_videoSize vs = new TLRPC.TL_videoSize();
            vs.type = "v";
            vs.w = videoMedia.getWidth() > 0 ? (int) videoMedia.getWidth() : w;
            vs.h = videoMedia.getHeight() > 0 ? (int) videoMedia.getHeight() : h;
            vs.size = (int) Math.min(Math.max(videoMedia.getSize(), 0), Integer.MAX_VALUE);
            // Telegram serializes VideoSize without its location: after reloading from the local DB
            // the client rebuilds volume_id=-photo.id, local_id='v'. Keep the cover photo id here and
            // resolve it to the uploaded mp4 media id in getFile().
            vs.location = fileLocation(mediaId, 'v');
            photo.video_sizes.add(vs);
            photo.flags |= 2;
        }
        return photo;
    }

    private static TLRPC.TL_stickerSet stickerSetTl(PrivateStickerSet source) {
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = source.getId();
        set.access_hash = 0;
        set.title = source.getTitle() == null ? "" : source.getTitle();
        set.short_name = source.getShort_name() == null ? "" : source.getShort_name();
        set.count = source.getCount();
        set.hash = (int) source.getHash();
        if (source.getInstalled()) {
            set.installed_date = (int) (System.currentTimeMillis() / 1000);
            set.flags |= 1;
        }
        return set;
    }

    private static long resolveStickerSetId(PrivateApiClient client, TLRPC.InputStickerSet input) {
        if (input instanceof TLRPC.TL_inputStickerSetID) return ((TLRPC.TL_inputStickerSetID) input).id;
        if (input instanceof TLRPC.TL_inputStickerSetShortName) {
            String wanted = ((TLRPC.TL_inputStickerSetShortName) input).short_name;
            if (wanted == null || wanted.isEmpty()) return 0;
            try {
                for (PrivateStickerSet set : client.listStickerSets(wanted)) {
                    if (wanted.equalsIgnoreCase(set.getShort_name())) return set.getId();
                }
            } catch (Throwable ignored) { }
        }
        return 0;
    }

    private static TLRPC.TL_document stickerDocumentTl(PrivateMedia media, PrivateStickerSet set, String emoticon, int index) {
        TLRPC.TL_document doc = documentTl(media, "file");
        TLRPC.TL_documentAttributeSticker attr = new TLRPC.TL_documentAttributeSticker();
        attr.alt = emoticon == null || emoticon.isEmpty() ? "🙂" : emoticon;
        TLRPC.TL_inputStickerSetID ref = new TLRPC.TL_inputStickerSetID();
        ref.id = set.getId();
        ref.access_hash = 0;
        attr.stickerset = ref;
        doc.attributes.add(attr);
        return doc;
    }

    private static TLRPC.TL_stickerSetCovered stickerSetCoveredTl(PrivateStickerSet source) {
        TLRPC.TL_stickerSetCovered covered = new TLRPC.TL_stickerSetCovered();
        covered.set = stickerSetTl(source);
        PrivateStickerItem first = source.getItems().isEmpty() ? null : source.getItems().get(0);
        covered.cover = first == null ? new TLRPC.TL_documentEmpty() : stickerDocumentTl(first.getMedia(), source, first.getEmoticon(), 0);
        return covered;
    }

    private static TLRPC.TL_messages_stickerSet emptyStickerSetTl() {
        TLRPC.TL_messages_stickerSet res = new TLRPC.TL_messages_stickerSet();
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = 1;
        set.access_hash = 0;
        set.title = "Mygram";
        set.short_name = "mygram_empty";
        set.count = 0;
        set.hash = 1;
        res.set = set;
        return res;
    }

    private static TLRPC.TL_messages_stickerSet stickerSetMessageTl(PrivateStickerSet source) {
        TLRPC.TL_messages_stickerSet res = new TLRPC.TL_messages_stickerSet();
        res.set = stickerSetTl(source);
        java.util.LinkedHashMap<String, TLRPC.TL_stickerPack> packs = new java.util.LinkedHashMap<>();
        for (int i = 0; i < source.getItems().size(); i++) {
            PrivateStickerItem item = source.getItems().get(i);
            String alt = item.getEmoticon() == null || item.getEmoticon().isEmpty() ? "🙂" : item.getEmoticon();
            TLRPC.TL_stickerPack pack = packs.get(alt);
            if (pack == null) {
                pack = new TLRPC.TL_stickerPack();
                pack.emoticon = alt;
                packs.put(alt, pack);
            }
            pack.documents.add(item.getMedia().getId());
            res.documents.add(stickerDocumentTl(item.getMedia(), source, alt, i));
        }
        res.packs.addAll(packs.values());
        return res;
    }

    private static TLRPC.TL_messages_stickerSet stickerSetResponse(PrivateApiClient client, TLRPC.InputStickerSet input) {
        long setId = resolveStickerSetId(client, input);
        if (setId <= 0) return emptyStickerSetTl();
        try {
            return stickerSetMessageTl(client.getStickerSet(setId));
        } catch (Throwable e) {
            return emptyStickerSetTl();
        }
    }

    private static long stickerSetIdForDocument(PrivateApiClient client, long mediaId) {
        if (mediaId <= 0) return 0;
        for (PrivateStickerSet summary : client.listStickerSets("")) {
            try {
                PrivateStickerSet detail = client.getStickerSet(summary.getId());
                for (PrivateStickerItem item : detail.getItems()) {
                    if (item.getMedia().getId() == mediaId) return summary.getId();
                }
            } catch (Throwable ignored) { }
        }
        return 0;
    }

    private static TLRPC.TL_document documentTl(PrivateMedia media, String type) {
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = media.getId();
        doc.access_hash = 0;
        doc.file_reference = new byte[0];
        doc.date = (int) (System.currentTimeMillis() / 1000);
        String mime = media.getMime() == null || media.getMime().isEmpty() ? "application/octet-stream" : media.getMime();
        doc.mime_type = mime;
        doc.size = Math.max(media.getSize(), 0);
        doc.dc_id = 2;
        boolean isGif = "gif".equals(type) || (("file".equals(type) || type == null || type.isEmpty()) && "image/gif".equals(mime));
        String filename = media.getFilename();
        if (filename == null || filename.isEmpty()) {
            if ("video".equals(type)) filename = "video.mp4";
            else if ("voice".equals(type)) filename = "voice.ogg";
            else if ("video_note".equals(type)) filename = "video_note.mp4";
            else if (isGif) filename = "video/mp4".equals(mime) ? "animation.mp4" : "animation.gif";
            else filename = "file.bin";
        }
        TLRPC.TL_documentAttributeFilename nameAttr = new TLRPC.TL_documentAttributeFilename();
        nameAttr.file_name = filename;
        doc.attributes.add(nameAttr);
        int duration = media.getDuration() > 0 ? (int) media.getDuration() : 0;
        if (isGif) {
            if ("video/mp4".equals(mime) || "video/webm".equals(mime)) {
                TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
                video.w = media.getWidth() > 0 ? (int) media.getWidth() : 1280;
                video.h = media.getHeight() > 0 ? (int) media.getHeight() : 720;
                video.duration = duration;
                video.supports_streaming = true;
                video.flags |= 2;
                doc.attributes.add(video);
            } else if (media.getWidth() > 0 && media.getHeight() > 0) {
                TLRPC.TL_documentAttributeImageSize size = new TLRPC.TL_documentAttributeImageSize();
                size.w = (int) media.getWidth();
                size.h = (int) media.getHeight();
                doc.attributes.add(size);
            }
            doc.attributes.add(new TLRPC.TL_documentAttributeAnimated());
        } else if ("video".equals(type) || "video_note".equals(type)) {
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.w = media.getWidth() > 0 ? (int) media.getWidth() : 1280;
            video.h = media.getHeight() > 0 ? (int) media.getHeight() : 720;
            video.duration = duration;
            video.supports_streaming = true;
            video.round_message = "video_note".equals(type);
            if (video.round_message) video.flags |= 1;
            if (video.supports_streaming) video.flags |= 2;
            doc.attributes.add(video);
        } else if ("voice".equals(type)) {
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.voice = true;
            audio.flags |= 1024;
            audio.duration = duration;
            doc.attributes.add(audio);
        }
        return doc;
    }

    private static void fillMessageMedia(TLRPC.Message msg, PrivateMessage source) {
        PrivateMedia media = source.getMedia();
        if (media == null || media.getId() <= 0) return;
        String type = source.getType() == null ? "" : source.getType();
        msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        if ("photo".equals(type)) {
            int w = media.getWidth() > 0 ? (int) media.getWidth() : 1280;
            int h = media.getHeight() > 0 ? (int) media.getHeight() : 1280;
            TLRPC.TL_messageMediaPhoto mp = new TLRPC.TL_messageMediaPhoto();
            mp.flags |= 1;
            mp.photo = photoTl(media.getId(), w, h, media.getSize(), source.getVideoMedia());
            if (source.getTtlSeconds() != null && source.getTtlSeconds() > 0) {
                mp.ttl_seconds = (int) (long) source.getTtlSeconds();
                mp.flags |= 4;
            }
            msg.media = mp;
        } else {
            TLRPC.TL_messageMediaDocument md = new TLRPC.TL_messageMediaDocument();
            md.flags |= 1;
            if ("voice".equals(type)) md.voice = true;
            if ("video".equals(type) || "video_note".equals(type)) md.video = true;
            if ("video_note".equals(type)) md.round = true;
            md.document = documentTl(media, type);
            if (source.getTtlSeconds() != null && source.getTtlSeconds() > 0) {
                md.ttl_seconds = (int) (long) source.getTtlSeconds();
                md.flags |= 4;
            }
            msg.media = md;
        }
    }

    private static long locationMediaId(TLRPC.InputFileLocation location) {
        if (location == null) return 0;
        if (location instanceof TLRPC.TL_inputPhotoFileLocation) return location.id;
        if (location instanceof TLRPC.TL_inputDocumentFileLocation) return location.id;
        if (location instanceof TLRPC.TL_inputPeerPhotoFileLocation) return ((TLRPC.TL_inputPeerPhotoFileLocation) location).photo_id;
        if (location instanceof TLRPC.TL_inputFileLocation) {
            if (location.volume_id != 0) return Math.abs(location.volume_id);
            if (location.local_id > 0) return location.local_id;
        }
        if (location.id > 0) return location.id;
        if (location.local_id > 0) return location.local_id;
        if (location.volume_id != 0) return Math.abs(location.volume_id);
        return 0;
    }

    private static void rememberLiveVideo(long coverMediaId, long videoMediaId) {
        if (coverMediaId <= 0 || videoMediaId <= 0) return;
        LIVE_VIDEO_IDS.put(coverMediaId, videoMediaId);
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                ctx.getSharedPreferences("mygram_live_media", Context.MODE_PRIVATE)
                        .edit().putLong("p" + coverMediaId, videoMediaId).apply();
            }
        } catch (Throwable ignore) {}
    }

    private static long liveVideoIdFor(long coverMediaId) {
        if (coverMediaId <= 0) return 0;
        Long cached = LIVE_VIDEO_IDS.get(coverMediaId);
        if (cached != null && cached > 0) return cached;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                long v = ctx.getSharedPreferences("mygram_live_media", Context.MODE_PRIVATE)
                        .getLong("p" + coverMediaId, 0L);
                if (v > 0) {
                    LIVE_VIDEO_IDS.put(coverMediaId, v);
                    return v;
                }
            }
        } catch (Throwable ignore) {}
        return 0;
    }

    private static TLRPC.TL_upload_file getFile(PrivateApiClient client, TLRPC.TL_upload_getFile req) throws Exception {
        long mediaId = locationMediaId(req.location);
        if (req.location instanceof TLRPC.TL_inputPhotoFileLocation) {
            TLRPC.TL_inputPhotoFileLocation loc = (TLRPC.TL_inputPhotoFileLocation) req.location;
            if ("v".equals(loc.thumb_size) || loc.local_id == 'v') {
                long vid = liveVideoIdFor(loc.id > 0 ? loc.id : mediaId);
                if (vid > 0) mediaId = vid;
            }
        } else if (req.location instanceof TLRPC.TL_inputFileLocation) {
            TLRPC.TL_inputFileLocation loc = (TLRPC.TL_inputFileLocation) req.location;
            if (loc.local_id == 'v') {
                long vid = liveVideoIdFor(mediaId);
                if (vid > 0) mediaId = vid;
            }
        }
        if (mediaId <= 0) {
            throw new PrivateApiException(404, MygramStrings.pick("媒体不存在", "Media not found"));
        }
        byte[] data = MEDIA_BYTES.get(mediaId);
        if (data == null && isMediaMissing(mediaId)) {
            throw new MediaUnavailableException(MygramStrings.pick("媒体不存在", "Media not found"));
        }
        if (data == null) {
            Object lock = MEDIA_LOCKS.computeIfAbsent(mediaId, k -> new Object());
            try {
                synchronized (lock) {
                    data = MEDIA_BYTES.get(mediaId);
                    if (data == null) {
                        if (isMediaMissing(mediaId)) {
                            throw new MediaUnavailableException(MygramStrings.pick("媒体不存在", "Media not found"));
                        }
                        String mediaKey = MygramE2ee.getMediaKey(mediaId);
                        String failedKey = MEDIA_FAILED_KEYS.get(mediaId);
                        if (failedKey != null && failedKey.equals(mediaKey)) {
                            throw new PrivateApiException(422, MygramStrings.pick(
                                    "这张媒体由旧加密密钥保护，当前设备没有对应密钥，无法解密。请让发送者重新发送。",
                                    "This attachment was encrypted with an old key that this device no longer has. Ask the sender to resend it."));
                        }
                        try {
                            data = client.downloadMediaById(mediaId);
                            MEDIA_FAILED_KEYS.remove(mediaId);
                        } catch (Exception e) {
                            String message = e.getMessage();
                            if (message != null && (message.contains("缺少密钥") || message.contains("媒体解密失败"))) {
                                MEDIA_FAILED_KEYS.put(mediaId, mediaKey);
                            }
                            if (e instanceof PrivateApiException) {
                                int status = ((PrivateApiException) e).getStatus();
                                if (status == 404 || status == 410) {
                                    markMediaMissing(mediaId);
                                }
                            }
                            throw e;
                        }
                        FileLog.d("MygramRouter getFile downloaded mediaId=" + mediaId + " bytes=" + data.length);
                        if (MEDIA_BYTES.size() > 40) {
                            MEDIA_BYTES.clear();
                        }
                        MEDIA_BYTES.put(mediaId, data);
                    }
                }
            } finally {
                MEDIA_LOCKS.remove(mediaId, lock);
            }
        }
        int total = data.length;
        int offset = (int) Math.max(0, Math.min(req.offset, total));
        int requested = req.limit <= 0 ? 128 * 1024 : req.limit;
        int count = Math.max(0, Math.min(requested, total - offset));
        NativeByteBuffer buffer = new NativeByteBuffer(count);
        if (count > 0) {
            buffer.writeBytes(data, offset, count);
        }
        buffer.buffer.position(0);
        TLRPC.TL_upload_file res = new TLRPC.TL_upload_file();
        res.type = new TLRPC.TL_storage_fileUnknown();
        res.mtime = (int) (System.currentTimeMillis() / 1000);
        res.bytes = buffer;
        return res;
    }

    /** Small checked exception for range requests answered locally from the 404 cache. */
    private static final class MediaUnavailableException extends Exception {
        MediaUnavailableException(String message) {
            super(message);
        }
    }

    private static boolean isMediaMissing(long mediaId) {
        Long until = MEDIA_MISSING_UNTIL.get(mediaId);
        if (until == null) {
            return false;
        }
        if (until <= System.currentTimeMillis()) {
            MEDIA_MISSING_UNTIL.remove(mediaId, until);
            return false;
        }
        return true;
    }

    private static void markMediaMissing(long mediaId) {
        long now = System.currentTimeMillis();
        if (MEDIA_MISSING_UNTIL.size() > 512) {
            for (Map.Entry<Long, Long> entry : MEDIA_MISSING_UNTIL.entrySet()) {
                if (entry.getValue() <= now) {
                    MEDIA_MISSING_UNTIL.remove(entry.getKey(), entry.getValue());
                }
            }
        }
        MEDIA_MISSING_UNTIL.put(mediaId, now + MEDIA_MISSING_TTL_MS);
        notifyMissingMedia();
    }

    /**
     * The server intentionally clears old chats and uploads; this phone can still
     * hold Telegram's local message rows pointing at those deleted attachments.
     * Tell the user once per app run and offer the system app-info page so they
     * can clear local data, instead of leaving them with silent infinite retries.
     */
    private static void notifyMissingMedia() {
        if (!MEDIA_MISSING_NOTICE_SHOWN.compareAndSet(false, true)) {
            return;
        }
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            MEDIA_MISSING_NOTICE_SHOWN.set(false);
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                String title = MygramStrings.pick("部分旧聊天记录已失效", "Some cached chats are out of date");
                String message = MygramStrings.pick(
                        "服务器上对应的旧消息和附件已经被清理，但手机里仍保留着本地聊天缓存，因此这些图片无法下载。\n\n清除本应用的数据并重新登录后，失效记录就会消失。",
                        "The old messages and files for this chat were cleared on the server, but this phone still has cached copies, so these images cannot be downloaded.\n\nClear this app's data and sign in again to remove the stale records.");
                LaunchActivity activity = LaunchActivity.instance;
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed() && !ApplicationLoader.mainInterfacePaused) {
                    AlertDialog.Builder builder = new AlertDialog.Builder(activity);
                    builder.setTitle(title);
                    builder.setMessage(message);
                    builder.setPositiveButton(MygramStrings.pick("打开应用信息", "App info"), (dialog, which) -> {
                        try {
                            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                            intent.setData(Uri.fromParts("package", context.getPackageName(), null));
                            activity.startActivity(intent);
                        } catch (Throwable t) {
                            FileLog.e("MygramRouter open app info failed: " + t);
                        }
                    });
                    builder.setNegativeButton(MygramStrings.pick("稍后", "Later"), null);
                    builder.show();
                } else {
                    Toast.makeText(context.getApplicationContext(), title + "\n" + MygramStrings.pick(
                            "请清除本应用的数据后重新登录。", "Clear this app's data, then sign in again."), Toast.LENGTH_LONG).show();
                }
            } catch (Throwable t) {
                FileLog.e("MygramRouter missing-media notice failed: " + t);
            }
        });
    }

    private static void appendCsv(StringBuilder out, String value) {
        if (value == null || value.isEmpty()) return;
        if (out.length() > 0) out.append(',');
        out.append(value);
    }

    private static String adminLogString(JsonObject payload, String key) {
        if (payload == null) return "";
        JsonElement e = payload.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private static boolean adminLogBoolean(JsonObject payload, String key) {
        if (payload == null) return false;
        JsonElement e = payload.get(key);
        return e != null && !e.isJsonNull() && e.getAsBoolean();
    }

    private static int adminLogInt(JsonObject payload, String key) {
        if (payload == null) return 0;
        JsonElement e = payload.get(key);
        return e == null || e.isJsonNull() ? 0 : e.getAsInt();
    }

    private static TLRPC.ChannelAdminLogEventAction adminLogAction(PrivateAdminLogEvent event, PrivateApiClient client, PrivateChat chat, long selfId) {
        JsonObject p = event.getPayload();
        String type = event.getAction() == null ? "" : event.getAction();
        if ("title".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionChangeTitle a = new TLRPC.TL_channelAdminLogEventActionChangeTitle();
            a.prev_value = adminLogString(p, "prev");
            a.new_value = adminLogString(p, "new");
            return a;
        }
        if ("about".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionChangeAbout a = new TLRPC.TL_channelAdminLogEventActionChangeAbout();
            a.prev_value = adminLogString(p, "prev");
            a.new_value = adminLogString(p, "new");
            return a;
        }
        if ("username".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionChangeUsername a = new TLRPC.TL_channelAdminLogEventActionChangeUsername();
            a.prev_value = adminLogString(p, "prev");
            a.new_value = adminLogString(p, "new");
            return a;
        }
        if ("slowMode".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionToggleSlowMode a = new TLRPC.TL_channelAdminLogEventActionToggleSlowMode();
            a.prev_value = adminLogInt(p, "prev");
            a.new_value = adminLogInt(p, "new");
            return a;
        }
        if ("noForwards".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionToggleNoForwards a = new TLRPC.TL_channelAdminLogEventActionToggleNoForwards();
            a.new_value = adminLogBoolean(p, "new");
            return a;
        }
        if ("signatures".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionToggleSignatures a = new TLRPC.TL_channelAdminLogEventActionToggleSignatures();
            a.new_value = adminLogBoolean(p, "new");
            return a;
        }
        if ("forum".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionToggleForum a = new TLRPC.TL_channelAdminLogEventActionToggleForum();
            a.new_value = adminLogBoolean(p, "new");
            return a;
        }
        if ("participantJoin".equals(type)) {
            return new TLRPC.TL_channelAdminLogEventActionParticipantJoin();
        }
        if ("participantLeave".equals(type)) {
            return new TLRPC.TL_channelAdminLogEventActionParticipantLeave();
        }
        if ("deleteMessage".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionDeleteMessage a = new TLRPC.TL_channelAdminLogEventActionDeleteMessage();
            a.message = adminLogMessage(p, "message", client, chat, selfId);
            return a.message == null ? null : a;
        }
        if ("editMessage".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionEditMessage a = new TLRPC.TL_channelAdminLogEventActionEditMessage();
            a.prev_message = adminLogMessage(p, "prev", client, chat, selfId);
            a.new_message = adminLogMessage(p, "new", client, chat, selfId);
            return a.prev_message == null || a.new_message == null ? null : a;
        }
        if ("pinMessage".equals(type)) {
            TLRPC.TL_channelAdminLogEventActionUpdatePinned a = new TLRPC.TL_channelAdminLogEventActionUpdatePinned();
            a.message = adminLogMessage(p, "message", client, chat, selfId);
            if (a.message == null) return null;
            a.message.pinned = adminLogBoolean(p, "pinned");
            return a;
        }
        return null;
    }

    private static TLRPC.Message adminLogMessage(JsonObject payload, String key, PrivateApiClient client, PrivateChat chat, long selfId) {
        try {
            JsonElement element = payload == null ? null : payload.get(key);
            if (element == null || element.isJsonNull()) return null;
            PrivateMessage pm = new Gson().fromJson(element, PrivateMessage.class);
            return pm == null ? null : message(pm, chat, selfId);
        } catch (Throwable t) {
            FileLog.e("MygramRouter adminLogMessage: " + t);
            return null;
        }
    }

    private static void addAdminLogMessageUser(ArrayList<TLRPC.User> users, PrivateApiClient client, TLRPC.Message message, long selfId) {
        if (message == null || !(message.from_id instanceof TLRPC.TL_peerUser)) return;
        try {
            addUser(users, client.getUser(((TLRPC.TL_peerUser) message.from_id).user_id), selfId);
        } catch (Throwable ignored) {}
    }

    private static long inputUserId(TLRPC.InputUser user, long selfId) {
        if (user == null) return 0;
        if (user instanceof TLRPC.TL_inputUserSelf) return selfId;
        return user.user_id;
    }

    public static void applySelfUser(int account, PrivateUser updated) {
        if (updated == null) return;
        Context ctx = ApplicationLoader.applicationContext;
        PrivateSession.INSTANCE.saveUser(ctx, updated);
        PrivateRepo.INSTANCE.updateMe(updated);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                TLRPC.TL_user fresh = user(updated, updated.getId());
                ArrayList<TLRPC.User> users = new ArrayList<>();
                users.add(fresh);
                MessagesController.getInstance(account).putUsers(users, false);
                TLRPC.User cur = UserConfig.getInstance(account).getCurrentUser();
                if (cur != null) {
                    cur.first_name = fresh.first_name;
                    cur.last_name = fresh.last_name;
                    cur.username = fresh.username;
                    cur.phone = fresh.phone;
                    cur.photo = fresh.photo;
                    UserConfig.getInstance(account).saveConfig(true);
                }
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
            } catch (Throwable t) {
                FileLog.e("MygramRouter applySelfUser UI: " + t);
            }
        });
    }

    private static TLRPC.TL_error error(int code, String text) {
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = code;
        error.text = text == null ? "Mygram request failed" : text;
        return error;
    }
}
