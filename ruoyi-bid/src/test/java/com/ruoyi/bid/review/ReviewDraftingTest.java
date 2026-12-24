package com.ruoyi.bid.review;

import com.ruoyi.bid.config.BidAiConfiguration;
import com.ruoyi.bid.core.BidAccess;
import com.ruoyi.bid.core.BidContext;
import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.BidTask;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.ruoyi.bid.review.ReviewRules.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReviewDraftingTest {
    private static final String VALID = """
            {"rows":[{"id":"R1","style":"ITEMIZED","refs":["R1-1-2"]}]}
            """;
    private final ChatModel model = mock(ChatModel.class);
    private final BidAccess access = mock(BidAccess.class);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final BidContext context = new BidContext(42, 7, "OWNER", 3, 0, "test");
    private final BidTask task = new BidTask(500, context, Map.of());
    private final Row row = assess(
            parse(new Source(1, 2, 0, "T-3.2 [强制] 响应时间 < 1 秒，工况=私有环境")),
            evidence(new Source(2, 3, 0, "工况=私有环境，响应时间 820 ms，响应时间 830 ms"), null));
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ChatClient> clients = mock(ObjectProvider.class);
    private final ReviewDrafting service = new ReviewDrafting(true, clients, access, db);

    @BeforeEach
    void configure() {
        var client = new BidAiConfiguration().bidChatClient(ChatClient.builder(model));
        when(clients.getIfAvailable()).thenReturn(client);
        when(access.member(42, 7, "test", false)).thenReturn(context);
        when(db.queryForObject(anyString(), eq(Boolean.class), eq(42L), eq(500L), eq(7L), eq(3))).thenReturn(true);
    }

    @AfterEach
    void stop() {
        service.shutdown();
    }

    private ReviewDrafting.Result send(String text) {
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
        return service.draft(task, List.of(row), Set.of(), Duration.ofSeconds(5));
    }

    @Test
    void usesOnlyAllowlistedValuesAndDoesNotSendOriginalText() {
        var result = send(VALID);
        assertEquals("APPLIED", result.metadata().get("reason"));
        assertEquals(1, result.metadata().get("calls"));
        assertEquals("RULES_WITH_AI_DRAFT", result.mode());
        assertTrue(result.rows().get(0).response().contains("（1）响应时间 830 ms"));
        assertSame(row.findings(), result.rows().get(0).findings());
        assertFalse(result.metadata().toString().contains("私有环境"));
        verify(access).permission(7, "review:add");
        verify(access).requireRole(context, "review:add");
        verify(access).active(42);
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        var options = (ToolCallingChatOptions) prompt.getValue().getOptions();
        assertEquals(Boolean.FALSE, options.getInternalToolExecutionEnabled());
        assertEquals(512, options.getMaxTokens());
        String input = prompt.getValue().getUserMessage().getText();
        assertTrue(input.contains("R1-1-2"));
        assertFalse(input.contains("私有环境") || input.contains("830") || input.contains("T-3.2"));
    }

    @Test
    void forgedReferenceAndUnapprovedTextAreRejected() {
        var forged = send(VALID.replace("R1-1-2", "R2-1-2"));
        assertEquals("INVALID_CITATION", forged.metadata().get("reason"));
        assertSame(row, forged.rows().get(0));
        var extra = send(VALID.replace("\"refs\"", "\"answer\":\"承诺永久达标\",\"refs\""));
        assertEquals("INVALID_SCHEMA", extra.metadata().get("reason"));
        assertSame(row, extra.rows().get(0));
    }

    @Test
    void rejectsMalformedDuplicateAndOversizedJson() {
        assertEquals("INVALID_JSON", send("不是 JSON").metadata().get("reason"));
        assertEquals("INVALID_JSON", send(VALID + "{}").metadata().get("reason"));
        assertEquals("INVALID_JSON", send(VALID.replace("\"id\"", "\"id\":\"R1\",\"id\"")).metadata().get("reason"));
        assertEquals("OUTPUT_LIMIT", send("x".repeat(2049)).metadata().get("reason"));
    }

    @Test
    void timeoutKeepsOriginalAndIgnoresLateResults() {
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            return null;
        });
        var result = service.draft(task, List.of(row), Set.of(), Duration.ofMillis(120));
        assertEquals("TIMEOUT", result.metadata().get("reason"));
        assertSame(row, result.rows().get(0));
    }

    @Test
    void toolCallsAreDeclinedEvenWithOtherwiseValidPlan() {
        var request = new AssistantMessage.ToolCall("req", "function", "publish", "{}");
        var message = AssistantMessage.builder().content(VALID).toolCalls(List.of(request)).build();
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(message))));
        var result = service.draft(task, List.of(row), Set.of(), Duration.ofSeconds(5));
        assertEquals("TOOL_REJECTED", result.metadata().get("reason"));
        assertSame(row, result.rows().get(0));
    }

    @Test
    void stalePermissionAndUnsupportedRowsDoNotReachModel() {
        when(access.member(42, 7, "test", false)).thenReturn(new BidContext(42, 7, "OWNER", 4, 0, "test"));
        assertThrows(BidException.class, () -> send(VALID));
        var unsupported = assess(row.clause(), List.of());
        var result = service.draft(task, List.of(unsupported), Set.of(), Duration.ofSeconds(5));
        assertEquals("NO_SUPPORTED_ROWS", result.metadata().get("reason"));
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void disabledOrMissingClientDoesNotCauseFailure() {
        var off = new ReviewDrafting(false, clients, access, db);
        try {
            var disabled = off.draft(task, List.of(row), Set.of(), Duration.ofSeconds(5));
            assertEquals("DISABLED", disabled.metadata().get("reason"));
            verify(clients, never()).getIfAvailable();
        } finally {
            off.shutdown();
        }
        when(clients.getIfAvailable()).thenReturn(null);
        assertEquals("NO_CLIENT", send(VALID).metadata().get("reason"));
        verify(model, never()).call(any(Prompt.class));
    }
}
