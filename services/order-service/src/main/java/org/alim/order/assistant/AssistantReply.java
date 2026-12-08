package org.alim.order.assistant;

/**
 * One answer from the assistant, and the conversation it belongs to (pass it back to continue).
 */
public record AssistantReply(String conversationId, String reply) {
}
