package com.ruoyi.bid.core;

import java.util.Map;

public class BidException extends RuntimeException {
    private final int status;
    private final String code;
    private final Map<String, ?> details;

    public BidException(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    public BidException(int status, String code, String message, Map<String, ?> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public int status() { return status; }
    public String code() { return code; }
    public Map<String, ?> details() { return details; }
}
