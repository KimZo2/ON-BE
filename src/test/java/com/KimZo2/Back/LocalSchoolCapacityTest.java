package com.KimZo2.Back;

import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.messaging.simp.stomp.StompSession;

import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalSchoolCapacityTest extends LocalRoomFixture {
    private record Client(Guest guest, StompSession session, BlockingQueue<JsonNode> approvals) {}
    private record Listener(Client client, UUID room, BlockingQueue<JsonNode> updates,
                            BlockingQueue<JsonNode> acks, BlockingQueue<JsonNode> snapshots) {}

    private JsonNode directory(Client client) throws Exception {
        var result = mvc.perform(get("/room?page=1&size=6").cookie(client.guest().cookie()))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(result.getContentAsByteArray()).at("/data/rooms");
    }

    private UUID firstChoice(Client client) throws Exception {
        return UUID.fromString(directory(client).get(0).path("roomId").asText());
    }

    private void enter(Client client, UUID room, Map<Client, UUID> admitted) throws Exception {
        var result = join(client.session(), room, client.approvals());
        assertThat(result.path("message").asText()).isEqualTo("OK");
        admitted.put(client, room);
    }

    @Test
    void oneHundredLiveSocketsShareThreeSchoolsWithOneWinnerForTheFortiethPlace() throws Exception {
        var clients = new ArrayList<Client>();
        var admitted = new LinkedHashMap<Client, UUID>();
        for (int i = 0; i < 100; i++) {
            var guest = issue();
            var socket = connect(guest, null);
            clients.add(new Client(guest, socket, listen(socket, "/user/queue/join")));
        }
        // Start in the second room to distinguish busy-room priority from configuration order.
        UUID busy = study.ids().get(1);
        Map<UUID, Integer> baseline = new HashMap<>();
        for (var id : study.ids()) {
            baseline.put(id, Math.toIntExact(redis.opsForSet().size(KeyFactory.roomMembers(id))));
        }
        int existing = baseline.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(existing).as("100 free test places required, preserving other local sessions").isLessThanOrEqualTo(20);
        int beforeRace = 39 - baseline.get(busy);
        for (int i = 0; i < beforeRace; i++) enter(clients.get(i), busy, admitted);
        var contenders = clients.subList(beforeRace, beforeRace + 2);
        for (var client : contenders) assertThat(firstChoice(client)).isEqualTo(busy);
        for (var client : contenders) client.session().send("/app/room/" + busy + "/join", Map.of());
        var results = new HashMap<String, Client>();
        for (var client : contenders) results.put(receive(client.approvals()).path("message").asText(), client);
        assertThat(results.keySet()).containsExactlyInAnyOrder("OK", "FULL");
        var winner = results.get("OK");
        var loser = results.get("FULL");
        admitted.put(winner, busy);
        assertThat(firstChoice(winner)).isEqualTo(busy);
        assertThat(join(winner.session(), busy, winner.approvals()).path("message").asText()).isEqualTo("ALREADY");
        UUID second = firstChoice(loser);
        assertThat(second).isNotEqualTo(busy);
        enter(loser, second, admitted);
        // Manual selection receives FULL without redirecting or removing the previous membership.
        assertThat(join(loser.session(), busy, loser.approvals()).path("message").asText()).isEqualTo("FULL");
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(loser.guest().id()))).isEqualTo(second.toString());
        int start = beforeRace + 2;
        for (int i = start; i < clients.size(); i++) {
            var client = clients.get(i);
            enter(client, firstChoice(client), admitted);
        }
        assertThat(admitted).hasSize(100);
        assertThat(clients.stream().allMatch(c -> c.session().isConnected())).isTrue();
        var listing = directory(winner);
        assertThat(listing.findValuesAsText("roomCurrentPersonCnt"))
                .containsExactlyInAnyOrder("40", "40", Integer.toString(20 + existing));
        var listeners = new ArrayList<Listener>();
        admitted.forEach((client, room) -> listeners.add(new Listener(client, room,
                listen(client.session(), "/topic/room/" + room + "/pos"),
                listen(client.session(), "/user/queue/move-ack"),
                listen(client.session(), "/user/queue/pos-snapshot"))));
        for (var listener : listeners) listener.client().session().send("/app/room/" + listener.room() + "/sync", Map.of());
        Map<UUID, double[]> origins = new HashMap<>();
        for (var listener : listeners) {
            var snapshot = receive(listener.snapshots());
            int count = Collections.frequency(admitted.values(), listener.room()) + baseline.get(listener.room());
            assertThat(snapshot.path("positions").size()).isEqualTo(count);
            for (var pos : snapshot.path("positions")) {
                if (listener.client().guest().id().toString().equals(pos.path("userId").asText())) {
                    origins.put(listener.client().guest().id(),
                            new double[]{pos.path("x").asDouble(), pos.path("y").asDouble()});
                    break;
                }
            }
        }
        long startNs = System.nanoTime();
        for (int seq = 1; seq <= 10; seq++) {
            for (var listener : listeners) {
                double[] origin = origins.get(listener.client().guest().id());
                listener.client().session().send("/app/room/" + listener.room() + "/move",
                        Map.of("x", origin[0], "y", origin[1], "seq", seq,
                                "direction", seq % 2 == 0 ? "left" : "right",
                                "isMoving", seq < 10, "jumping", false));
            }
            if (seq < 10) TimeUnit.MILLISECONDS.sleep(100);
        }
        for (var listener : listeners) {
            for (int seq = 1; seq <= 10; seq++) {
                var ack = receive(listener.acks());
                assertThat(ack.path("code").asText()).isEqualTo("OK");
                assertThat(ack.path("appliedSeq").asLong()).isEqualTo(seq);
            }
            Set<String> expected = new HashSet<>();
            admitted.forEach((client, room) -> {
                if (room.equals(listener.room())) expected.add(client.guest().id().toString());
            });
            while (!expected.isEmpty()) {
                var batch = receive(listener.updates());
                assertThat(batch.path("roomId").asText()).isEqualTo(listener.room().toString());
                for (var update : batch.path("updates")) {
                    if (update.path("seq").asLong() == 10 && !update.path("isMoving").asBoolean()) {
                        expected.remove(update.path("userId").asText());
                    }
                }
            }
        }
        System.out.printf("100 live SockJS clients, 1000 moves and final positions delivered in %d ms, baseline %d%n",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs), existing);
        admitted.forEach((client, room) -> client.session().send("/app/room/" + room + "/leave", Map.of()));
        baseline.forEach((room, count) -> await().until(() -> redis.opsForSet().size(KeyFactory.roomMembers(room)) == count.longValue()));
    }
}
