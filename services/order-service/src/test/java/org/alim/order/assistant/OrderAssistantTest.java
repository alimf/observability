package org.alim.order.assistant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import org.alim.order.api.OrderResponse;
import org.alim.order.api.PageResponse;
import org.alim.order.domain.OrderNotFoundException;
import org.alim.order.domain.OrderStatus;
import org.alim.order.service.OrderService;

import com.anthropic.models.messages.OutputConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderAssistantTest {

    private static final UUID CUSTOMER = UUID.randomUUID();

    @Mock
    private ChatModel chatModel;

    @Mock
    private OrderService orderService;

    @Mock
    private ConversationStore conversations;

    private OrderAssistant assistant;

    @BeforeEach
    void setUp() {
        lenient().when(chatModel.getOptions()).thenReturn(AnthropicChatOptions.builder().build());
        lenient().when(conversations.start(CUSTOMER)).thenReturn("conv-1");
        assistant = new OrderAssistant(ChatClient.builder(chatModel), orderService, conversations,
                "claude-opus-5-5", 16000, "low");
    }

    private void modelAnswers(String text, String stopReason) {
        when(chatModel.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason(stopReason).build()))));
    }

    @Test
    void returnsModelAnswer() {

        modelAnswers("You have 2 orders.", "end_turn");

        AssistantReply reply = assistant.chat(CUSTOMER, null, "How many orders do I have?");

        assertThat(reply).isEqualTo(new AssistantReply("conv-1", "You have 2 orders."));
        verify(conversations).append("conv-1", "How many orders do I have?", "You have 2 orders.");
    }

    @Test
    void continuesConversationWithEarlierTurnsBeforeTheNewMessage() {

        when(conversations.history(CUSTOMER, "conv-7")).thenReturn(List.of(
                new UserMessage("What did I order?"), new AssistantMessage("One order of 42.50.")));
        modelAnswers("It was paid.", "end_turn");

        AssistantReply reply = assistant.chat(CUSTOMER, "conv-7", "Was it paid?");

        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        assertThat(prompt.getValue().getInstructions())
                .filteredOn(message -> message.getMessageType() != MessageType.SYSTEM)
                .extracting(Message::getText)
                .containsExactly("What did I order?", "One order of 42.50.", "Was it paid?");
        assertThat(reply).isEqualTo(new AssistantReply("conv-7", "It was paid."));
        verify(conversations, never()).start(any());
        verify(conversations).append("conv-7", "Was it paid?", "It was paid.");
    }

    @Test
    @SuppressWarnings("removal") // Spring AI deprecates the sampling getters because Claude rejects them; we assert they stay unset.
    void sendsOnlySettingsCurrentClaudeModelsAccept() {

        modelAnswers("ok", "end_turn");
        assistant.chat(CUSTOMER, null, "hi");

        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());

        AnthropicChatOptions options = (AnthropicChatOptions) prompt.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("claude-opus-5-5");
        assertThat(options.getMaxTokens()).isEqualTo(16000);
        assertThat(options.getOutputConfig().effort()).contains(OutputConfig.Effort.LOW);
        // Claude Opus 5.5 rejects sampling parameters and disabled thinking with a 400.
        assertThat(options.getTemperature()).isNull();
        assertThat(options.getTopP()).isNull();
        assertThat(options.getTopK()).isNull();
        assertThat(options.getThinking()).isNull();
        // The order tools are offered to the model.
        assertThat(options.getToolCallbacks()).extracting(callback -> callback.getToolDefinition().name())
                .containsExactlyInAnyOrder("listMyOrders", "getMyOrder");
    }

    @Test
    void repliesPolitelyWhenModelRefuses() {

        modelAnswers("", "refusal");

        assertThat(assistant.chat(CUSTOMER, null, "something not allowed").reply())
                .isEqualTo(OrderAssistant.REFUSAL_REPLY);
        verify(conversations, never()).append(anyString(), anyString(), anyString());
    }

    @Test
    void failsWhenModelReturnsNoText() {

        modelAnswers("  ", "end_turn");

        assertThatThrownBy(() -> assistant.chat(CUSTOMER, null, "hi"))
                .isInstanceOf(AssistantUnavailableException.class);
        verify(conversations, never()).append(anyString(), anyString(), anyString());
    }

    @Test
    void toolsOnlyReadTheBoundCustomersOrders() {

        OrderAssistantTools tools = new OrderAssistantTools(orderService, CUSTOMER);
        UUID orderId = UUID.randomUUID();
        OrderResponse order = new OrderResponse(orderId, CUSTOMER, new BigDecimal("42.50"), OrderStatus.PAID,
                Instant.EPOCH, Instant.EPOCH);
        when(orderService.list(CUSTOMER, 0, 20)).thenReturn(new PageResponse<>(List.of(order), 0, 20, 1, 1));
        when(orderService.get(CUSTOMER, orderId)).thenReturn(order);

        assertThat(tools.listMyOrders(-3).content()).containsExactly(order);
        assertThat(tools.getMyOrder(" " + orderId + " ")).contains("PAID").contains("42.50");
    }

    @Test
    void toolsReportBadOrUnknownIdsToTheModelInsteadOfFailing() {

        OrderAssistantTools tools = new OrderAssistantTools(orderService, CUSTOMER);
        UUID unknown = UUID.randomUUID();
        when(orderService.get(CUSTOMER, unknown)).thenThrow(new OrderNotFoundException(unknown));

        assertThat(tools.getMyOrder("not-a-uuid")).isEqualTo("Invalid order id: not a UUID.");
        assertThat(tools.getMyOrder(unknown.toString())).contains("No order with id " + unknown);
    }
}
