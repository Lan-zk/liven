package com.example.hotdev;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class EventService {

    private final AtomicInteger counter = new AtomicInteger();

    @EventListener
    public void on(PingEvent event) {
        counter.incrementAndGet();
    }

    public int count() {
        return counter.get();
    }
}
