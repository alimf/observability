package org.alim.order.api;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import org.alim.common.security.CurrentUser;
import org.alim.order.assistant.OrderAssistant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

/**
 * AI assistant that answers questions about the caller's own orders.
 */
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class ChatController {

    private final OrderAssistant orderAssistant;

    @PostMapping
    public ChatReply chat(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest request) {
        return new ChatReply(orderAssistant.chat(CurrentUser.id(jwt), request.message()));
    }

    public record ChatRequest(@NotBlank @Size(max = 4000) String message) {
    }

    public record ChatReply(String reply) {
    }
}
