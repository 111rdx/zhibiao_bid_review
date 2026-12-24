package com.ruoyi.bid.core;

import java.util.Map;

/** 大文件解析、分析、生成均在 prepare 执行。仅持有有效租约者能提交 complete。 */
public interface BidJob {
    String kind();
    Object prepare(BidTask task) throws Exception;
    Map<String, ?> complete(BidTask task, Object prepared);
    default void validateRetry(BidTask failedTask) {}
}
