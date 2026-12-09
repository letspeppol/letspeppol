# API network flows

See [Swagger UI](https://be.letspeppol.org/api-docs.html) for request and response schemas. The paths here include the public `/kyc`, `/app`, or `/proxy` prefix. Omit the prefix when calling a service directly on the container network.

For company onboarding examples, see [KYC and registration flows](./kyc.md).

## API boundaries

| Family | Exposure | Authentication |
| --- | --- | --- |
| `/api/**` | Public | None |
| `/auth/browser/**` | Browser authentication surface | Anonymous/session cookie depending on login stage; CSRF on mutations |
| `/auth/oauth2/**` | OAuth2 protocol surface | Endpoint-specific browser session, PKCE, or OAuth2 client authentication |
| `/auth/oidc/**` | OpenID Connect protocol surface | Bearer access token |
| `/.well-known/**` | OAuth2/OIDC discovery | Public; location is derived from the configured issuer |
| `/sapi/**` | Protected API | KYC JWT; endpoint determines user or `service` scope |

Services check each KYC JWT's signature using `/kyc/auth/oauth2/jwks`, as well as its expiry, `letspeppol-api` audience, and issuer. The browser app does not use password or refresh-token grants.

## Flows

1. [Browser authentication, OAuth2, and account security](./api-authentication-and-account-security.md)
2. [Registration, identity signing, and company activation](./api-registration-and-company-activation.md)
3. [Public discovery and aggregate statistics](./api-public-discovery.md)
4. [Application profile and master data](./api-application-profile-and-master-data.md)
5. [Business-document lifecycle and Peppol transport](./api-document-lifecycle.md)
6. [Service links, registry control, and sponsor invoices](./api-service-links-and-registry.md)

When adding a public or protected endpoint, update the matching page. `OpenApiDocumentationTest` checks that the linked pages name every non-hidden route, include a diagram, and reference a test.
