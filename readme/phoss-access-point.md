# PHOSS access point

PHOSS is an optional Peppol provider for Proxy. It sends BIS Billing invoices and receives invoices and credit notes, including self-billing. It does not send credit notes or self-billed documents yet.

## Configure Proxy

| Variable | Value |
| --- | --- |
| `PHOSS_ENABLED` | `true` to load the adapter (off by default) |
| `PEPPOL_ACCESS_POINT` | `PHOSS` to use it for new companies; existing companies stay on their current provider |
| `PHOSS_AP_URL` | Base URL of the AP API |
| `PHOSS_TOKEN_FILE` | File containing the AP token |

Set these on Proxy, not App or the UI. Mount the token read-only and use HTTPS outside the lab. The token grants access to the whole AP. Use an AP whose pull queue is dedicated to this Proxy: Proxy imports valid deliveries for any recipient in that queue. Proxy does not need the SMP URL or credentials.

For receiving, use an AP build with the native REST pull API and set `forwarding.mode=pull`. Don't switch a running AP from push to pull with deliveries still queued. Stop traffic, drain the queue, then change the mode on every AP instance sharing the database.

## Registration lifecycle

**Send** in Account creates a local registration without publishing anything. **Receive** also enables sending if needed. If receiving setup fails, sending stays on. Receiving needs SMP metadata for four document types: invoices, credit notes, self-billed invoices, and self-billed credit notes.

With the receiver registration API enabled on our [phoss-ap fork](https://github.com/letspeppol/phoss-ap), Proxy sends the Peppol ID and four document/process pairs to `PUT /api/receivers/{peppolId}`. The AP uses its configured AS4 URL and certificate to publish the records on phoss-smp. Turning **Receive** off calls `DELETE` on the same AP route. Proxy never writes to the SMP or needs its credentials.

Enable receiver checks on the AP and set `peppol.smp.url` to its Peppol-mode SMP. Set `peppol.receiver-registration.smp-token-file` to a mounted SMP writer token file and `peppol.receiver-registration.technical-contact-url` to the operator's support URL. Keep the existing `X-Token` AP API private to trusted backend callers. Configure SML registration on the SMP, not Proxy; leave it off only in an isolated lab.

Use a single provisioning writer for the AP's managed SMP groups. The AP won't adopt existing groups and removes only groups it owns. The availability check only checks the configured SMP; publication can still fail if the ID is registered elsewhere. Already accepted deliveries are still imported after withdrawal. After an unclear result, check both the SMP and SML before retrying. If you tried the earlier Proxy-managed writer, have the operator withdraw its group before switching that company to AP-managed receiving.

Older AP builds can still send and import deliveries if they support native pull. New receiving activations (including re-enabling) need the receiver registration API. For manually provisioned receivers, the operator must withdraw the SMP records to stop new delivery attempts.

## Delivery and retries

**Sending.** Proxy saves the submission identity in `proxy.phoss_submission` before posting the SBD to the AP. If the result is unclear, it polls the AP instead of posting again. If the AP keeps returning 404 for that identity, check whether it accepted the invoice before resetting anything or sending a replacement. Keep those database rows to preserve duplicate protection. PHOSS handles AS4 retries; a retryable failure or HTTP 422 can still complete later. A missing receipt in Proxy isn't a rejection: check the AP logs and receipt there.

**Receiving.** The scheduler polls every five minutes by default (`scheduler.receive.delay-ms`). Proxy lists deliveries with `GET /api/inbound/pull`, fetches `/{transactionID}/payload`, and posts `/{transactionID}/ack` only after the inbox transaction commits. For payload and ACK, use the pull item's uppercase `ID`, not its SBDH instance ID. Self-billed documents route from buyer to supplier.

A failed ACK is retried without another inbox entry. Keep the saved AP identities and document hashes while the AP might replay deliveries. Unrecognized or failed deliveries remain pending without blocking later ones; check old pending items and Proxy warnings. An AS4 receipt confirms receipt by the AP, not import by Proxy. The AP can commit an ACK and crash before running callbacks; retrying the ACK won't run those callbacks again.

## Local smoke test

The lab assumes an existing internal `phoss-local` Docker network with AP and SMP containers. Host processes from `devenv up` can't resolve those Docker names. Don't publish the AP or SMP ports to work around that.

- To use PHOSS in the full local Docker stack, add [`docker-compose.phoss.yml`](../docker/local/docker-compose.phoss.yml) to the normal Compose command.
- To test transport on its own, use [`dev/phoss/compose.yml`](../dev/phoss/compose.yml). It starts a separate Proxy, database, and JWT fixture with no published ports. The fixture is for the isolated lab only; it is not KYC.

From the repo root, in `devenv shell`, point `PHOSS_TOKEN_FILE` at a private file containing the lab AP token, and `PHOSS_SAMPLE_SBD` at an existing lab sample. Then run:

```sh
./proxy/gradlew -p proxy bootJar phossLabLibraries
docker compose -f dev/phoss/compose.yml up -d
```

Use a new evidence directory each time. The receiver below is an example; use an ID registered in your lab SMP and a different sender to avoid Proxy's internal shortcut.

```sh
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
docker compose -f dev/phoss/compose.yml exec proxy java --class-path '/support/libs/*' /support/LabSupport.java smoke \
  "/state/evidence/send-$RUN_ID" 9915:phoss-ap-test-sender 9915:localhost-8080
```

For native pull, use an AP with pull and receiver registration enabled. Set `PHOSS_AP_URL` and `PHOSS_TOKEN_FILE` to that AP, recreate the lab Proxy, and run `native-smoke` with fresh lab IDs. The helper enables receiving through Proxy before sending and checks the inbox and ACK. Allow up to six minutes with the default polling interval.

For the outbound-only smoke test on an older AP, `dev/phoss/register-receiver.sh` can publish an invoice endpoint for a new lab ID without SML. Set `PHOSS_AP_CERT` to the lab AP's public PEM and `SMP_CREDENTIALS_FILE` to a private curl netrc file for `machine smp`.

Local runs verified signed and encrypted AS4 delivery and native pull using the real Proxy. Automated registration tests use AP and SMP HTTP fixtures and cover all four requested profiles. The lab bypasses outbound SMP discovery in TEST loopback and does not verify public discovery, production SML registration, or live self-billing delivery. Evidence is under `.devenv/state/phoss-test/evidence/`.
