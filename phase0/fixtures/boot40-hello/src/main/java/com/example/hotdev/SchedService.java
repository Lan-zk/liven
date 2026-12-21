package com.example.hotdev;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SchedService {

    private final AtomicInteger counter = new AtomicInteger();

    @Scheduled(fixedRate = 2000)
    public void tick() {
        counter.incrementAndGet();
    }

    public int count() {
        return counter.get();
    }
}
