package org.alim.order.assistant;

public class ConversationNotFoundException extends RuntimeException {

    public ConversationNotFoundException(String conversationId) {
        super("Conversation " + conversationId + " not found");
    }
}
