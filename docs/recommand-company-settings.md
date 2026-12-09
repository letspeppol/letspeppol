# Recommand company settings

In Account → Peppol Settings, **Send** can be enabled on its own. Turning on **Receive** also turns on sending if needed, and sending stays on if receiving cannot be enabled. Turning off receiving leaves sending on. These changes apply as soon as you confirm them; the Account **Save** button is for other settings.

## Register only the enterprise number

Recommand's Belgian defaults create a Peppol address for both the enterprise number (`0208`) and the VAT number (`9925`). We use only `0208`. The VAT number is still passed as company data for invoices and verification.

1. Create the Recommand company with `skipDefaultCompanySetup: true` and `isSmpRecipient: false`.
2. Add the `0208` identifier and all four document types: invoices, credit notes, self-billed invoices, and self-billed credit notes. We add them even for send-only companies so they are ready when receiving is turned on.
3. Verify the signed contract. If a setup step fails, Proxy attempts to delete the new company so registration can be retried.
4. If receiving was requested, check that the `0208` address is free before setting `isSmpRecipient: true`. A conflict or failed lookup leaves the company send-only.

Moving an existing company to Recommand uses the same setup. There is no separate self-billing switch. Receiving registration does not add self-billed document creation to the App editor.

## Update receiving

The App exposes `GET` and `PUT /sapi/company/peppol-registration/settings`. It reads the company ID from the JWT and only admins can update it. Trusted services use `GET` and `PUT /sapi/registry/settings?peppolId=...` on Proxy.

```json
{"receiveDocuments": true}
```

Omit `receiveDocuments` to leave it unchanged. Proxy stores the result in `registry.receive_documents` and uses it for reads. If an update fails and leaves the remote state unknown, the next read checks Recommand again.

## Recommand docs

- [Belgian identifiers and document types](https://docs.recommand.eu/getting-started/belgium/platform/sending-and-receiving)
- [Company setup options](https://docs.recommand.eu/docs/managing-companies)
- [Create a company identifier](https://docs.recommand.eu/reference/company-identifiers/create-company-identifier)
- [Peppol self-billing specification](https://docs.peppol.eu/poacc/self-billing/3.0/bis-sb/)
