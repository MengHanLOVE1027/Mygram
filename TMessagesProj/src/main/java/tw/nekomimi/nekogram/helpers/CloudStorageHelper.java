package tw.nekomimi.nekogram.helpers;

import androidx.annotation.NonNull;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_bots;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import tw.nekomimi.nekogram.Extra;
import tw.nekomimi.privatechat.PrivateSession;
import tw.nekomimi.privatechat.net.PrivateApiClient;

public class CloudStorageHelper extends AccountInstance {

    private static final CloudStorageHelper[] Instance = new CloudStorageHelper[UserConfig.MAX_ACCOUNT_COUNT];

    private static final Type STRING_MAP_TYPE = new TypeToken<Map<String, String>>() {
    }.getType();
    private static final Gson GSON = new Gson();

    public CloudStorageHelper(int num) {
        super(num);
    }

    public static CloudStorageHelper getInstance(int num) {
        CloudStorageHelper localInstance = Instance[num];
        if (localInstance == null) {
            synchronized (CloudStorageHelper.class) {
                localInstance = Instance[num];
                if (localInstance == null) {
                    Instance[num] = localInstance = new CloudStorageHelper(num);
                }
            }
        }
        return localInstance;
    }

    private void invokeWebViewCustomMethod(String method, String data, @NonNull BiConsumer<String, String> callback) {
        invokeWebViewCustomMethod(method, data, true, callback);
    }

    private void invokeWebViewCustomMethod(String method, String data, boolean searchUser, @NonNull BiConsumer<String, String> callback) {
        var botInfo = Extra.getHelperBot();
        if (botInfo == null) {
            return;
        }
        var user = getMessagesController().getUser(botInfo.getId());
        if (user == null) {
            if (searchUser) {
                getUserHelper().resolveUser(botInfo.getUsername(), botInfo.getId(), arg -> invokeWebViewCustomMethod(method, data, false, callback));
            } else {
                callback.accept(null, "USER_NOT_FOUND");
            }
            return;
        }
        var req = new TL_bots.invokeWebViewCustomMethod();
        req.bot = getMessagesController().getInputUser(user);
        req.custom_method = method;
        req.params = new TLRPC.TL_dataJSON();
        req.params.data = data;
        getConnectionsManager().sendRequest(req, (res, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error != null) {
                callback.accept(null, error.text);
            } else if (res instanceof TLRPC.TL_dataJSON dataJSON) {
                callback.accept(dataJSON.data, null);
            } else {
                callback.accept(null, null);
            }
        }));
    }

    private interface CloudOp {
        String run(PrivateApiClient client) throws Exception;
    }

    /** Runs a cloud storage operation on Mygram's self-hosted server instead of Telegram's helper bot. */
    private void runCloud(CloudOp op, String failCode, @NonNull BiConsumer<String, String> callback) {
        final String token = PrivateSession.INSTANCE.token(ApplicationLoader.applicationContext);
        final String base = PrivateSession.INSTANCE.baseUrl(ApplicationLoader.applicationContext);
        if (token == null || base == null || base.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> callback.accept(null, "NOT_LOGGED_IN"));
            return;
        }
        new Thread(() -> {
            try {
                PrivateApiClient client = new PrivateApiClient(base, token);
                String result = op.run(client);
                AndroidUtilities.runOnUIThread(() -> callback.accept(result, null));
            } catch (Throwable e) {
                FileLog.e("MygramCloud " + e);
                final String msg = e.getMessage() == null ? failCode : e.getMessage();
                AndroidUtilities.runOnUIThread(() -> callback.accept(null, msg));
            }
        }, "MygramCloud").start();
    }

    public void setItem(String key, String value, @NonNull BiConsumer<String, String> callback) {
        runCloud(c -> {
            c.cloudSet(key, value);
            return "OK";
        }, "SAVE_FAILED", callback);
    }

    public void getItem(String key, @NonNull BiConsumer<String, String> callback) {
        runCloud(c -> c.cloudGet(key), "GET_FAILED", callback);
    }

    public void getItems(String[] keys, @NonNull BiConsumer<Map<String, String>, String> callback) {
        runCloud(c -> {
            Map<String, String> map = new HashMap<>();
            for (String key : keys) {
                String value = c.cloudGet(key);
                if (value != null) map.put(key, value);
            }
            return GSON.toJson(map);
        }, "GET_FAILED", (res, error) -> {
            if (error == null) {
                callback.accept(GSON.fromJson(res, STRING_MAP_TYPE), null);
            } else {
                callback.accept(null, error);
            }
        });
    }

    public void removeItem(String key, @NonNull BiConsumer<String, String> callback) {
        runCloud(c -> {
            c.cloudDelete(key);
            return "OK";
        }, "DELETE_FAILED", callback);
    }

    public void removeItems(String[] keys, @NonNull BiConsumer<String, String> callback) {
        runCloud(c -> {
            for (String key : keys) c.cloudDelete(key);
            return "OK";
        }, "DELETE_FAILED", callback);
    }

    public void getKeys(BiConsumer<String[], String> callback) {
        runCloud(c -> GSON.toJson(c.cloudKeys()), "GET_FAILED", (res, error) -> {
            if (error == null) {
                List<String> list = new ArrayList<>();
                if (res != null) {
                    String[] arr = GSON.fromJson(res, String[].class);
                    if (arr != null) for (String k : arr) list.add(k);
                }
                callback.accept(list.toArray(new String[0]), null);
            } else {
                callback.accept(null, error);
            }
        });
    }
}
