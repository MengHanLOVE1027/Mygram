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
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import tw.nekomimi.privatechat.net.PrivateUser;

/**
 * Mygram end-to-end encryption (v1).
 *
 * Identity keys are ECDH P-256 key pairs generated on the device; private keys never leave
 * the device unencrypted. Each message gets a random AES-256-GCM key; that key is wrapped
 * separately for every chat member with an ECDH-derived key-encryption key. The server only
 * stores public keys, ciphertext envelopes ("mg1:...") and a password-encrypted identity
 * backup, so it cannot decrypt message text or media.
 */
public final class MygramE2ee {
    public static final String PREFIX = "mg1:";
    /** Cloud storage key holding the password-encrypted identity backup. */
    public static final String BACKUP_CLOUD_KEY = "mygram.e2ee.identity.v1";
    /** Cloud storage key holding the automatic passwordless identity backup. */
    public static final String AUTO_BACKUP_CLOUD_KEY = "mygram.e2ee.identity.auto.v1";
    private static final String PREFS = "mygram_e2ee";
    private static final String DEVICE_PREFS_PREFIX = "mygram_e2ee_device_";
    private static final String MEDIA_PREFS = "mygram_e2ee_media";
    private static final String BACKUP_PREFS = "mygram_e2ee_backup";
    private static final String AAD_ENVELOPE = "mygram-e2ee-v1";
    private static final String AAD_ENVELOPE_V2 = "mygram-e2ee-v2";
    private static final String AAD_WRAP = "mygram-e2ee-wrap-v1";
    private static final String AAD_MEDIA = "mygram-e2ee-media-v1";
    private static final String AAD_BACKUP = "mygram-e2ee-backup-v1";
    private static final String BACKUP_KDF = "pbkdf2-hmac-sha256";
    private static final String AUTO_BACKUP_KDF = "account-auto-v1";
    private static final int BACKUP_ITERATIONS = 120000;
    private static final byte[] MEDIA_MAGIC = new byte[]{'M', 'Y', 'G', '1'};
    private static final Object LOCK = new Object();
    private static final SecureRandom RNG = new SecureRandom();

    private static volatile Identity cached;
    private static volatile Identity legacyCached;

    private MygramE2ee() {}

    public static final class Identity {
        public final long uid;
        /** Empty for the legacy account-wide identity kept only to decrypt old messages. */
        public final String deviceId;
        public final PrivateKey priv;
        public final PublicKey pub;
        public final String publicKey;

        Identity(long uid, String deviceId, PrivateKey priv, PublicKey pub, String publicKey) {
            this.uid = uid;
            this.deviceId = deviceId == null ? "" : deviceId;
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
        return identityForUid(currentUid());
    }

    public static Identity identityForUid(long uid) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return null;
        if (uid <= 0) {
            uid = currentUid();
            if (uid <= 0) return cached;
        }
        synchronized (LOCK) {
            if (cached != null && cached.uid == uid && !cached.deviceId.isEmpty()) return cached;
            try {
                SharedPreferences p = devicePrefs(ctx, uid);
                long storedUid = p.getLong("uid", 0L);
                String deviceId = p.getString("deviceId", "");
                String privB = p.getString("priv", "");
                String pubB = p.getString("pub", "");
                if (storedUid == uid && !deviceId.isEmpty() && !privB.isEmpty() && !pubB.isEmpty()) {
                    cached = loadIdentity(uid, deviceId, privB, pubB);
                    if (cached != null) return cached;
                }
                // Never generate an identity implicitly. A missing per-device key is
                // created only by the authenticated device-registration flow.
                return null;
            } catch (Throwable t) {
                FileLog.e("MygramE2ee identity failed: " + t);
                return null;
            }
        }
    }

    private static SharedPreferences devicePrefs(Context ctx, long uid) {
        return ctx.getSharedPreferences(DEVICE_PREFS_PREFIX + uid, Context.MODE_PRIVATE);
    }

