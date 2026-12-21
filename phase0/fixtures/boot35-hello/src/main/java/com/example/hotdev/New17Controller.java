package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class New17Controller {
    @GetMapping("/new17")
    public String new17() {
        return "new17-ok";
    }
}
