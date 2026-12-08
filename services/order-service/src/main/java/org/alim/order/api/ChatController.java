package org.alim.order.api;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import org.alim.common.security.CurrentUser;
import org.alim.order.assistant.AssistantReply;
import org.alim.order.assistant.OrderAssistant;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

/**
 * AI assistant that answers questions about the caller's own orders. Send the returned {@code conversationId}
 * with the next message to continue the same conversation; leave it out to start a new one.
 */
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class ChatController {

    private final OrderAssistant orderAssistant;

    @PostMapping
    public AssistantReply chat(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest request) {

        String conversationId = request.conversationId() == null ? null : request.conversationId().toString();
        return orderAssistant.chat(CurrentUser.id(jwt), conversationId, request.message());
    }

    /**
     * @param conversationId optional; a UUID returned by an earlier reply
     */
    public record ChatRequest(@NotBlank @Size(max = 4000) String message, UUID conversationId) {
    }
}
