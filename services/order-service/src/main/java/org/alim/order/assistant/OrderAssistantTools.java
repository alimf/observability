package org.alim.order.assistant;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import org.alim.order.api.OrderResponse;
import org.alim.order.api.PageResponse;
import org.alim.order.domain.OrderNotFoundException;
import org.alim.order.service.OrderService;

import java.util.UUID;

import lombok.RequiredArgsConstructor;

/**
 * Read-only tools the assistant can call. One instance per request, bound to the authenticated customer, so the
 * model can only ever see that customer's orders (the same ownership rule as the REST API).
 */
@RequiredArgsConstructor
class OrderAssistantTools {

    private static final int PAGE_SIZE = 20;

    private final OrderService orderService;

    private final UUID customerId;

    @Tool(description = "List the current customer's orders, newest first, " + PAGE_SIZE + " per page. "
            + "Returns id, amount, status (CREATED, PAID, FAILED, CANCELLED) and timestamps, plus paging totals.")
    PageResponse<OrderResponse> listMyOrders(
            @ToolParam(description = "Zero-based page number; use 0 for the most recent orders") int page) {

        return orderService.list(customerId, Math.max(page, 0), PAGE_SIZE);
    }

    @Tool(description = "Get one of the current customer's orders by its id (a UUID).")
    String getMyOrder(@ToolParam(description = "The order id, a UUID") String orderId) {

        UUID id;
        try {
            id = UUID.fromString(orderId.trim());
        } catch (IllegalArgumentException e) {
            return "Invalid order id: not a UUID.";
        }

        try {
            return orderService.get(customerId, id).toString();
        } catch (OrderNotFoundException e) {
            return "No order with id " + id + " exists for this customer.";
        }
    }
}
