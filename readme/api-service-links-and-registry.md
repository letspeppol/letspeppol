# Service links, registry control, and sponsor invoices

KYC manages service links and calls Proxy to change the Peppol registry. App sends sponsor invoices with a service token and passes the user's token in `X-Acting-User-Authorization`.

Executable proof: [`RegistrationTest`](../kyc/src/test/java/org/letspeppol/kyc/controller/RegistrationTest.java) covers the KYC registry call. [`SponsorInvoiceServiceTest`](../app/backend/src/test/java/org/letspeppol/app/service/SponsorInvoiceServiceTest.java) covers the sponsor invoice call.

```mermaid
sequenceDiagram
    actor Admin
    participant UI as Frontend
    participant App
    participant KYC
    participant Proxy
    participant AP as Access Point

    UI->>KYC: GET /kyc/sapi/linked
    UI->>KYC: POST /kyc/sapi/linked/register
    UI->>KYC: POST /kyc/sapi/linked/unregister
    opt App company setting enables or disables email integration
        UI->>App: PUT /app/sapi/company
        App->>KYC: POST /kyc/sapi/linked/register (forward user token)
        App->>KYC: POST /kyc/sapi/linked/unregister (forward user token)
    end
    KYC->>KYC: POST /kyc/auth/oauth2/token (client_credentials, service)
    KYC->>Proxy: GET or POST /proxy/sapi/registry
    KYC->>Proxy: GET /proxy/sapi/registry/registration-status
    KYC->>Proxy: GET or PUT /proxy/sapi/registry/settings
    KYC->>Proxy: GET /proxy/sapi/registry/receiving-availability
    KYC->>Proxy: PUT /proxy/sapi/registry/unregister
    KYC->>Proxy: PUT /proxy/sapi/registry/allow or /proxy/sapi/registry/reject
    KYC->>Proxy: DELETE /proxy/sapi/registry
    Proxy->>AP: apply registry operation
    opt Authenticated sponsor invoice
        UI->>App: POST /app/sapi/sponsors (user token)
        App->>KYC: POST /kyc/auth/oauth2/token (client_credentials, service)
        App->>Proxy: POST /proxy/sapi/document<br/>Bearer service token + X-Acting-User-Authorization
    end
```

## Send-only and receiving

`/proxy/sapi/registry/registration-status` returns `supportsSendOnly` for the company's current provider, or the default before registration. Account uses that flag, not the provider name, to choose which controls to show.

For separate Send and Receive controls, Account sends `sendOnly=true` to KYC when activating. KYC checks admin access and forwards the flag and signed contract to Proxy. Omitting the flag keeps the provider's default behavior. If Receive was selected, Account enables sending first, then requests receiving through `/proxy/sapi/registry/settings`. A receiving failure leaves sending enabled. Before activation, `/proxy/sapi/registry/receiving-availability` can report a conflict or indicate that the operator needs to set up receiving.

New receiving registrations include invoices and credit notes, both ordinary and self-billed. [Scrada](https://www.scrada.be/peppol/) only needs a network registration for receiving. [Recommand](../docs/recommand-company-settings.md) sets up all four types when it creates the company, then publishes them when needed. [E-Invoice](https://docs.e-invoice.be/admin-api#register-on-peppol) includes self-billing by default; our adapter uses its combined registration only.

For [PHOSS](./phoss-access-point.md#registration-lifecycle), Proxy asks the AP to publish or withdraw the records. `receivingSetupRequired` means the AP's receiver registration API is unavailable. Already accepted deliveries can still be imported after withdrawal; see [`PhossReceivingTest`](../proxy/src/test/java/org/letspeppol/proxy/service/PhossReceivingTest.java).

[API network flows](./api-network-flows.md)
