package com.KimZo2.Back;

import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.global.entity.Member;
import com.KimZo2.Back.global.entity.Role;
import com.KimZo2.Back.global.jwt.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalRoomSmokeTest {
    @Autowired MockMvc mvc;
    @Autowired MemberRepository members;
    @Autowired JwtUtil jwt;

    @Test
    void anonymousRoomListRequiresLogin() throws Exception {
        mvc.perform(get("/room")).andExpect(status().isUnauthorized());
    }

    @Test
    @Transactional
    void localMemberCanReadRoomListFromFrontendOrigin() throws Exception {
        Member member = members.saveAndFlush(Member.builder()
                .provider("github").providerId(UUID.randomUUID().toString())
                .nickname("테스트감자").role(Role.USER).build());
        String token = jwt.createAccessToken(member.getUsername(), member.getNickname(), member.getProvider());
        mvc.perform(get("/room?page=1&size=6")
                        .header("Origin", "http://localhost:3000")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andExpect(jsonPath("$.data.rooms").isArray());
    }
}
