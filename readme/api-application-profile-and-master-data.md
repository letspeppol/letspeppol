# Application profile and master data

Executable proof: [`CompanyNetworkFlowTest`](../app/backend/src/test/java/org/letspeppol/app/service/CompanyNetworkFlowTest.java) covers loading a company profile from KYC. [`PeppolRegistrationNetworkFlowTest`](../app/backend/src/test/java/org/letspeppol/app/service/PeppolRegistrationNetworkFlowTest.java) covers the separate registry lookup in Proxy.

```mermaid
sequenceDiagram
    actor User
    participant UI as Frontend
    participant App
    participant KYC
    participant Proxy

    UI->>App: GET or PUT /app/sapi/company
    opt App has not cached the company profile
        App->>KYC: GET /kyc/sapi/company (forward user token)
    end
    opt Account page reads the current Access Point
        UI->>App: GET /app/sapi/company/peppol-registration (user token)
        App->>KYC: POST /kyc/auth/oauth2/token (client_credentials, service)
        App->>Proxy: GET /proxy/sapi/registry/registration-status?peppolId=JWT company (service token)
        App-->>UI: current registration and provider capabilities
    end
    UI->>App: GET, POST, PUT, DELETE /app/sapi/partner and /search
    UI->>App: GET, POST, PUT, DELETE /app/sapi/product
    UI->>App: GET, POST, PUT, DELETE /app/sapi/product-category
    Note right of App: Category reads also include /all and /{id}
    UI->>App: POST /app/sapi/invoice-vat-reason-selection
    UI->>App: GET /app/sapi/welcome-notifications
    UI->>App: GET /app/sapi/stats/account
    opt Accountant/customer relationship
        UI->>App: POST /app/sapi/accountant/link-customer
        UI->>App: POST /app/sapi/accountant/confirm-customer-link
        UI->>App: GET /app/sapi/accountant/customers
        UI->>App: GET /app/sapi/accountant/documents
    end
```

Item and search routes: `/app/sapi/partner/search`, `/app/sapi/partner/{id}`, `/app/sapi/product/{id}`, `/app/sapi/product-category/all`, and `/app/sapi/product-category/{id}`.

Account also uses `/app/sapi/company/peppol-registration/settings` and `/app/sapi/company/peppol-registration/receiving-availability`. App takes the company ID from the JWT. A missing registration returns `accessPoint: NONE`; a failed Proxy lookup returns 503. See [registry settings](./api-service-links-and-registry.md#send-only-and-receiving).

[API network flows](./api-network-flows.md)
