package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class New40Controller {

    @GetMapping("/new40")
    public String new40() {
        return "new40-ok";
    }
}
