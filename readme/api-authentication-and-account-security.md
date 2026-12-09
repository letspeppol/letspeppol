# Browser authentication, OAuth2, and account security

Executable proof: [`RegistrationTest.oauth2AuthorizationCodeWithPkce`](../kyc/src/test/java/org/letspeppol/kyc/controller/RegistrationTest.java) covers browser login and token exchange.

```mermaid
sequenceDiagram
    actor User
    participant UI as Frontend
    participant KYC
    participant API as App or Proxy

    UI->>KYC: GET /kyc/auth/browser/session
    KYC-->>UI: session status + CSRF token
    alt Password, then optional TOTP
        UI->>KYC: POST /kyc/auth/browser/login (form + CSRF)
        opt TOTP or recovery code required
            UI->>KYC: POST /kyc/auth/browser/totp
        end
    else Passkey
        UI->>KYC: POST /kyc/auth/browser/passkeys/authenticate/options
        UI->>KYC: POST /kyc/auth/browser/passkeys/authenticate/verify
    end
    UI->>KYC: GET /kyc/auth/oauth2/authorize (S256 + peppol_id + account_type)
    KYC->>KYC: Validate and persist exact ownership selection
    KYC-->>UI: redirect_uri?code=...&state=...
    UI->>KYC: POST /kyc/auth/oauth2/token (code verifier)
    KYC-->>UI: access_token + id_token, no refresh token
    UI->>API: /sapi/** with Bearer access_token
    API->>KYC: GET /kyc/auth/oauth2/jwks (cached key discovery)

    opt Manage authenticated account security
        UI->>KYC: GET /kyc/sapi/account/ownerships
        UI->>KYC: POST /kyc/sapi/account/ownership
        UI->>KYC: POST /kyc/sapi/password/change
        UI->>KYC: POST /kyc/sapi/totp/setup
        UI->>KYC: POST /kyc/sapi/totp/enable
        UI->>KYC: POST /kyc/sapi/totp/disable
        UI->>KYC: GET /kyc/sapi/totp/status
        UI->>KYC: POST /kyc/sapi/passkeys/register/options
        UI->>KYC: POST /kyc/sapi/passkeys/register/verify
        UI->>KYC: GET /kyc/sapi/passkeys
        UI->>KYC: PUT /kyc/sapi/passkeys/{id}/name
        UI->>KYC: DELETE /kyc/sapi/passkeys/{id}
    end
    opt Recover forgotten password without a session
        UI->>KYC: POST /kyc/api/password/forgot
        UI->>KYC: POST /kyc/api/password/reset
    end
    opt End the OpenID Connect browser session
        UI->>KYC: GET /kyc/auth/browser/logout (id_token_hint)
    end
```

`POST /kyc/sapi/account/ownership` sets `lastUsed` for next time. The token uses the company and role from the authorization request, so changing `lastUsed` in another tab doesn't affect the token exchange. See [switching companies](./swap.md).

Route OAuth2 and OpenID Connect discovery (`/.well-known/**`) to KYC at the issuer URL, not under `/auth/**`.

[API network flows](./api-network-flows.md)
