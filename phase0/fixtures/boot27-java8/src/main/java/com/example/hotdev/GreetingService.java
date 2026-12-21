package com.example.hotdev;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GreetingService {

    @Transactional
    public String ping() {
        return "pong-1";
    }
}
