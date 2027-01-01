package com.KimZo2.Back.domain.friendroom;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryCodeGeneratorTest {
    private final RecoveryCodeGenerator generator = new RecoveryCodeGenerator();

    @Test
    void generatesFormattedUnique130BitCrockfordBase32Codes() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            String code = generator.generateDisplayCode();
            assertThat(code).matches("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{2}");
            assertThat(code).doesNotContain("I", "L", "O", "U");
            assertThat(seen.add(code)).isTrue();
            var normalized = generator.normalize(code);
            assertThat(normalized).isPresent();
            assertThat(normalized.get()).hasSize(26);
            String hash = generator.hashNormalized(normalized.get());
            assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
            assertThat(generator.hashRaw(code)).contains(hash);
        }
    }

    @Test
    void normalizesCaseHyphensWhitespaceAndConfusableCharacters() {
        String code = generator.generateDisplayCode();
        String normalized = generator.normalize(code).orElseThrow();
        String messy = "  " + code.toLowerCase().replace("-", "   ")
                .replace('0', 'o')
                .replace('1', 'l') + "\t\n";
        assertThat(generator.normalize(messy)).contains(normalized);
        assertThat(generator.hashRaw(messy)).contains(generator.hashNormalized(normalized));

        String withUpperI = code.replace('1', 'I').replace('0', 'O');
        assertThat(generator.normalize(withUpperI)).contains(normalized);
    }

    @Test
    void rejectsInvalidLengthsCharactersAndNullWithoutLeakingInput() {
        assertThat(generator.normalize(null)).isEmpty();
        assertThat(generator.normalize("")).isEmpty();
        assertThat(generator.normalize("   ")).isEmpty();
        assertThat(generator.normalize("ABCD-EFGH")).isEmpty();
        assertThat(generator.normalize("0000-0000-0000-0000-0000-0000")).isEmpty(); // 24 chars too short
        assertThat(generator.normalize("UUUU-UUUU-UUUU-UUUU-UUUU-UUUU-UU")).isEmpty();
        assertThat(generator.normalize("0000-0000-0000-0000-0000-0000-000")).isEmpty(); // 27 chars too long
        assertThat(generator.normalize("0000-0000-0000-0000-0000-0000-0!")).isEmpty();
        assertThat(generator.hashRaw("not-a-valid-code")).isEmpty();

        assertThatThrownBy(() -> generator.hashNormalized("short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("short");
    }

    @Test
    void comparesHashesConstantTime() {
        String h1 = generator.hashRaw(generator.generateDisplayCode()).orElseThrow();
        String h2 = generator.hashRaw(generator.generateDisplayCode()).orElseThrow();
        assertThat(generator.hashesEqual(h1, new String(h1))).isTrue();
        assertThat(generator.hashesEqual(h1, h2)).isFalse();
        assertThat(generator.hashesEqual(h1, null)).isFalse();
        assertThat(generator.hashesEqual(null, h1)).isFalse();
    }
}
