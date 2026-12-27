package com.lexi.rfid;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class CardStorage {
    private static final String PREFS_NAME = "lexi_cards";
    private static final String KEY_CARDS = "saved_cards";
    private static final String KEY_CARDS_ENC = "saved_cards_enc";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "lexi_cards_key";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;
    private final SharedPreferences prefs;

    public CardStorage(Context context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Returns a non-exportable, device-bound AES key from the Android Keystore (API 23+). */
    private static SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        Key existing = ks.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) {
            return (SecretKey) existing;
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private static String encrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getKey());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String decrypt(String encoded) throws Exception {
        byte[] in = Base64.decode(encoded, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getKey(),
                new GCMParameterSpec(GCM_TAG_BITS, in, 0, GCM_IV_BYTES));
        return new String(cipher.doFinal(in, GCM_IV_BYTES, in.length - GCM_IV_BYTES),
                StandardCharsets.UTF_8);
    }

    private static boolean encryptionSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
    }

    /** Reads the stored card JSON, decrypting it and migrating any legacy plaintext entry. */
    private String readJson() {
        if (!encryptionSupported()) {
            return prefs.getString(KEY_CARDS, "[]");
        }
        String legacy = prefs.getString(KEY_CARDS, null);
        if (legacy != null) {
            // Migrate legacy plaintext data to encrypted storage and remove the plaintext copy.
            try {
                prefs.edit().putString(KEY_CARDS_ENC, encrypt(legacy)).remove(KEY_CARDS).apply();
            } catch (Exception e) {
                prefs.edit().remove(KEY_CARDS).apply();
            }
            return legacy;
        }
        String enc = prefs.getString(KEY_CARDS_ENC, null);
        if (enc == null) {
            return "[]";
        }
        try {
            return decrypt(enc);
        } catch (Exception e) {
            // Key unavailable (e.g. restored on another device) or data tampered with.
            return "[]";
        }
    }

    public void saveCard(CardData card) {
        List<CardData> cards = loadCards();
        // Replace if same UID exists
        cards.removeIf(c -> c.getUid().equals(card.getUid()));
        cards.add(0, card);
        persistCards(cards);
    }

    public List<CardData> loadCards() {
        List<CardData> cards = new ArrayList<>();
        String json = readJson();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                CardData card = new CardData(
                    obj.getString("uid"),
                    obj.optString("rawData", ""),
                    CardData.CardType.valueOf(obj.optString("cardType", "UNKNOWN")),
                    obj.optString("technology", "Unknown")
                );
                card.setName(obj.optString("name", card.getName()));
                card.setNotes(obj.optString("notes", ""));
                card.setCategory(obj.optString("category", "General"));
                cards.add(card);
            }
        } catch (Exception ignored) {}
        return cards;
    }

    public CardData findByUid(String uid) {
        if (uid == null) return null;
        for (CardData card : loadCards()) {
            if (uid.equals(card.getUid())) return card;
        }
        return null;
    }

    public void deleteCard(String uid) {
        List<CardData> cards = loadCards();
        cards.removeIf(c -> c.getUid().equals(uid));
        persistCards(cards);
    }

    private void persistCards(List<CardData> cards) {
        try {
            JSONArray arr = new JSONArray();
            for (CardData card : cards) {
                JSONObject obj = new JSONObject();
                obj.put("uid", card.getUid());
                obj.put("name", card.getName());
                obj.put("rawData", card.getRawData());
                obj.put("cardType", card.getCardType().name());
                obj.put("technology", card.getTechnology());
                obj.put("timestamp", card.getTimestamp());
                obj.put("notes", card.getNotes());
                obj.put("category", card.getCategory());
                arr.put(obj);
            }
            if (encryptionSupported()) {
                prefs.edit().putString(KEY_CARDS_ENC, encrypt(arr.toString()))
                        .remove(KEY_CARDS).apply();
            } else {
                // API < 23 has no Keystore AES support; data remains excluded from backup.
                prefs.edit().putString(KEY_CARDS, arr.toString()).apply();
            }
        } catch (Exception ignored) {}
    }
}
