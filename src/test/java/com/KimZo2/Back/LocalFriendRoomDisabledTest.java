package com.KimZo2.Back;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository;
import com.KimZo2.Back.domain.friendroom.InviteTokenCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalFriendRoomDisabledTest extends LocalRoomFixture {
    @Autowired FriendRoomRepository friendRepo;
    @Autowired InviteTokenCipher cipher;

    @Test
    void friendRoomHttpAndStompAreBlockedByDefaultWhenFeatureFlagIsDisabled() throws Exception {
        Guest guest = issue();
        mvc.perform(post("/guest/rooms").cookie(guest.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "차단테스트", "maxParticipants", 4, "durationHours", 4))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/guest/rooms/mine").cookie(guest.cookie()))
                .andExpect(status().isForbidden());

        UUID roomId = UUID.randomUUID();
        String token = cipher.generateToken();
        Instant now = Instant.now();
        friendRepo.insertFriendRoom(roomId, "비활성방", 4, "club-solo-v1-4", 240, guest.id(), now, null,
                UUID.randomUUID(), cipher.hashToken(token), "v1:placeholder", UUID.randomUUID(), now.plusSeconds(14400));
        try {
            mvc.perform(post("/guest/rooms/" + roomId + "/invite/copy").cookie(guest.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                    .andExpect(status().isForbidden());

            mvc.perform(post("/guest/rooms/" + roomId + "/meeting/extend").cookie(guest.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("meetingId", UUID.randomUUID(), "expectedEndsAt", now.plusSeconds(14400)))))
                    .andExpect(status().isForbidden());

            mvc.perform(post("/guest/rooms/" + roomId + "/owner/recovery-code/reissue").cookie(guest.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                    .andExpect(status().isForbidden());

            mvc.perform(post("/guest/rooms/owner/recover").cookie(guest.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of(
                                    "recoveryCode", "0000-0000-0000-0000-0000-0000",
                                    "operationId", UUID.randomUUID().toString()))))
                    .andExpect(status().isForbidden());

            mvc.perform(get("/guest/rooms/owner/recover/operations/" + UUID.randomUUID()).cookie(guest.cookie()))
                    .andExpect(status().isForbidden());

            var socket = connect(guest, null);
            var queue = listen(socket, "/user/queue/join");
            socket.send("/app/room/" + roomId + "/join", Map.of("inviteToken", token));
            var response = receive(queue);
            assertThat(response.path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");
        } finally {
            db.update("delete from rooms where id = ?", roomId);
        }
    }
}
