package com.ruoyi.bid.config;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BidAiConfigurationTest {

    @Test
    void toolRequestsMustReachApplicationBeforeExecution() {
        ChatModel model = mock(ChatModel.class);
        var request = new AssistantMessage.ToolCall("req-1", "function", "lookup", "{}");
        var reply = AssistantMessage.builder().content("").toolCalls(List.of(request)).build();
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(reply))));

        var client = new BidAiConfiguration().bidChatClient(ChatClient.builder(model));
        var response = client.prompt().user("核查证明材料").call().chatResponse();

        var sent = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(sent.capture());
        var options = (ToolCallingChatOptions) sent.getValue().getOptions();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
        assertThat(response.getResult().getOutput().getToolCalls()).containsExactly(request);
    }
}
