package com.ruoyi.bid.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** 投标场景的独立客户端。工具请求交由应用层审核，模型不直接执行工具。 */
@Configuration(proxyBeanMethods = false)
@Profile("ai")
public class BidAiConfiguration {

    @Bean
    public ChatClient bidChatClient(ChatClient.Builder builder) {
        return builder
                .defaultOptions(ToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false)
                        .build())
                .build();
    }
}
