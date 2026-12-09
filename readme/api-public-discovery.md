# Public discovery and aggregate statistics

These endpoints don't require a login. App looks up companies in Peppol Directory and caches donation totals. Proxy provides its own registered-company count.

Executable proof: [`PublicApiNetworkFlowTest`](../app/backend/src/test/java/org/letspeppol/app/service/PublicApiNetworkFlowTest.java) and [`StatsControllerTest`](../proxy/src/test/java/org/letspeppol/proxy/controller/StatsControllerTest.java).

```mermaid
sequenceDiagram
    actor Visitor
    participant UI as Frontend or public site
    participant App
    participant Directory as Peppol Directory
    participant Collective as Open Collective
    participant Proxy

    Visitor->>UI: Open public page or registration search
    UI->>App: GET /app/api/sponsors
    UI->>App: GET /app/api/sponsors/contributions
    UI->>App: GET /app/api/stats/donation
    App->>Collective: refresh aggregate donation data (scheduled/cached)
    UI->>App: GET /app/api/peppol-directory?participant=... or ?name=...
    App->>Directory: GET /search/1.0/json
    UI->>Proxy: GET /proxy/api/stats
    Proxy-->>UI: aggregate registered-company count
```

[API network flows](./api-network-flows.md)
