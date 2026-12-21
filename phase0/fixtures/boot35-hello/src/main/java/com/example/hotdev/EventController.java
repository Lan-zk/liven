package com.example.hotdev;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EventController {

    private final ApplicationEventPublisher publisher;
    private final EventService eventService;

    public EventController(ApplicationEventPublisher publisher, EventService eventService) {
        this.publisher = publisher;
        this.eventService = eventService;
    }

    @GetMapping("/event")
    public String event() {
        publisher.publishEvent(new PingEvent("ping"));
        return "count=" + eventService.count();
    }
}
