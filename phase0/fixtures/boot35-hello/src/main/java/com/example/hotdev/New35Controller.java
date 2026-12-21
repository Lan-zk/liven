package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class New35Controller {

    @GetMapping("/new35")
    public String new35() {
        return "new35-ok";
    }
}
