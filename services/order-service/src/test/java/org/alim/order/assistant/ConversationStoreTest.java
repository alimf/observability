package org.alim.order.assistant;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.session.SessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs against the real JDBC session store on H2, with the tables created by the Flyway migration.
 */
@SpringBootTest
class ConversationStoreTest {

    // Spring AI's session service stamps expiresAt with the real clock, so the store's clock must start from real time
    // too. A fixed date broke expiredConversationsAreGoneAndCleanedUp once that date was more than a day in the past.
    private static final Instant NOW = Instant.now();

    @Autowired
    private SessionService sessionService;

    private ConversationStore storeAt(Instant now, int maxTurns) {
        return new ConversationStore(sessionService, Duration.ofDays(7), maxTurns, Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void remembersTurnsInOrder() {

        ConversationStore store = storeAt(NOW, 50);
        UUID customer = UUID.randomUUID();
        String id = store.start(customer);

        store.append(id, "What did I order?", "One order of 42.50, PAID.");
        store.append(id, "When?", "On 8 December.");

        assertThat(store.history(customer, id))
                .extracting(Message::getMessageType, Message::getText)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(MessageType.USER, "What did I order?"),
                        org.assertj.core.groups.Tuple.tuple(MessageType.ASSISTANT, "One order of 42.50, PAID."),
                        org.assertj.core.groups.Tuple.tuple(MessageType.USER, "When?"),
                        org.assertj.core.groups.Tuple.tuple(MessageType.ASSISTANT, "On 8 December."));
    }

    @Test
    void neverReplaysThinkingOrToolSteps() {

        ConversationStore store = storeAt(NOW, 50);
        UUID customer = UUID.randomUUID();
        String id = store.start(customer);

        // Written directly, as another writer to the same session could.
        sessionService.appendMessage(id, new UserMessage("hi"));
        sessionService.appendMessage(id, AssistantMessage.builder()
                .content("Hello!")
                .reasoning(ReasoningPart.of("private reasoning"))
                .build());

        List<Message> history = store.history(customer, id);

        assertThat(history).hasSize(2);
        assertThat(((AssistantMessage) history.get(1)).getReasoning()).isEmpty();
        assertThat(history.get(1).getText()).isEqualTo("Hello!");
    }

    @Test
    void hidesOtherCustomersConversations() {

        ConversationStore store = storeAt(NOW, 50);
        String id = store.start(UUID.randomUUID());

        assertThatThrownBy(() -> store.history(UUID.randomUUID(), id))
                .isInstanceOf(ConversationNotFoundException.class);
        assertThatThrownBy(() -> store.history(UUID.randomUUID(), UUID.randomUUID().toString()))
                .isInstanceOf(ConversationNotFoundException.class);
    }

    @Test
    void expiredConversationsAreGoneAndCleanedUp() {

        UUID customer = UUID.randomUUID();
        String id = storeAt(NOW, 50).start(customer);
        ConversationStore later = storeAt(NOW.plus(Duration.ofDays(8)), 50);

        assertThatThrownBy(() -> later.history(customer, id)).isInstanceOf(ConversationNotFoundException.class);

        later.deleteExpired();
        assertThat(sessionService.findById(id)).isNull();
    }

    @Test
    void limitsTurnsPerConversation() {

        ConversationStore store = storeAt(NOW, 2);
        UUID customer = UUID.randomUUID();
        String id = store.start(customer);
        store.append(id, "one", "1");

        assertThat(store.history(customer, id)).hasSize(2);

        store.append(id, "two", "2");
        assertThatThrownBy(() -> store.history(customer, id)).isInstanceOf(ConversationLimitException.class);
    }
}
