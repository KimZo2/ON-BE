package com.KimZo2.Back.domain.guest;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
@Profile("local")
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class PlayerMigration implements ApplicationRunner {
    private final JdbcTemplate db;

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws IOException {
        // Execute the entire PostgreSQL script, including its dollar-quoted blocks, as one unit.
        db.execute(new ClassPathResource("db/players.sql").getContentAsString(StandardCharsets.UTF_8));
        db.execute(new ClassPathResource("db/study.sql").getContentAsString(StandardCharsets.UTF_8));
        db.execute(new ClassPathResource("db/friend_rooms.sql").getContentAsString(StandardCharsets.UTF_8));
    }
}
