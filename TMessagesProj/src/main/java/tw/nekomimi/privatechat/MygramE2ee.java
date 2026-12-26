package tw.nekomimi.privatechat;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * Mygram end-to-end encryption (v1).
 *
 * Identity keys are ECDH P-256 key pairs generated on the device; private keys never leave
 * the device. Each message gets a random AES-256-GCM key; that key is wrapped separately for
 * every chat member with an ECDH-derived key-encryption key. The server only stores public
 * keys and ciphertext envelopes ("mg1:..."), so it cannot decrypt message text or media.
 */
public final class MygramE2ee {
    public static final String PREFIX = "mg1:";
    private static final String PREFS = "mygram_e2ee";
    private static final String MEDIA_PREFS = "mygram_e2ee_media";
    private static final String AAD_ENVELOPE = "mygram-e2ee-v1";
    private static final String AAD_WRAP = "mygram-e2ee-wrap-v1";
    private static final String AAD_MEDIA = "mygram-e2ee-media-v1";
    private static final byte[] MEDIA_MAGIC = new byte[]{'M', 'Y', 'G', '1'};
    private static final Object LOCK = new Object();
    private static final SecureRandom RNG = new SecureRandom();

    private static volatile Identity cached;

    private MygramE2ee() {}

    public static final class Identity {
        public final long uid;
        public final PrivateKey priv;
        public final PublicKey pub;
        public final String publicKey;

        Identity(long uid, PrivateKey priv, PublicKey pub, String publicKey) {
            this.uid = uid;
            this.priv = priv;
            this.pub = pub;
            this.publicKey = publicKey;
        }
    }

    public static final class Decrypted {
        public String text = "";
        public String mediaKey = "";
        public String videoMediaKey = "";
    }

    public static final class EncryptedMedia {
        public final byte[] data;
        public final String key;

        EncryptedMedia(byte[] data, String key) {
            this.data = data;
            this.key = key;
        }
    }

