package com.ruoyi.bid.core;

import java.util.Map;

/** 仅从登录态和项目成员表生成，不接受客户端指定操作人。 */
public record BidContext(long projectId, long userId, String role, int knowledgeRevision,
                         int lockVersion, String traceId) {
    public void checkRevision(int expected) {
        if (knowledgeRevision != expected) {
            throw new BidException(409, "KNOWLEDGE_CHANGED", "项目依据已更新，请按新版本重新审查。",
                    Map.of("expectedRevision", expected, "currentRevision", knowledgeRevision));
        }
    }
}
