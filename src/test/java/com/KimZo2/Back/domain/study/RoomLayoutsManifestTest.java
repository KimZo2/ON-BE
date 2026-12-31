package com.KimZo2.Back.domain.study;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;

import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class RoomLayoutsManifestTest {
    static final String EXPECTED_SHA256 = "c4fdb21a9db0056df0c1acfef08eb0797ebc83fb16f3322cdbc41fee3400af2a";

    @Test
    void bundledManifestMatchesFeSha256AndValidatesAllCapacities2To12() throws Exception {
        var resource = new ClassPathResource("layouts/club-solo-v1.json");
        assertThat(resource.exists()).isTrue();
        byte[] raw = resource.getContentAsByteArray();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        assertThat(sha256).isEqualTo(EXPECTED_SHA256);

        var layouts = new RoomLayouts(new ObjectMapper(), new DefaultResourceLoader(),
                "classpath:layouts/club-solo-v1.json");
        assertThat(layouts.schoolPublic().layoutId()).isEqualTo("school-public-v1");
        assertThat(layouts.schoolPublic().capacity()).isEqualTo(40);
        assertThat(layouts.schoolPublic().enforceFullRestLimit()).isTrue();

        for (int cap = 2; cap <= 12; cap++) {
            String id = RoomLayouts.friendSoloLayoutId(cap);
            assertThat(layouts.hasFriendSoloLayout(cap)).isTrue();
            RoomLayout layout = layouts.require(id);
            assertThat(layout.layoutId()).isEqualTo(id);
            assertThat(layout.capacity()).isEqualTo(cap);
            assertThat(layout.enforceFullRestLimit()).isFalse();
            assertThat(layout.width()).isPositive();
            assertThat(layout.height()).isEqualTo(992.0);
            assertThat(layout.accessRadius()).isEqualTo(80.0);
            assertThat(layout.inBounds(layout.spawnX(), layout.spawnY())).isTrue();
            assertThat(layout.inBounds(-1, layout.spawnY())).isFalse();
            assertThat(layout.inBounds(layout.width() + 1, layout.spawnY())).isFalse();
            assertThat(layout.inBounds(layout.spawnX(), layout.height() + 1)).isFalse();
            assertThat(layout.seats()).hasSize(cap);
            for (int seatId = 1; seatId <= cap; seatId++) {
                RoomLayout.SeatPoint seat = layout.seats().get(seatId);
                assertThat(seat).isNotNull();
                assertThat(layout.inBounds(seat.x(), seat.y())).isTrue();
                assertThat(layout.inBounds(seat.accessX(), seat.accessY())).isTrue();
                assertThat(layout.near(seatId, seat.accessX(), seat.accessY())).isTrue();
                assertThat(layout.near(seatId, seat.accessX() + layout.accessRadius(), seat.accessY())).isTrue();
                assertThat(layout.near(seatId, seat.accessX() + layout.accessRadius() + 0.1, seat.accessY())).isFalse();
            }
            assertThat(layout.near(0, layout.spawnX(), layout.spawnY())).isFalse();
            assertThat(layout.near(cap + 1, layout.spawnX(), layout.spawnY())).isFalse();
        }
    }
}
