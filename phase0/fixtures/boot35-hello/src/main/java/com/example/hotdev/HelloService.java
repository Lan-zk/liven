package com.example.hotdev;

import org.springframework.stereotype.Service;

@Service
public class HelloService extends BaseA implements Marker {

    private String tag = "t1";

    public String message() {
        return "v10";
    }

    public String greet(String name) {
        return "hello " + name;
    }

    public String extra() {
        return "extra-" + tag;
    }
}
