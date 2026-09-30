package app.organicmaps.arvair;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.UUID;
import javax.crypto.Cipher;

// The factory companion app also generates its own RSA key pair and "encrypts" the HUID
// with its OWN private key (ECB/PKCS1). The dashboard cannot validate this against any
// known public key, so any well-formed base64 RSA blob is accepted — we simply generate
// and store our own key pair.
final class EcpRsaUtil {

    private static final String PREFS = "moto_display_ecp";
    private static final String KEY_PRIV = "rsa_priv";
    private static final String KEY_PUB = "rsa_pub";
    private static final String KEY_UUID = "phone_uuid";

    private EcpRsaUtil() {}

    static String getOrCreatePhoneUuid(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String uuid = sp.getString(KEY_UUID, null);
        if (uuid == null) {
            uuid = UUID.randomUUID().toString();
            sp.edit().putString(KEY_UUID, uuid).apply();
        }
        return uuid;
    }

    static String getPublicKeyBase64(Context ctx) {
        ensureKeyPair(ctx);
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getString(KEY_PUB, "");
    }

    static String encryptHuid(Context ctx, String huid) {
        if (huid == null || huid.isEmpty()) return "";
        try {
            ensureKeyPair(ctx);
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String privB64 = sp.getString(KEY_PRIV, "");
            PrivateKey priv = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, priv);
            byte[] enc = cipher.doFinal(huid.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(enc, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static synchronized void ensureKeyPair(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (sp.contains(KEY_PRIV) && sp.contains(KEY_PUB)) return;
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(1024);
            KeyPair pair = gen.generateKeyPair();
            String priv = Base64.encodeToString(pair.getPrivate().getEncoded(), Base64.NO_WRAP);
            String pub = Base64.encodeToString(pair.getPublic().getEncoded(), Base64.NO_WRAP);
            sp.edit().putString(KEY_PRIV, priv).putString(KEY_PUB, pub).apply();
        } catch (Exception ignored) {
        }
    }
}
