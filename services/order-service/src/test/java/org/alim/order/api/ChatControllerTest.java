package org.alim.order.api;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import org.alim.order.assistant.AssistantReply;
import org.alim.order.assistant.AssistantUnavailableException;
import org.alim.order.assistant.ConversationLimitException;
import org.alim.order.assistant.ConversationNotFoundException;
import org.alim.order.assistant.OrderAssistant;

import com.anthropic.errors.AnthropicException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ChatControllerTest {

    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;

    @Autowired
    private MockMvc mockMvc;

    // Never call the real model API from tests.
    @MockitoBean
    private OrderAssistant orderAssistant;

    private static RequestPostProcessor user(UUID id) {
        return jwt().jwt(token -> token.subject(id.toString()).claim("roles", List.of("USER")));
    }

    @Test
    void answersForTheAuthenticatedUser() throws Exception {

        UUID userId = UUID.randomUUID();
        when(orderAssistant.chat(eq(userId), isNull(), eq("Where is my last order?")))
                .thenReturn(new AssistantReply("c1", "It is PAID."));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(userId))
                        .contentType(JSON)
                        .content("{\"message\": \"Where is my last order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversationId").value("c1"))
                .andExpect(jsonPath("$.reply").value("It is PAID."));
    }

    @Test
    void continuesAConversation() throws Exception {

        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        when(orderAssistant.chat(userId, conversationId.toString(), "And the one before?"))
                .thenReturn(new AssistantReply(conversationId.toString(), "That one was CANCELLED."));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(userId))
                        .contentType(JSON)
                        .content("{\"message\": \"And the one before?\", \"conversationId\": \"" + conversationId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversationId").value(conversationId.toString()))
                .andExpect(jsonPath("$.reply").value("That one was CANCELLED."));
    }

    @Test
    void unknownOrForeignConversationIs404() throws Exception {

        when(orderAssistant.chat(any(), any(), any())).thenThrow(new ConversationNotFoundException("x"));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"hi\", \"conversationId\": \"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CONVERSATION_NOT_FOUND"));
    }

    @Test
    void fullConversationIs409() throws Exception {

        when(orderAssistant.chat(any(), any(), any())).thenThrow(new ConversationLimitException(50));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"hi\", \"conversationId\": \"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONVERSATION_LIMIT_REACHED"));
    }

    @Test
    void rejectsConversationIdThatIsNotAUuid() throws Exception {

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"hi\", \"conversationId\": \"abc\"}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(orderAssistant);
    }

    @Test
    void rejectsRequestsWithoutToken() throws Exception {

        mockMvc.perform(post("/api/v1/chat").contentType(JSON).content("{\"message\": \"hi\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(orderAssistant);
    }

    @Test
    void rejectsBlankMessage() throws Exception {

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("message"));

        verifyNoInteractions(orderAssistant);
    }

    @Test
    void mapsModelApiFailureTo503() throws Exception {

        when(orderAssistant.chat(any(), any(), any())).thenThrow(new AnthropicException("rate limited"));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"hi\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ASSISTANT_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value(
                        "The order assistant is temporarily unavailable, please retry shortly"));
    }

    @Test
    void mapsEmptyAnswerTo503() throws Exception {

        when(orderAssistant.chat(any(), any(), any())).thenThrow(new AssistantUnavailableException("empty"));

        mockMvc.perform(post("/api/v1/chat")
                        .with(user(UUID.randomUUID()))
                        .contentType(JSON)
                        .content("{\"message\": \"hi\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ASSISTANT_UNAVAILABLE"));
    }
}
