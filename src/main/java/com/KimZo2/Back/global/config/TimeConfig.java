package com.KimZo2.Back.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class TimeConfig {
    @Bean
    public Clock serverClock() {
        return Clock.systemUTC();
    }
}
