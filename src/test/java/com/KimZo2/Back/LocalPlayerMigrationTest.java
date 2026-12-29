package com.KimZo2.Back;

import com.KimZo2.Back.domain.auth.dto.AdditionalSignupRequestDTO;
import com.KimZo2.Back.domain.auth.service.AuthService;
import com.KimZo2.Back.domain.guest.PlayerMigration;
import com.KimZo2.Back.domain.member.repository.MemberPlayerRepository;
import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.domain.member.service.MemberService;
import com.KimZo2.Back.global.entity.Member;
import com.KimZo2.Back.global.entity.Role;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Transactional
@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalPlayerMigrationTest {
    @Autowired JdbcTemplate db;
    @Autowired PlayerMigration migration;
    @Autowired MemberRepository members;
    @Autowired MemberPlayerRepository profiles;
    @Autowired MemberService memberService;
    @Autowired AuthService auth;
    @Autowired EntityManager em;

    private final UUID member = UUID.randomUUID();
    private final UUID valid = UUID.randomUUID();
    private final UUID expired = UUID.randomUUID();

    private void legacySchema() {
        String schema = "fixture_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("create schema " + schema);
        db.execute("set local search_path to " + schema);
        db.execute("""
                create table members (id uuid primary key, nickname varchar(255), avatar integer);
                create table rooms (id uuid primary key, creator_id uuid references members(id));
                create table guest_sessions (id uuid primary key, token_hash varchar(64) not null unique,
                    nickname varchar(255) not null, avatar integer not null, expires_at timestamptz not null);
                """);
        db.update("insert into members values (?, '이전회원', 4)", member);
        db.update("insert into rooms values (?, ?)", UUID.randomUUID(), member);
        db.update("insert into guest_sessions values (?, 'valid', '이전감자', 3, now() + interval '5 days')", valid);
        db.update("insert into guest_sessions values (?, 'expired', '만료감자', 1, now())", expired);
    }

    @Test
    void additiveBackfillPreservesLegacyReadsOwnersAndOnlyLiveCredentialsOnEveryRun() throws Exception {
        legacySchema();
        var before = db.queryForList("select id, token_hash, nickname, avatar, expires_at from guest_sessions order by id");
        var ownership = db.queryForMap("select id, creator_id from rooms");
        migration.run(null);
        migration.run(null);
        assertThat(db.queryForList("select id, token_hash, nickname, avatar, expires_at from guest_sessions order by id"))
                .isEqualTo(before);
        assertThat(db.queryForMap("select id, creator_id from rooms")).isEqualTo(ownership);
        assertThat(db.queryForObject("select p.id from players p join rooms r on r.creator_id = p.member_id", UUID.class))
                .isEqualTo(member);
        assertThat(db.queryForObject("select player_id from guest_sessions where id = ?", UUID.class, valid)).isEqualTo(valid);
        assertThat(db.queryForObject("select player_id from guest_sessions where id = ?", UUID.class, expired)).isNull();
        assertThat(db.queryForObject("select count(*) from players", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("select nickname from players where id = ?", String.class, valid)).isEqualTo("이전감자");
        assertThat(db.queryForObject("select avatar from players where id = ?", Integer.class, valid)).isEqualTo(3);
        assertThat(db.queryForObject("select last_seen_at = now() - interval '48 hours' from players where id = ?",
                Boolean.class, valid)).isTrue();
        // Writes from the old binary, still using the original columns, can be backfilled again.
        UUID another = UUID.randomUUID();
        db.update("""
                insert into guest_sessions (id, token_hash, nickname, avatar, expires_at)
                values (?, 'another', '이전감자', 2, now() + interval '7 days')
                """, another);
        migration.run(null);
        assertThat(db.queryForObject("select player_id from guest_sessions where id = ?", UUID.class, another)).isEqualTo(another);
        assertThat(db.queryForObject("select count(*) from players", Integer.class)).isEqualTo(3);
    }

    @Test
    void conflictingMemberAndGuestIdsRollbackEvenTheSchemaChange() throws Exception {
        legacySchema();
        db.update("insert into guest_sessions values (?, 'conflict', '이전회원', 4, now() + interval '7 days')", member);
        String sql = new ClassPathResource("db/players.sql").getContentAsString(StandardCharsets.UTF_8);
        db.execute((ConnectionCallback<Void>) connection -> {
            var savepoint = connection.setSavepoint();
            try (var stmt = connection.createStatement()) {
                assertThatThrownBy(() -> stmt.execute(sql)).isInstanceOf(SQLException.class)
                        .hasMessageContaining("Ambiguous player identity");
            }
            connection.rollback(savepoint);
            return null;
        });
        assertThat(db.queryForObject("select to_regclass('players')::text", String.class)).isNull();
        assertThat(db.queryForMap("select * from guest_sessions where id = ?", member)).doesNotContainKey("player_id");
        assertThat(db.queryForObject("select count(*) from guest_sessions", Integer.class)).isEqualTo(3);
    }

    @Test
    void newMemberSignupAndProfileChangesStayLinkedWithoutMergingByNickname() {
        var user = members.saveAndFlush(Member.builder().role(Role.GUEST).provider("github")
                .providerId(UUID.randomUUID().toString()).build());
        assertThat(db.queryForObject("select id from players where member_id = ?", UUID.class, user.getId()))
                .isEqualTo(user.getId());
        var dto = new AdditionalSignupRequestDTO();
        dto.setMemberId(user.getId());
        dto.setNickname("감자" + user.getId().toString().substring(0, 6));
        dto.setAgreement(true);
        dto.setBirthday("2000-01-01");
        db.update("insert into players (id, nickname, avatar, last_seen_at) values (?, ?, 9, ?)",
                valid, dto.getNickname(), Timestamp.from(Instant.now()));
        auth.signup(dto);
        em.flush();
        var signedUp = profiles.principal(user.getId(), Instant.now().plusSeconds(60)).orElseThrow();
        assertThat(signedUp.id()).isEqualTo(user.getId());
        assertThat(signedUp.nickname()).isEqualTo(dto.getNickname());
        assertThat(signedUp.avatar()).isEqualTo(1);
        memberService.changeAvatar(user.getId(), 3);
        em.flush();
        assertThat(profiles.principal(user.getId(), Instant.now().plusSeconds(60)).orElseThrow().avatar()).isEqualTo(3);
        assertThat(db.queryForObject("select avatar from players where id = ?", Integer.class, valid)).isEqualTo(9);
    }
}
