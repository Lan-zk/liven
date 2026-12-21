package com.example.hotdev;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DemoConfig {

    @Bean
    public String demoBean() {
        return "bean-v2";
    }
}
