package com.example.hotdev;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HelloController {

    private final HelloService helloService;

    public HelloController(HelloService helloService) {
        this.helloService = helloService;
    }

    @GetMapping("/hello2")
    public String hello() {
        return helloService.message();
    }

    @GetMapping("/greet")
    public String greet(@RequestParam(defaultValue = "world") String name) {
        return helloService.greet(name);
    }

    @GetMapping("/version")
    public String version() {
        return "fixture-1";
    }

    @GetMapping("/meta")
    public String meta() {
        java.util.List<String> ifaces = new java.util.ArrayList<>();
        for (Class<?> c : HelloService.class.getInterfaces()) {
            ifaces.add(c.getName());
        }
        java.util.List<String> methods = new java.util.ArrayList<>();
        for (java.lang.reflect.Method m : HelloService.class.getDeclaredMethods()) {
            methods.add(m.getName());
        }
        java.util.List<String> fields = new java.util.ArrayList<>();
        for (java.lang.reflect.Field f : HelloService.class.getDeclaredFields()) {
            fields.add(f.getName());
        }
        return "interfaces=" + ifaces + ";super=" + HelloService.class.getSuperclass().getName()
                + ";methods=" + methods + ";fields=" + fields;
    }
}
