package com.KimZo2.Back;

import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.room.repository.RoomStoreRepositoryImpl;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.global.jwt.JwtUtil;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;

import java.lang.reflect.Type;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
abstract class LocalRoomFixture {
    static final String ORIGIN = "http://localhost:3000";
    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired GuestRoom study;
    @Autowired MemberRepository members;
    @Autowired RoomRepository rooms;
    @Autowired JoinRepository joins;
    @Autowired PositionRepository positions;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate db;
    @Autowired JwtUtil jwt;
    @MockitoSpyBean RoomStoreRepositoryImpl store;

    final List<UUID> guestIds = new ArrayList<>();
    private final List<UUID> roomIds = new ArrayList<>();
    private final List<StompSession> sockets = new ArrayList<>();
    private WebSocketStompClient client;

    @AfterEach
    void cleanFixtures() {
        sockets.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
        for (UUID id : guestIds) {
            String room = redis.opsForValue().get(KeyFactory.userRoom(id));
            if (room != null) {
                // Disconnect retains the user for a minute. Explicitly retire only this test identity.
                UUID roomId = UUID.fromString(room);
                var user = new RoomPrincipal(id, "테스트", 1, true, Instant.now().plusSeconds(3600));
                long now = System.currentTimeMillis();
                joins.join(roomId, user, "fixture-cleanup", now);
                joins.leave(roomId, user, "fixture-cleanup", now);
            }
            db.update("delete from guest_sessions where player_id = ?", id);
            db.update("delete from players where id = ? and member_id is null", id);
        }
        if (client != null) client.stop();
        for (UUID id : roomIds) {
            rooms.findById(id).ifPresent(room -> {
                store.discard(room);
                rooms.deleteById(id);
            });
        }
    }

    RoomPrincipal actor(UUID id) {
        return new RoomPrincipal(id, "테스트", 1, false, Instant.now().plusSeconds(3600));
    }

    record Guest(UUID id, Cookie cookie, String nickname) {}

    Guest issue(Cookie... cookies) throws Exception {
        var request = post("/guest/session").header("Origin", ORIGIN).header("X-ON-Guest", "1");
        if (cookies.length > 0) request.cookie(cookies);
        var response = mvc.perform(request).andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(jsonPath("$.isSuccess").value(true)).andReturn().getResponse();
        var profile = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(profile.size()).isEqualTo(3);
        assertThat(profile.path("avatar").asInt()).isEqualTo(1);
        UUID id = UUID.fromString(profile.path("guestId").asText());
        Cookie cookie = response.getCookie("on_session");
        if (cookie != null) {
            guestIds.add(id);
            assertThat(cookie.isHttpOnly()).isTrue();
            assertThat(cookie.getPath()).isEqualTo("/");
            assertThat(cookie.getDomain()).isNull();
            assertThat(response.getHeader("Set-Cookie")).contains("SameSite=Lax");
        } else {
            cookie = cookies[0];
        }
        assertThat(response.getContentAsString()).doesNotContain(cookie.getValue());
        return new Guest(id, cookie, profile.path("nickname").asText());
    }

    String bearer() {
        var member = members.findByProviderAndProviderId("github", "on-local-1").orElseThrow();
        return "Bearer " + jwt.createAccessToken(member.getUsername(), member.getNickname(), member.getProvider());
    }

    String body(String name, boolean hidden, int max) throws Exception {
        return json.writeValueAsString(Map.of("name", name, "maxParticipants", max, "roomTime", 1,
                "roomType", 1, "creatorNickname", "ignored", "isPrivate", hidden, "password", "local-only"));
    }

    UUID create(String name, boolean hidden, int max) throws Exception {
        var result = mvc.perform(post("/room").header("Authorization", bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(body(name, hidden, max)))
                .andExpect(status().isOk()).andReturn().getResponse();
        UUID id = UUID.fromString(json.readTree(result.getContentAsByteArray()).at("/data/roomId").asText());
        roomIds.add(id);
        return id;
    }

    StompSession connect(Guest guest, String bearer) throws Exception {
        if (client == null) {
            // A full 40-person snapshot exceeds the Java client's default 8 KiB text buffer.
            var container = jakarta.websocket.ContainerProvider.getWebSocketContainer();
            container.setDefaultMaxTextMessageBufferSize(64 * 1024);
            var sockJs = new SockJsClient(List.of(new WebSocketTransport(new StandardWebSocketClient(container))));
            sockJs.setHttpHeaderNames("Cookie", "Origin");
            client = new WebSocketStompClient(sockJs);
            client.setMessageConverter(new MappingJackson2MessageConverter());
        }
        var headers = new WebSocketHttpHeaders();
        headers.setOrigin(ORIGIN);
        if (guest != null) headers.add("Cookie", "on_session=" + guest.cookie().getValue());
        var connect = new StompHeaders();
        if (bearer != null) connect.add("Authorization", bearer);
        var connected = new CompletableFuture<StompSession>();
        client.connectAsync("ws://127.0.0.1:" + port + "/ws", headers, connect, new StompSessionHandlerAdapter() {
            @Override
            public void afterConnected(StompSession session, StompHeaders response) {
                connected.complete(session);
            }

            @Override
            public void handleTransportError(StompSession session, Throwable error) {
                connected.completeExceptionally(error);
            }
        }).whenComplete((session, error) -> {
            if (error != null) connected.completeExceptionally(error);
        });
        var socket = connected.get(5, TimeUnit.SECONDS);
        sockets.add(socket);
        return socket;
    }

    BlockingQueue<JsonNode> listen(StompSession session, String destination) {
        var queue = new LinkedBlockingQueue<JsonNode>();
        session.subscribe(destination, new StompFrameHandler() {
            public Type getPayloadType(StompHeaders headers) { return JsonNode.class; }
            public void handleFrame(StompHeaders headers, Object payload) { queue.add((JsonNode) payload); }
        });
        return queue;
    }

    JsonNode join(StompSession session, UUID room, BlockingQueue<JsonNode> queue) throws Exception {
        session.send("/app/room/" + room + "/join", json.createObjectNode());
        return receive(queue);
    }

    JsonNode receive(BlockingQueue<JsonNode> queue) throws Exception {
        JsonNode message = queue.poll(4, TimeUnit.SECONDS);
        assertThat(message).as("STOMP response").isNotNull();
        return message;
    }
}
