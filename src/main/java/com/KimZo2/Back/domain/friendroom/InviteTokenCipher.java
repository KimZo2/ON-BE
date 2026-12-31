package com.KimZo2.Back.domain.friendroom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

@Component
public class InviteTokenCipher {
    private static final String VERSION_PREFIX = "v1:";
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final SecretKey key;

    public InviteTokenCipher(@Value("${app.friend-room.invite-key:}") String encodedKey) {
        this.key = parseKey(encodedKey);
    }

    private static SecretKey parseKey(String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(encodedKey.trim());
            if (decoded.length != KEY_BYTES) return null;
            return new SecretKeySpec(decoded, "AES");
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public boolean isConfigured() {
        return key != null;
    }

    public String generateToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String hashToken(String token) {
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException("Invite token must not be empty");
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public boolean hashesEqual(String leftHex, String rightHex) {
        if (leftHex == null || rightHex == null) return false;
        return MessageDigest.isEqual(
                leftHex.getBytes(StandardCharsets.US_ASCII),
                rightHex.getBytes(StandardCharsets.US_ASCII));
    }

    public String encrypt(UUID roomId, String plaintext) {
        SecretKey activeKey = requireKey();
        if (roomId == null || plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("Room ID and plaintext are required");
        }
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, activeKey, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(roomId.toString().getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[NONCE_BYTES + encrypted.length];
            System.arraycopy(nonce, 0, combined, 0, NONCE_BYTES);
            System.arraycopy(encrypted, 0, combined, NONCE_BYTES, encrypted.length);
            return VERSION_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invite encryption failed");
        }
    }

    public String decrypt(UUID roomId, String ciphertext) {
        SecretKey activeKey = requireKey();
        if (roomId == null || ciphertext == null || !ciphertext.startsWith(VERSION_PREFIX)) {
            throw new IllegalStateException("Invite decryption failed");
        }
        try {
            byte[] combined = Base64.getUrlDecoder().decode(ciphertext.substring(VERSION_PREFIX.length()));
            if (combined.length < NONCE_BYTES + (TAG_BITS / 8) + 1) {
                throw new IllegalStateException("Invite decryption failed");
            }
            byte[] nonce = new byte[NONCE_BYTES];
            System.arraycopy(combined, 0, nonce, 0, NONCE_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, activeKey, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(roomId.toString().getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(combined, NONCE_BYTES, combined.length - NONCE_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Invite decryption failed");
        }
    }

    private SecretKey requireKey() {
        if (key == null) {
            throw new IllegalStateException("Friend room invite key is not configured");
        }
        return key;
    }
}
