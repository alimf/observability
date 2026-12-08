package org.alim.order.assistant;

public class ConversationLimitException extends RuntimeException {

    public ConversationLimitException(int maxTurns) {
        super("This conversation reached its limit of " + maxTurns + " messages; start a new conversation");
    }
}
