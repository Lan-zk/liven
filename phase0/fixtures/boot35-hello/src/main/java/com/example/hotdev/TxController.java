package com.example.hotdev;

import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TxController {

    private final ApplicationContext ctx;

    public TxController(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @GetMapping("/tx")
    public String tx() {
        Object tx = ctx.getBean(TxService.class);
        Object greeting = ctx.getBean(GreetingService.class);
        return "txProxy=" + AopUtils.isAopProxy(tx) + ";greetingProxy=" + AopUtils.isAopProxy(greeting);
    }
}
