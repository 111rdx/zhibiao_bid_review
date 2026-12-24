package com.ruoyi.bid.core;

import java.util.Map;

public record BidTask(long id, BidContext context, Map<String, Object> input) {}
