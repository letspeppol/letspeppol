# Business-document lifecycle and Peppol transport

App handles editing and validation. Proxy sends documents to the access point. App checks the status and tells Proxy when a document has been downloaded.

Executable proof: [`DocumentNetworkFlowTest`](../app/backend/src/test/java/org/letspeppol/app/service/DocumentNetworkFlowTest.java) covers App-to-Proxy calls. [`AppControllerTest`](../proxy/src/test/java/org/letspeppol/proxy/controller/AppControllerTest.java) checks acting-user authorization.

```mermaid
sequenceDiagram
    actor User
    participant UI as Frontend
    participant App
    participant KYC
    participant Proxy
    participant AP as Peppol Access Point

    UI->>App: POST /app/sapi/document/validate
    UI->>App: GET /app/sapi/document and /{id}, /{id}/details, /{id}/pdf
    UI->>App: POST or PUT /app/sapi/document, /{id}
    UI->>App: PUT /app/sapi/document/{id}/send or /reschedule
    App->>Proxy: POST or PUT /proxy/sapi/document, /{id} (forward user token)
    App->>Proxy: PUT /proxy/sapi/document/{id}/reschedule
    Proxy->>AP: send UBL document
    UI->>App: PUT /app/sapi/document/{id}/read, /paid, /error-seen
    UI->>App: DELETE /app/sapi/document/{id}
    App->>Proxy: DELETE /proxy/sapi/document/{id} when transport cancellation is needed
    loop User refresh or background synchronization
        App->>KYC: POST /kyc/auth/oauth2/token (client_credentials for background jobs)
        App->>Proxy: GET /proxy/sapi/document and /{id}, /{id}/details
        App->>Proxy: POST /proxy/sapi/document/status
        App->>Proxy: PUT /proxy/sapi/document/{id}/downloaded or /downloaded
    end
```

Document route coverage: the grouped App reads and actions include
`/app/sapi/document/{id}/details`, `/app/sapi/document/{id}/pdf`,
`/app/sapi/document/{id}/reschedule`, `/app/sapi/document/{id}/paid`, and
`/app/sapi/document/{id}/error-seen`. Proxy polling includes
`/proxy/sapi/document/{id}/details` and the batch acknowledgement route
`/proxy/sapi/document/downloaded`.

## Download document archives

Archive jobs run in the background. They use the company from the user's access token.

| Request | What it does |
| --- | --- |
| `POST /app/sapi/download-jobs` | Queue a ZIP of finalized UBL documents for a date range. |
| `GET /app/sapi/download-jobs` | List jobs and check their status. |
| `GET /app/sapi/download-jobs/{id}/file` | Download the ZIP when the job is ready. |
| `POST /app/sapi/download-jobs/{id}/retry` | Queue a failed job again. |
| `DELETE /app/sapi/download-jobs/{id}` | Remove the job and its archive. |

## Recommand send authorization failures

If Recommand returns HTTP 401 on a send, Proxy checks `GET /api/v1/companies/{companyId}`. A 404 means the stored registration is stale. Proxy marks that company's local entry as `NONE` and fails the document. It keeps the registration variables for diagnosis and doesn't deregister anything remotely.

For any other lookup result, Proxy keeps the registration and allows three send attempts in total, an hour apart, for up to 24 hours after the first authorization failure. Restarting Proxy doesn't reset the retry count. A successful retry clears it.

App reports final failures through its usual document notifications. In Proxy logs, look for `PEPPOL_SEND_AUTHORIZATION_FAILED` or `PEPPOL_SEND_AUTHORIZATION_RETRY`.

Tests: [`RecommandServiceTest`](../proxy/src/test/java/org/letspeppol/proxy/service/RecommandServiceTest.java),
[`UblDocumentSchedulerServiceTest`](../proxy/src/test/java/org/letspeppol/proxy/service/UblDocumentSchedulerServiceTest.java),
and [`RegistryServiceTest`](../proxy/src/test/java/org/letspeppol/proxy/service/RegistryServiceTest.java).

[API network flows](./api-network-flows.md)
