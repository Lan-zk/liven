package com.example.app;

import com.example.common.Greeter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class AppMain {
    private final Greeter greeter = new Greeter();

    public static void main(String[] args) {
        SpringApplication.run(AppMain.class, args);
    }

    @GetMapping("/hello")
    public String hello() {
        return "app:" + greeter.greet();
    }
}