    public static long currentUid() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) return 0L;
            PrivateUser u = PrivateSession.INSTANCE.user(ctx);
            return u == null ? 0L : u.getId();
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static Identity identity() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return null;
        long uid = currentUid();
        synchronized (LOCK) {
            if (cached != null && (uid <= 0 || cached.uid == uid)) return cached;
            try {
                SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                long storedUid = p.getLong("uid", 0L);
                String privB = p.getString("priv", "");
                String pubB = p.getString("pub", "");
                if (uid <= 0) {
                    if (storedUid > 0 && !privB.isEmpty() && !pubB.isEmpty()) {
                        cached = loadIdentity(storedUid, privB, pubB);
                        return cached;
                    }
                    return null;
                }
                if (storedUid == uid && !privB.isEmpty() && !pubB.isEmpty()) {
                    cached = loadIdentity(uid, privB, pubB);
                    if (cached != null) return cached;
                }
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
                kpg.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair kp = kpg.generateKeyPair();
                String newPriv = Base64.encodeToString(kp.getPrivate().getEncoded(), Base64.NO_WRAP);
                String newPub = Base64.encodeToString(kp.getPublic().getEncoded(), Base64.NO_WRAP);
                p.edit().putLong("uid", uid).putString("priv", newPriv).putString("pub", newPub).apply();
                cached = new Identity(uid, kp.getPrivate(), kp.getPublic(), "ec1:" + newPub);
                FileLog.d("MygramE2ee: generated device identity key for uid=" + uid);
                return cached;
            } catch (Throwable t) {
                FileLog.e("MygramE2ee identity failed: " + t);
                return null;
            }
        }
    }

    private static Identity loadIdentity(long uid, String privB, String pubB) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB, Base64.NO_WRAP)));
        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB, Base64.NO_WRAP)));
        return new Identity(uid, priv, pub, "ec1:" + pubB);
    }

    public static String publicKey() {
        Identity id = identity();
        return id == null ? "" : id.publicKey;
    }

    private static PublicKey parsePublicKey(String raw) throws Exception {
        if (raw == null) throw new IllegalArgumentException("empty public key");
        String s = raw.trim();
        if (s.startsWith("ec1:")) s = s.substring(4);
        KeyFactory kf = KeyFactory.getInstance("EC");
        return kf.generatePublic(new X509EncodedKeySpec(Base64.decode(s, Base64.NO_WRAP)));
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    private static String b64u(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static byte[] b64uDecode(String s) {
        return Base64.decode(s, Base64.URL_SAFE | Base64.NO_WRAP);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] gcmEncrypt(byte[] key, byte[] nonce, byte[] plain, String aad) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(plain);
    }

    private static byte[] gcmDecrypt(byte[] key, byte[] nonce, byte[] cipher, String aad) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(cipher);
    }

    private static String wrapKey(Identity me, PublicKey recipient, byte[] key) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(me.priv);
        ka.doPhase(recipient, true);
        byte[] shared = ka.generateSecret();
        byte[] kek = sha256(concat(shared, AAD_WRAP.getBytes(StandardCharsets.UTF_8)));
        byte[] nonce = randomBytes(12);
        byte[] ct = gcmEncrypt(kek, nonce, key, AAD_WRAP);
        return b64u(concat(nonce, ct));
    }

    private static byte[] unwrapKey(Identity me, PublicKey sender, String wrapped) throws Exception {
        byte[] blob = b64uDecode(wrapped);
        if (blob.length < 12 + 16) throw new IOException("invalid wrapped key");
        byte[] nonce = new byte[12];
        byte[] ct = new byte[blob.length - 12];
        System.arraycopy(blob, 0, nonce, 0, 12);
        System.arraycopy(blob, 12, ct, 0, ct.length);
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(me.priv);
        ka.doPhase(sender, true);
        byte[] shared = ka.generateSecret();
        byte[] kek = sha256(concat(shared, AAD_WRAP.getBytes(StandardCharsets.UTF_8)));
        return gcmDecrypt(kek, nonce, ct, AAD_WRAP);
    }

    /**
     * Encrypts a plaintext payload for the given recipient public keys.
     * Returns null if the local identity is missing. Throws if encryption itself fails.
     */
    public static String encryptEnvelope(long uid, String payloadJson, Map<Long, String> recipients) throws Exception {
        Identity me = identity();
        if (me == null) return null;
        if (me.uid != uid) {
            // Session user changed; regenerate identity for the new uid on next call.
            synchronized (LOCK) { cached = null; }
            me = identity();
            if (me == null || me.uid != uid) return null;
        }
        byte[] key = randomBytes(32);
        byte[] iv = randomBytes(12);
        byte[] ct = gcmEncrypt(key, iv, payloadJson.getBytes(StandardCharsets.UTF_8), AAD_ENVELOPE);

        JsonObject env = new JsonObject();
        env.addProperty("v", 1);
        env.addProperty("alg", "ecdh-p256-aes256gcm");
        env.addProperty("from", uid);
        env.addProperty("iv", b64u(iv));
        env.addProperty("ct", b64u(ct));
        env.addProperty("spk", me.publicKey);

        JsonObject keysObj = new JsonObject();
        Map<Long, String> all = new LinkedHashMap<>();
        if (recipients != null) {
            for (Map.Entry<Long, String> e : recipients.entrySet()) {
                if (e.getKey() != null && e.getKey() > 0 && e.getValue() != null && !e.getValue().isEmpty()) {
                    all.put(e.getKey(), e.getValue());
                }
            }
        }
        all.put(me.uid, me.publicKey);
        for (Map.Entry<Long, String> e : all.entrySet()) {
            try {
                PublicKey pub = e.getKey() == me.uid ? me.pub : parsePublicKey(e.getValue());
                keysObj.addProperty(String.valueOf(e.getKey()), wrapKey(me, pub, key));
            } catch (Throwable t) {
                FileLog.e("MygramE2ee wrap failed for uid=" + e.getKey() + ": " + t);
            }
        }
        env.add("keys", keysObj);
        return PREFIX + b64u(env.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static Decrypted decryptEnvelope(long myUid, String envelope, String fallbackSenderPublicKey) throws Exception {
        Identity me = identity();
        if (me == null) throw new IOException("missing local identity key");
        String raw = envelope.substring(PREFIX.length());
        JsonObject env = JsonParser.parseString(new String(b64uDecode(raw), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject keysObj = env.getAsJsonObject("keys");
        if (keysObj == null || !keysObj.has(String.valueOf(myUid))) {
            throw new IOException("no key envelope for this user");
        }
        String wrapped = keysObj.get(String.valueOf(myUid)).getAsString();
        String spk = optString(env, "spk");
        if (spk.isEmpty()) spk = fallbackSenderPublicKey;
        PublicKey senderPub = parsePublicKey(spk);
        byte[] key = unwrapKey(me, senderPub, wrapped);
        byte[] iv = b64uDecode(env.get("iv").getAsString());
        byte[] ct = b64uDecode(env.get("ct").getAsString());
        byte[] plain = gcmDecrypt(key, iv, ct, AAD_ENVELOPE);
        JsonObject payload = JsonParser.parseString(new String(plain, StandardCharsets.UTF_8)).getAsJsonObject();
        Decrypted d = new Decrypted();
        d.text = optString(payload, "t");
        d.mediaKey = optString(payload, "k");
        d.videoMediaKey = optString(payload, "kv");
        return d;
    }

    private static String optString(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? "" : e.getAsString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------- media at-rest / in-transit E2EE ----------

    public static EncryptedMedia encryptMedia(byte[] plain) throws Exception {
        byte[] key = randomBytes(32);
        byte[] nonce = randomBytes(12);
        byte[] ct = gcmEncrypt(key, nonce, plain, AAD_MEDIA);
        byte[] out = new byte[4 + 12 + ct.length];
        System.arraycopy(MEDIA_MAGIC, 0, out, 0, 4);
        System.arraycopy(nonce, 0, out, 4, 12);
        System.arraycopy(ct, 0, out, 16, ct.length);
        return new EncryptedMedia(out, b64u(key));
    }

    public static byte[] decryptMedia(long mediaId, byte[] data) throws IOException {
        if (data == null || data.length < 4 + 12 + 16) return data;
        if (data[0] != MEDIA_MAGIC[0] || data[1] != MEDIA_MAGIC[1] || data[2] != MEDIA_MAGIC[2] || data[3] != MEDIA_MAGIC[3]) {
            return data; // legacy unencrypted media
        }
        String keyB64 = getMediaKey(mediaId);
        if (keyB64 == null || keyB64.isEmpty()) {
            throw new IOException("端到端加密媒体缺少密钥");
        }
        try {
            byte[] nonce = new byte[12];
            byte[] ct = new byte[data.length - 16];
            System.arraycopy(data, 4, nonce, 0, 12);
            System.arraycopy(data, 16, ct, 0, ct.length);
            byte[] key = b64uDecode(keyB64);
            return gcmDecrypt(key, nonce, ct, AAD_MEDIA);
        } catch (Exception e) {
            throw new IOException("媒体解密失败: " + e.getMessage());
        }
    }

    public static void storeMediaKey(long mediaId, String keyB64) {
        if (mediaId <= 0 || keyB64 == null || keyB64.isEmpty()) return;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return;
        ctx.getSharedPreferences(MEDIA_PREFS, Context.MODE_PRIVATE).edit().putString("k" + mediaId, keyB64).apply();
    }

    public static String getMediaKey(long mediaId) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || mediaId <= 0) return "";
        return ctx.getSharedPreferences(MEDIA_PREFS, Context.MODE_PRIVATE).getString("k" + mediaId, "");
    }

    // ---------- transparent JSON decoding ----------

    /**
     * Decrypts all mg1 envelopes inside a server JSON response / WebSocket frame.
     * Legacy plaintext messages are left untouched.
     */
    public static String decodeServerJson(String raw) {
        if (raw == null || !raw.contains(PREFIX)) return raw;
        try {
            long uid = currentUid();
            if (uid <= 0) return raw;
            JsonElement root = JsonParser.parseString(raw);
            walk(root, uid);
            return root.toString();
        } catch (Throwable t) {
            FileLog.e("MygramE2ee decodeServerJson failed: " + t);
            return raw;
        }
    }

    private static void walk(JsonElement el, long myUid) {
        if (el == null || el.isJsonNull()) return;
        if (el.isJsonArray()) {
            for (JsonElement child : el.getAsJsonArray()) walk(child, myUid);
            return;
        }
        if (!el.isJsonObject()) return;
        JsonObject o = el.getAsJsonObject();
        String senderPub = "";
        if (o.has("sender") && o.get("sender").isJsonObject()) {
            senderPub = optString(o.getAsJsonObject("sender"), "publicKey");
        }
        boolean isMessage = o.has("chatId") && o.has("senderId") && o.has("id")
                && (o.has("text") || o.has("versions") || o.has("originalText"));
        if (isMessage) {
            decodeMessage(o, myUid, senderPub);
        } else if (o.has("versions") && o.get("versions").isJsonArray()) {
            decodeVersions(o, myUid, senderPub.isEmpty() ? optString(o, "publicKey") : senderPub);
        }
        ArrayList<String> keys = new ArrayList<>(o.keySet());
        for (String key : keys) {
            if ("sender".equals(key) || "media".equals(key)) continue;
            JsonElement child = o.get(key);
            if (child != null && (child.isJsonObject() || child.isJsonArray())) walk(child, myUid);
        }
    }

    private static void decodeMessage(JsonObject o, long myUid, String senderPub) {
        String text = optString(o, "text");
        if (text.startsWith(PREFIX)) {
            try {
                Decrypted d = decryptEnvelope(myUid, text, senderPub);
                o.addProperty("text", d.text);
                if (d.mediaKey != null && !d.mediaKey.isEmpty()) {
                    if (o.has("media") && o.get("media").isJsonObject()) {
                        JsonObject media = o.getAsJsonObject("media");
                        long mediaId = 0L;
                        try {
                            if (media.has("id") && !media.get("id").isJsonNull()) mediaId = media.get("id").getAsLong();
                        } catch (Throwable ignored) {}
                        if (mediaId > 0) storeMediaKey(mediaId, d.mediaKey);
                    }
                }
                if (d.videoMediaKey != null && !d.videoMediaKey.isEmpty()) {
                    long videoId = 0L;
                    try {
                        if (o.has("videoMediaId") && !o.get("videoMediaId").isJsonNull()) {
                            videoId = o.get("videoMediaId").getAsLong();
                        }
                    } catch (Throwable ignored) {}
                    if (videoId <= 0L && o.has("videoMedia") && o.get("videoMedia").isJsonObject()) {
                        try {
                            JsonObject vm = o.getAsJsonObject("videoMedia");
                            if (vm.has("id") && !vm.get("id").isJsonNull()) videoId = vm.get("id").getAsLong();
                        } catch (Throwable ignored) {}
                    }
                    if (videoId > 0L) storeMediaKey(videoId, d.videoMediaKey);
                }
            } catch (Throwable t) {
                o.addProperty("text", "[端到端加密消息，当前设备无法解密]");
                FileLog.e("MygramE2ee decrypt message failed id=" + optString(o, "id") + ": " + t);
            }
        }
        String original = optString(o, "originalText");
        if (original.startsWith(PREFIX)) {
            try {
                o.addProperty("originalText", decryptEnvelope(myUid, original, senderPub).text);
            } catch (Throwable t) {
                o.addProperty("originalText", "[端到端加密消息，当前设备无法解密]");
            }
        }
        if (o.has("versions") && o.get("versions").isJsonArray()) {
            decodeVersions(o, myUid, senderPub);
        }
    }

    private static void decodeVersions(JsonObject o, long myUid, String fallbackPub) {
        try {
            JsonElement ve = o.get("versions");
            if (ve == null || !ve.isJsonArray()) return;
            JsonArray arr = ve.getAsJsonArray();
            for (JsonElement item : arr) {
                if (item == null || !item.isJsonObject()) continue;
                JsonObject v = item.getAsJsonObject();
                String vt = optString(v, "text");
                if (!vt.startsWith(PREFIX)) continue;
                String pub = optString(v, "publicKey");
                if (pub.isEmpty()) pub = fallbackPub;
                try {
                    v.addProperty("text", decryptEnvelope(myUid, vt, pub).text);
                } catch (Throwable t) {
                    v.addProperty("text", "[端到端加密消息，当前设备无法解密]");
                }
            }
        } catch (Throwable t) {
            FileLog.e("MygramE2ee decodeVersions failed: " + t);
        }
    }
}