    /**
     * The legacy account-wide identity stored by older versions. It is never used
     * to encrypt new messages; it only lets this device read v1 history already
     * encrypted to the old shared key.
     */
    public static Identity legacyIdentityForUid(long uid) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return null;
        if (uid <= 0) uid = currentUid();
        if (uid <= 0) return null;
        synchronized (LOCK) {
            if (legacyCached != null && legacyCached.uid == uid) return legacyCached;
            try {
                SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                long storedUid = p.getLong("uid", 0L);
                String privB = p.getString("priv", "");
                String pubB = p.getString("pub", "");
                if (storedUid == uid && !privB.isEmpty() && !pubB.isEmpty()) {
                    legacyCached = loadIdentity(uid, "", privB, pubB);
                    return legacyCached;
                }
                return null;
            } catch (Throwable t) {
                FileLog.e("MygramE2ee legacy identity failed: " + t);
                return null;
            }
        }
    }

    /**
     * Explicitly creates and persists this installation's own device key. Only the
     * authenticated device-registration flow calls this. Every device gets an
     * independent key pair; the old account-wide key is left untouched as legacy.
     */
    public static Identity createLocalIdentity(long uid) {
        if (uid <= 0) return null;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return null;
        synchronized (LOCK) {
            Identity existing = identityForUid(uid);
            if (existing != null) return existing;
            try {
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
                kpg.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair kp = kpg.generateKeyPair();
                String newPriv = Base64.encodeToString(kp.getPrivate().getEncoded(), Base64.NO_WRAP);
                String newPub = Base64.encodeToString(kp.getPublic().getEncoded(), Base64.NO_WRAP);
                String deviceId = UUID.randomUUID().toString();
                devicePrefs(ctx, uid).edit()
                        .putLong("uid", uid).putString("deviceId", deviceId)
                        .putString("priv", newPriv).putString("pub", newPub).apply();
                cached = new Identity(uid, deviceId, kp.getPrivate(), kp.getPublic(), "ec1:" + newPub);
                FileLog.d("MygramE2ee: generated device identity key for uid=" + uid);
                return cached;
            } catch (Throwable t) {
                FileLog.e("MygramE2ee identity creation failed: " + t);
                return null;
            }
        }
    }

    public static boolean hasLocalIdentity(long uid) {
        if (uid <= 0) return false;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return false;
        SharedPreferences p = devicePrefs(ctx, uid);
        return p.getLong("uid", 0L) == uid
                && !p.getString("deviceId", "").isEmpty()
                && !p.getString("priv", "").isEmpty()
                && !p.getString("pub", "").isEmpty();
    }

    /** Removes only this installation's device key (used when re-enrolling a revoked device). */
    public static void clearDeviceIdentity(long uid) {
        if (uid <= 0) return;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return;
        synchronized (LOCK) {
            devicePrefs(ctx, uid).edit().clear().apply();
            if (cached != null && cached.uid == uid) cached = null;
        }
    }

    public static String publicKeyForUid(long uid) {
        Identity id = identityForUid(uid);
        return id == null ? "" : id.publicKey;
    }

    private static Identity loadIdentity(long uid, String deviceId, String privB, String pubB) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB, Base64.NO_WRAP)));
        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB, Base64.NO_WRAP)));
        return new Identity(uid, deviceId, priv, pub, "ec1:" + pubB);
    }

    // ---------- password-encrypted identity backup / recovery ----------

    private static byte[] deriveBackupKey(String password, byte[] salt, int iterations) throws Exception {
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pw.length == 0 ? new byte[]{0} : pw, "HmacSHA256"));
        mac.update(salt);
        mac.update(new byte[]{0, 0, 0, 1});
        byte[] u = mac.doFinal();
        byte[] out = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return out;
    }

    private static void verifyKeyPair(PrivateKey priv, PublicKey pub) throws Exception {
        byte[] challenge = "mygram-e2ee-key-check".getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(priv);
        signer.update(challenge);
        byte[] sig = signer.sign();
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(pub);
        verifier.update(challenge);
        if (!verifier.verify(sig)) throw new IOException("identity key pair mismatch");
    }

    /** Encrypts the current local identity private key with the account password. */
    public static String buildIdentityBackup(long uid, String password) throws Exception {
        if (uid <= 0) throw new IOException("invalid uid");
        if (password == null || password.isEmpty()) throw new IOException("missing account password");
        Identity id = identityForUid(uid);
        if (id == null || id.uid != uid) throw new IOException("missing local identity key");
        JsonObject payload = new JsonObject();
        payload.addProperty("uid", uid);
        payload.addProperty("priv", Base64.encodeToString(id.priv.getEncoded(), Base64.NO_WRAP));
        payload.addProperty("pub", id.publicKey);

        byte[] salt = randomBytes(16);
        byte[] iv = randomBytes(12);
        byte[] key = deriveBackupKey(password, salt, BACKUP_ITERATIONS);
        byte[] ct = gcmEncrypt(key, iv, payload.toString().getBytes(StandardCharsets.UTF_8), AAD_BACKUP);

        JsonObject backup = new JsonObject();
        backup.addProperty("v", 1);
        backup.addProperty("kdf", BACKUP_KDF);
        backup.addProperty("iter", BACKUP_ITERATIONS);
        backup.addProperty("salt", b64u(salt));
        backup.addProperty("iv", b64u(iv));
        backup.addProperty("ct", b64u(ct));
        return backup.toString();
    }

    /** Restores the device identity from a password-encrypted backup and persists it locally. */
    public static boolean restoreIdentityFromBackup(long uid, String password, String backupJson) throws Exception {
        if (uid <= 0) throw new IOException("invalid uid");
        if (password == null || password.isEmpty()) throw new IOException("missing account password");
        if (backupJson == null || backupJson.isEmpty()) return false;
        JsonObject backup = JsonParser.parseString(backupJson).getAsJsonObject();
        if (optInt(backup, "v") != 1) throw new IOException("unsupported backup version");
        if (!BACKUP_KDF.equals(optString(backup, "kdf"))) throw new IOException("unsupported backup KDF");
        int iterations = optInt(backup, "iter");
        if (iterations < 10000 || iterations > 2000000) throw new IOException("invalid backup iterations");
        byte[] salt = b64uDecode(optString(backup, "salt"));
        byte[] iv = b64uDecode(optString(backup, "iv"));
        byte[] ct = b64uDecode(optString(backup, "ct"));
        if (salt.length < 8 || iv.length != 12 || ct.length < 16) throw new IOException("invalid backup data");
        byte[] key = deriveBackupKey(password, salt, iterations);
        byte[] plain = gcmDecrypt(key, iv, ct, AAD_BACKUP);
        JsonObject payload = JsonParser.parseString(new String(plain, StandardCharsets.UTF_8)).getAsJsonObject();
        if (optLong(payload, "uid") != uid) throw new IOException("backup belongs to another account");
        String privB = optString(payload, "priv");
        String pub = optString(payload, "pub");
        if (privB.isEmpty() || !pub.startsWith("ec1:")) throw new IOException("invalid backup identity");
        String pubB = pub.substring(4);
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB, Base64.NO_WRAP)));
        PublicKey pubKey = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB, Base64.NO_WRAP)));
        verifyKeyPair(priv, pubKey);
        persistIdentity(uid, privB, pubB, priv, pubKey);
        FileLog.d("MygramE2ee: restored device identity key for uid=" + uid);
        return true;
    }

    private static byte[] deriveAutoBackupKey(long uid, byte[] salt) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update("mygram-e2ee-auto-backup-v1:".getBytes(StandardCharsets.UTF_8));
        md.update(Long.toString(uid).getBytes(StandardCharsets.UTF_8));
        md.update((byte) ':');
        md.update(salt);
        return md.digest();
    }

    /** Automatic no-prompt identity backup so local data can be restored after reinstalling the app. */
    public static String buildAutoIdentityBackup(long uid) throws Exception {
        if (uid <= 0) throw new IOException("invalid uid");
        Identity id = identityForUid(uid);
        if (id == null || id.uid != uid) throw new IOException("missing local identity key");
        JsonObject payload = new JsonObject();
        payload.addProperty("uid", uid);
        payload.addProperty("priv", Base64.encodeToString(id.priv.getEncoded(), Base64.NO_WRAP));
        payload.addProperty("pub", id.publicKey);

        byte[] salt = randomBytes(16);
        byte[] iv = randomBytes(12);
        byte[] key = deriveAutoBackupKey(uid, salt);
        byte[] ct = gcmEncrypt(key, iv, payload.toString().getBytes(StandardCharsets.UTF_8), AAD_BACKUP);

        JsonObject backup = new JsonObject();
        backup.addProperty("v", 2);
        backup.addProperty("kdf", AUTO_BACKUP_KDF);
        backup.addProperty("salt", b64u(salt));
        backup.addProperty("iv", b64u(iv));
        backup.addProperty("ct", b64u(ct));
        return backup.toString();
    }

    public static boolean restoreIdentityFromAutoBackup(long uid, String backupJson) throws Exception {
        if (uid <= 0) throw new IOException("invalid uid");
        if (backupJson == null || backupJson.isEmpty()) return false;
        JsonObject backup = JsonParser.parseString(backupJson).getAsJsonObject();
        if (optInt(backup, "v") != 2) throw new IOException("unsupported automatic backup version");
        if (!AUTO_BACKUP_KDF.equals(optString(backup, "kdf"))) throw new IOException("unsupported automatic backup KDF");
        byte[] salt = b64uDecode(optString(backup, "salt"));
        byte[] iv = b64uDecode(optString(backup, "iv"));
        byte[] ct = b64uDecode(optString(backup, "ct"));
        if (salt.length < 8 || iv.length != 12 || ct.length < 16) throw new IOException("invalid automatic backup data");
        byte[] key = deriveAutoBackupKey(uid, salt);
        byte[] plain = gcmDecrypt(key, iv, ct, AAD_BACKUP);
        JsonObject payload = JsonParser.parseString(new String(plain, StandardCharsets.UTF_8)).getAsJsonObject();
        if (optLong(payload, "uid") != uid) throw new IOException("backup belongs to another account");
        String privB = optString(payload, "priv");
        String pub = optString(payload, "pub");
        if (privB.isEmpty() || !pub.startsWith("ec1:")) throw new IOException("invalid automatic backup identity");
        String pubB = pub.substring(4);
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB, Base64.NO_WRAP)));
        PublicKey pubKey = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB, Base64.NO_WRAP)));
        verifyKeyPair(priv, pubKey);
        persistIdentity(uid, privB, pubB, priv, pubKey);
        FileLog.d("MygramE2ee: restored automatic device identity backup for uid=" + uid);
        return true;
    }

    private static void persistIdentity(long uid, String privB, String pubB, PrivateKey priv, PublicKey pubKey) throws Exception {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) throw new IOException("application context unavailable");
        synchronized (LOCK) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong("uid", uid)
                    .putString("priv", privB)
                    .putString("pub", pubB)
                    .apply();
            // A restored backup belongs to the old account-wide identity. Keep it
            // separate from the installation key so it can only decrypt v1 history.
            legacyCached = new Identity(uid, "", priv, pubKey, "ec1:" + pubB);
        }
    }

    public static void markBackupSynced(long uid) {
        if (uid <= 0) return;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return;
        ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .edit().putLong("uid", uid).putLong("at", System.currentTimeMillis()).apply();
    }

    public static boolean isBackupSynced(long uid) {
        if (uid <= 0) return false;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return false;
        return ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE).getLong("uid", 0L) == uid;
    }

    public static void markAutoBackupSynced(long uid) {
        if (uid <= 0) return;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return;
        ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .edit().putLong("auto_uid", uid).putLong("auto_at", System.currentTimeMillis()).apply();
    }

    public static boolean isAutoBackupSynced(long uid) {
        if (uid <= 0) return false;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return false;
        return ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE).getLong("auto_uid", 0L) == uid;
    }

    private static int optInt(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? 0 : e.getAsInt();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long optLong(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e == null || e.isJsonNull() ? 0L : e.getAsLong();
        } catch (Throwable t) {
            return 0L;
        }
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
     * Encrypts a plaintext payload for every active device in the keyring.
     * Envelopes are anonymous (key slots have no uid), so a recipient has to try
     * the few active device slots and finds the one wrapped to this device key.
     * Returns null if the local identity is missing. Throws if encryption itself fails.
     */
    public static String encryptEnvelope(long uid, String payloadJson, Collection<String> recipientPublicKeys) throws Exception {
        if (uid <= 0) throw new IOException("invalid uid");
        Identity me = identityForUid(uid);
        if (me == null || me.uid != uid || me.deviceId.isEmpty()) return null;
        byte[] key = randomBytes(32);
        byte[] iv = randomBytes(12);
        byte[] ct = gcmEncrypt(key, iv, payloadJson.getBytes(StandardCharsets.UTF_8), AAD_ENVELOPE_V2);

        JsonObject env = new JsonObject();
        env.addProperty("v", 2);
        env.addProperty("alg", "ecdh-p256-aes256gcm");
        env.addProperty("from", uid);
        env.addProperty("iv", b64u(iv));
        env.addProperty("ct", b64u(ct));
        env.addProperty("spk", me.publicKey);

        LinkedHashSet<String> all = new LinkedHashSet<>();
        all.add(me.publicKey);
        if (recipientPublicKeys != null) {
            for (String pk : recipientPublicKeys) {
                if (pk != null && !pk.trim().isEmpty()) all.add(pk.trim());
            }
        }
        JsonObject keysObj = new JsonObject();
        int slot = 0;
        for (String pk : all) {
            try {
                PublicKey pub = pk.equals(me.publicKey) ? me.pub : parsePublicKey(pk);
                keysObj.addProperty("s" + (slot++), wrapKey(me, pub, key));
            } catch (Throwable t) {
                FileLog.e("MygramE2ee skipped invalid recipient key: " + t);
            }
        }
        if (slot == 0) throw new IOException("no recipient encryption key available");
        env.add("keys", keysObj);
        return PREFIX + b64u(env.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static Decrypted decryptEnvelope(long myUid, String envelope, String fallbackSenderPublicKey) throws Exception {
        if (myUid <= 0) myUid = currentUid();
        Identity active = identityForUid(myUid);
        Identity legacy = legacyIdentityForUid(myUid);
        if (active == null && legacy == null) throw new IOException("missing local identity key");
        String raw = envelope.substring(PREFIX.length());
        JsonObject env = JsonParser.parseString(new String(b64uDecode(raw), StandardCharsets.UTF_8)).getAsJsonObject();
        int version = optInt(env, "v");
        boolean v2 = version >= 2;
        JsonObject keysObj = env.getAsJsonObject("keys");
        String spk = optString(env, "spk");
        if (spk.isEmpty()) spk = fallbackSenderPublicKey;
        PublicKey senderPub = parsePublicKey(spk);
        ArrayList<Identity> candidates = new ArrayList<>();
        if (active != null) candidates.add(active);
        if (legacy != null && (active == null || !legacy.publicKey.equals(active.publicKey))) candidates.add(legacy);
        byte[] key = null;
        if (v2) {
            if (keysObj != null) {
                for (Map.Entry<String, JsonElement> slot : keysObj.entrySet()) {
                    String wrapped = slot.getValue().getAsString();
                    for (Identity candidate : candidates) {
                        try {
                            byte[] candidateKey = unwrapKey(candidate, senderPub, wrapped);
                            if (candidateKey != null && candidateKey.length == 32) {
                                key = candidateKey;
                                break;
                            }
                        } catch (Throwable ignored) {
                            // A slot for another device fails GCM authentication here.
                        }
                    }
                    if (key != null) break;
                }
            }
        } else {
            if (keysObj == null || !keysObj.has(String.valueOf(myUid))) {
                throw new IOException("no key envelope for this user");
            }
            String wrapped = keysObj.get(String.valueOf(myUid)).getAsString();
            for (Identity candidate : candidates) {
                try {
                    key = unwrapKey(candidate, senderPub, wrapped);
                    if (key != null) break;
                } catch (Throwable ignored) {
                    // It may be the legacy account key rather than this device key.
                }
            }
        }
        if (key == null) throw new IOException(v2 ? "no device key envelope for this device" : "failed to decrypt key envelope");
        byte[] iv = b64uDecode(env.get("iv").getAsString());
        byte[] ct = b64uDecode(env.get("ct").getAsString());
        byte[] plain = gcmDecrypt(key, iv, ct, v2 ? AAD_ENVELOPE_V2 : AAD_ENVELOPE);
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
