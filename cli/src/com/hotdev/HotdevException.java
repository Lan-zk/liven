package com.hotdev;

import java.util.LinkedHashMap;
import java.util.Map;

public final class HotdevException extends RuntimeException {
    public final int exitCode;
    public final Map<String, Object> extra;

    public HotdevException(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
        this.extra = new LinkedHashMap<String, Object>();
    }

    public HotdevException(int exitCode, String message, Map<String, Object> extra) {
        super(message);
        this.exitCode = exitCode;
        this.extra = extra == null ? new LinkedHashMap<String, Object>() : extra;
    }
}
