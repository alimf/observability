# HTTP requests

Ready-to-run requests for every service, for IntelliJ IDEA's built-in HTTP Client.

| File                      | What's in it                                                                  |
|---------------------------|-------------------------------------------------------------------------------|
| `user-service.http`       | Register, log in, profile, JWKS, error cases, health                           |
| `order-service.http`      | Create / list / get / cancel orders, AI assistant chat, error cases, health    |
| `product-service.http`    | Browse / get / create / update products, lifecycle, error cases, OpenAPI, health |
| `api-gateway.http`        | Gateway health, `X-Request-Id` handling, routing checks                         |
| `observability-stack.http`| Collector, Loki, Prometheus, Alertmanager, Tempo and Grafana checks and queries |

## How to use

1. Start the stack and services (see the main [README](../README.md#quick-start)).
2. Open a `.http` file and pick an environment in the editor toolbar:
   - **gateway**: everything through `:8080`, like a real client
   - **direct**: straight to the service ports (`:8081`, `:8082`, `:8083`)
3. Run **Log in** first. It saves the token, and later requests save `orderId` and `conversationId`, so you can
   run the files top to bottom (or press *Run all*).

Credentials are local-dev defaults in `http-client.env.json`. Put anything secret in
`http-client.private.env.json` (same shape), and keep that file out of Git.
