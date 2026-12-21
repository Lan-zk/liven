package com.example.hotdev;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BeanController {

    private final String demoBean;

    public BeanController(@Qualifier("demoBean") String demoBean) {
        this.demoBean = demoBean;
    }

    @GetMapping("/bean")
    public String bean() {
        return demoBean;
    }
}
