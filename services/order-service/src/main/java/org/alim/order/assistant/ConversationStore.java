package org.alim.order.assistant;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;

/**
 * Conversation memory for the order assistant, stored with the Spring AI Session API (JDBC, {@code AI_SESSION*}
 * tables).
 *
 * <p>Only the visible text of each turn is stored and replayed: the user's message and the assistant's final
 * answer. Thinking blocks and tool-call steps are never replayed, and the history is append-only. Current Claude
 * models bind each thinking block to the exact conversation before it, so replaying blocks after trimming or
 * rebuilding history can fail with a 400; replaying none of them is always valid, and an unchanged prefix also
 * keeps the prompt cache effective.
 */
@Component
@Slf4j
public class ConversationStore {

    private final SessionService sessionService;

    private final Duration timeToLive;

    private final int maxTurns;

    private final Clock clock;

    public ConversationStore(
            SessionService sessionService,
            @Value("${app.assistant.conversation-ttl:7d}") Duration timeToLive,
            @Value("${app.assistant.max-turns:50}") int maxTurns,
            Clock clock
    ) {
        this.sessionService = sessionService;
        this.timeToLive = timeToLive;
        this.maxTurns = maxTurns;
        this.clock = clock;
    }

    /**
     * Starts a new conversation owned by the customer.
     */
    public String start(UUID customerId) {

        Session session = sessionService.create(CreateSessionRequest.builder()
                .id(UUID.randomUUID().toString())
                .timeToLive(timeToLive)
                .metadata(SessionAttributes.PRINCIPAL_NAME, customerId.toString())
                .build());

        return session.id();
    }

    /**
     * The earlier turns of the customer's conversation, oldest first.
     *
     * @throws ConversationNotFoundException if it doesn't exist, has expired, or belongs to someone else
     * @throws ConversationLimitException    if it already has the maximum number of turns
     */
    public List<Message> history(UUID customerId, String conversationId) {

        Session session = sessionService.findById(conversationId);
        if (session == null
                || !customerId.toString().equals(SessionAttributes.principalName(session))
                || (session.expiresAt() != null && !session.expiresAt().isAfter(clock.instant()))) {
            // Same response for "missing" and "not yours", so conversation ids can't be probed.
            throw new ConversationNotFoundException(conversationId);
        }

        List<Message> history = sessionService.getMessages(conversationId).stream()
                .map(ConversationStore::visibleText)
                .filter(message -> message != null)
                .toList();

        long turns = history.stream().filter(message -> message.getMessageType() == MessageType.USER).count();
        if (turns >= maxTurns) {
            throw new ConversationLimitException(maxTurns);
        }
        return history;
    }

    /**
     * Records a completed turn. Called only after a successful answer, so failed calls leave no half turn.
     */
    public void append(String conversationId, String userText, String assistantText) {
        sessionService.appendMessage(conversationId, new UserMessage(userText));
        sessionService.appendMessage(conversationId, new AssistantMessage(assistantText));
    }

    @Scheduled(fixedDelayString = "${app.assistant.cleanup-interval:1h}", initialDelayString = "1m")
    void deleteExpired() {
        int deleted = sessionService.deleteExpiredSessions(clock.instant());
        if (deleted > 0) {
            log.info("Deleted {} expired assistant conversations", deleted);
        }
    }

    /**
     * Plain-text copy of a stored user or assistant message; anything else is dropped. Rebuilding the message
     * keeps reasoning parts, tool calls and metadata out of the replayed history.
     */
    private static Message visibleText(Message message) {

        String text = message.getText();
        if (text == null || text.isBlank()) {
            return null;
        }
        return switch (message.getMessageType()) {
            case USER -> new UserMessage(text);
            case ASSISTANT -> new AssistantMessage(text);
            default -> null;
        };
    }
}
