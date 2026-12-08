package org.alim.order.assistant;

import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import org.alim.order.service.OrderService;

import java.util.List;
import java.util.UUID;

import com.anthropic.models.messages.OutputConfig;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import lombok.extern.slf4j.Slf4j;

/**
 * Order assistant backed by Claude through Spring AI. Remembers each conversation through {@link ConversationStore}.
 */
@Service
@Slf4j
public class OrderAssistant {

    static final String REFUSAL_REPLY = "Sorry, I can't help with that request.";

    private static final String SYSTEM_PROMPT = """
            You are the order assistant for an online shop. You help one signed-in customer with questions about
            their own orders: what they ordered, amounts, statuses and dates. Use the tools to look orders up
            instead of guessing; they only return this customer's orders.

            Order statuses: CREATED (payment not finished), PAID, FAILED (payment declined), CANCELLED.
            You can't create, change or cancel orders. If asked to, explain how through the API instead:
            POST /api/v1/orders to create one, PATCH /api/v1/orders/{id} with {"status": "CANCELLED"} to cancel.
            Keep answers short and plain. If a question isn't about the customer's orders, say what you can help with.
            """;

    private final ChatClient chatClient;

    private final OrderService orderService;

    private final ConversationStore conversations;

    public OrderAssistant(
            ChatClient.Builder chatClientBuilder,
            OrderService orderService,
            ConversationStore conversations,
            @Value("${app.assistant.model:claude-opus-5-5}") String model,
            @Value("${app.assistant.max-tokens:16000}") int maxTokens,
            @Value("${app.assistant.effort:low}") String effort
    ) {
        this.orderService = orderService;
        this.conversations = conversations;
        this.chatClient = chatClientBuilder
                .defaultSystem(SYSTEM_PROMPT)
                .defaultOptions(AnthropicChatOptions.builder()
                        .model(model)
                        .maxTokens(maxTokens)
                        // No temperature or thinking settings: current Claude models reject them; effort is the knob.
                        .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.of(effort)).build()))
                .build();
    }

    /**
     * Answers one message. With no conversation id a new conversation starts; otherwise the earlier turns of
     * that conversation (which must belong to the customer) are sent along.
     */
    @WithSpan("order assistant chat")
    public AssistantReply chat(UUID customerId, String conversationId, String message) {

        List<Message> history = conversationId == null ? List.of() : conversations.history(customerId, conversationId);

        String reply = ask(customerId, history, message);
        if (reply == null) {
            // Declined: answer politely and keep the turn out of the history.
            return new AssistantReply(conversationId == null ? conversations.start(customerId) : conversationId,
                    REFUSAL_REPLY);
        }

        String id = conversationId == null ? conversations.start(customerId) : conversationId;
        conversations.append(id, message, reply);
        return new AssistantReply(id, reply);
    }

    /**
     * The model's answer, or {@code null} if it declined.
     */
    private String ask(UUID customerId, List<Message> history, String message) {

        ChatResponse response = chatClient.prompt()
                .messages(history)
                .user(message)
                .tools(new OrderAssistantTools(orderService, customerId))
                .call()
                .chatResponse();

        Generation generation = response == null ? null : response.getResult();
        if (generation == null) {
            throw new AssistantUnavailableException("The assistant returned no answer");
        }

        FinishReasonCategory finish = generation.getMetadata().getFinishReasonCategory();
        if (finish == FinishReasonCategory.FILTERED) {
            log.info("Assistant declined a request (finish reason {})", generation.getMetadata().getFinishReason());
            return null;
        }
        if (finish == FinishReasonCategory.TRUNCATED) {
            log.warn("Assistant reply truncated at max tokens");
        }

        String text = generation.getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new AssistantUnavailableException("The assistant returned an empty answer");
        }
        return text;
    }
}
