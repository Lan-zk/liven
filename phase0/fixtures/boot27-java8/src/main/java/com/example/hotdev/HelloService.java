package com.example.hotdev;

import org.springframework.stereotype.Service;

@Service
public class HelloService extends BaseA implements Marker {

    private String tag = "t1";
    private int count = 0;

    public String message() {
        return "v8";
    }

    public int count() {
        return count;
    }

    public String greet(String name) {
        return "hello " + name;
    }

    public String extra() {
        return "extra-" + tag;
    }
}
