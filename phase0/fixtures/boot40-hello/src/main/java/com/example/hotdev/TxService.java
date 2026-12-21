package com.example.hotdev;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TxService {

    @Transactional
    public String tx() {
        return "tx-ok";
    }
}
