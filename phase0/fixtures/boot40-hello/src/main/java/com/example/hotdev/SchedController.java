package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SchedController {

    private final SchedService schedService;

    public SchedController(SchedService schedService) {
        this.schedService = schedService;
    }

    @GetMapping("/sched")
    public String sched() {
        return "count=" + schedService.count();
    }
}
