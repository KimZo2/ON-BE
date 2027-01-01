package com.KimZo2.Back.domain.friendroom;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;

@Component
public class RecoveryCodeGenerator {
    // 130 random bits (17 bytes = 136 bits, consuming 26 x 5-bit groups) -> exact 26 Crockford Base32 chars (>= 128-bit entropy, zero bias).
    public static final int ENTROPY_BITS = 130;
    public static final int NORMALIZED_LENGTH = 26;
    private static final int RANDOM_BYTES = 17;
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final boolean[] VALID_CHARS = new boolean[128];

    static {
        for (char c : ALPHABET) {
            VALID_CHARS[c] = true;
        }
    }

    private final SecureRandom random = new SecureRandom();

    public String generateDisplayCode() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(NORMALIZED_LENGTH + 6);
        int bitPos = 0;
        for (int i = 0; i < NORMALIZED_LENGTH; i++) {
            if (i > 0 && i % 4 == 0) {
                sb.append('-');
            }
            int byteIdx = bitPos / 8;
            int bitOffset = bitPos % 8;
            int twoBytes = ((bytes[byteIdx] & 0xFF) << 8)
                    | (byteIdx + 1 < bytes.length ? (bytes[byteIdx + 1] & 0xFF) : 0);
            int symbol = (twoBytes >>> (16 - 5 - bitOffset)) & 0x1F;
            sb.append(ALPHABET[symbol]);
            bitPos += 5;
        }
        return sb.toString();
    }

    public Optional<String> normalize(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 64) {
            return Optional.empty();
        }
        StringBuilder out = new StringBuilder(NORMALIZED_LENGTH);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            if (c >= 'a' && c <= 'z') {
                c = (char) (c - ('a' - 'A'));
            }
            if (c == 'I' || c == 'L') {
                c = '1';
            } else if (c == 'O') {
                c = '0';
            }
            if (c >= 128 || !VALID_CHARS[c]) {
                return Optional.empty();
            }
            if (out.length() >= NORMALIZED_LENGTH) {
                return Optional.empty();
            }
            out.append(c);
        }
        if (out.length() != NORMALIZED_LENGTH) {
            return Optional.empty();
        }
        return Optional.of(out.toString());
    }

    public String hashNormalized(String normalized) {
        if (normalized == null || normalized.length() != NORMALIZED_LENGTH) {
            throw new IllegalArgumentException("Invalid recovery code");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public Optional<String> hashRaw(String raw) {
        return normalize(raw).map(this::hashNormalized);
    }

    public boolean hashesEqual(String leftHex, String rightHex) {
        if (leftHex == null || rightHex == null) return false;
        return MessageDigest.isEqual(
                leftHex.getBytes(StandardCharsets.US_ASCII),
                rightHex.getBytes(StandardCharsets.US_ASCII));
    }
}
