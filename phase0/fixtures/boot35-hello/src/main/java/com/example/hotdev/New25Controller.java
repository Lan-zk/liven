package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class New25Controller {
    @GetMapping("/new25")
    public String new25() {
        return "new25-ok";
    }
}
