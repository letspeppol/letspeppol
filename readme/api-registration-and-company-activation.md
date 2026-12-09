# Registration, identity signing, and company activation

For step-by-step onboarding, see [KYC and registration flows](./kyc.md).

Executable proof: [`RegistrationTest`](../kyc/src/test/java/org/letspeppol/kyc/controller/RegistrationTest.java) covers registration variants and KYC's calls to the registry.

```mermaid
sequenceDiagram
    actor User
    participant UI as Frontend
    participant KYC
    participant Directory as Peppol Directory
    participant Proxy
    participant AP as Access Point

    UI->>KYC: GET /kyc/api/register/company/{peppolId}
    UI->>KYC: POST /kyc/api/register/confirm-company
    KYC-->>User: activation email
    UI->>KYC: POST /kyc/api/register/verify?token=...
    opt Show existing Peppol registrations
        UI->>Directory: via GET /app/api/peppol-directory
    end
    UI->>KYC: POST /kyc/api/identity/sign/prepare
    UI->>KYC: GET /kyc/api/identity/contract/{peppolId}/{directorId}
    UI->>KYC: POST /kyc/api/identity/sign/finalize
    KYC->>KYC: Save signed contract PDF
    opt ADMIN company is eligible for Peppol activation
        KYC->>KYC: POST /kyc/auth/oauth2/token (client_credentials, service)
        KYC->>Proxy: POST /proxy/sapi/registry (includes signedContract)
        Proxy->>AP: register participant
        Proxy->>AP: complete company activation
    end
    UI->>KYC: POST /kyc/api/register/verify-account
    opt Authenticated company management
        UI->>KYC: GET /kyc/sapi/company
        UI->>KYC: GET /kyc/sapi/company/account
        UI->>KYC: GET /kyc/sapi/company/search
        UI->>KYC: GET /kyc/sapi/company/signed-contract
        UI->>KYC: POST /kyc/sapi/company/peppol/register
        UI->>KYC: POST /kyc/sapi/company/peppol/unregister
    end
```

An affiliate starts a request with `POST /kyc/sapi/linked/request-company`. The verification response identifies the requester; there is no separate affiliate approval endpoint.

KYC stores the signed PDF in `CONTRACT_DATA_DIR/contracts` and sends it to Proxy as the Base64 field `signedContract`. If activation fails, KYC keeps the contract for the next attempt.

Executable proof: [`CompanyRegistrationContractTest`](../kyc/src/test/java/org/letspeppol/kyc/service/CompanyRegistrationContractTest.java) covers contract forwarding and retention. [`RecommandServiceTest`](../proxy/src/test/java/org/letspeppol/proxy/service/RecommandServiceTest.java) covers activation and cleanup after failures.

Company admins can request send-only activation with `POST /kyc/sapi/company/peppol/register?sendOnly=true`. KYC forwards both the flag and the stored contract. Omitting the flag keeps the provider's default behavior.

[API network flows](./api-network-flows.md)
