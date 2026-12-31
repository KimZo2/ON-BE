package com.KimZo2.Back.domain.friendroom;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InviteTokenCipherTest {
    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @Test
    void encryptsWithUniqueNonceAndBindsToRoomIdAad() {
        String key = randomKey();
        var cipher = new InviteTokenCipher(key);
        assertThat(cipher.isConfigured()).isTrue();
        UUID roomA = UUID.randomUUID();
        UUID roomB = UUID.randomUUID();
        String token = cipher.generateToken();
        assertThat(token).matches("[A-Za-z0-9_-]{43}");

        String c1 = cipher.encrypt(roomA, token);
        String c2 = cipher.encrypt(roomA, token);
        assertThat(c1).startsWith("v1:");
        assertThat(c1).isNotEqualTo(c2);
        assertThat(c1).doesNotContain(token);
        assertThat(cipher.decrypt(roomA, c1)).isEqualTo(token);
        assertThat(cipher.decrypt(roomA, c2)).isEqualTo(token);

        // Wrong roomId (AAD mismatch) must fail integrity verification.
        assertThatThrownBy(() -> cipher.decrypt(roomB, c1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(token)
                .hasMessageNotContaining(key);

        // Tampered ciphertext must fail integrity verification.
        byte[] raw = Base64.getUrlDecoder().decode(c1.substring("v1:".length()));
        raw[raw.length - 1] ^= 0x01;
        String tampered = "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        assertThatThrownBy(() -> cipher.decrypt(roomA, tampered))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(token);
    }

    @Test
    void missingOrInvalidKeyFailsSafelyWithoutLeakingSecrets() {
        var missing = new InviteTokenCipher("");
        var shortKey = new InviteTokenCipher(Base64.getEncoder().encodeToString(new byte[16]));
        var invalidBase64 = new InviteTokenCipher("not-valid-base64!!!");
        assertThat(missing.isConfigured()).isFalse();
        assertThat(shortKey.isConfigured()).isFalse();
        assertThat(invalidBase64.isConfigured()).isFalse();

        UUID roomId = UUID.randomUUID();
        String token = missing.generateToken();
        assertThatThrownBy(() -> missing.encrypt(roomId, token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(token);
        assertThatThrownBy(() -> missing.decrypt(roomId, "v1:AAAA"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hashesTokensDeterministicallyAndComparesSafely() {
        var cipher = new InviteTokenCipher(randomKey());
        String token = cipher.generateToken();
        String hash = cipher.hashToken(token);
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(cipher.hashesEqual(hash, cipher.hashToken(token))).isTrue();
        assertThat(cipher.hashesEqual(hash, cipher.hashToken(cipher.generateToken()))).isFalse();
    }
}
