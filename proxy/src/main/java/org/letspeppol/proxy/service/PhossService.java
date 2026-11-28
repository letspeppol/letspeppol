package org.letspeppol.proxy.service;

import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.dto.RegistrationRequest;
import org.letspeppol.proxy.dto.StatusReport;
import org.letspeppol.proxy.dto.recommand.PeppolReceipt;
import org.letspeppol.proxy.exception.ConflictException;
import org.letspeppol.proxy.exception.SendDocumentException;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.model.DocumentDirection;
import org.letspeppol.proxy.model.Registry;
import org.letspeppol.proxy.model.UblDocument;
import org.letspeppol.proxy.repository.RegistryRepository;
import org.letspeppol.proxy.repository.UblDocumentRepository;
import org.letspeppol.proxy.util.HashUtil;
import org.letspeppol.proxy.util.PhossEnvelope;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Slf4j
public class PhossService implements AccessPointServiceInterface {
    private final WebClient ap;
    private final PhossSubmissionStore submissions;
    private final RegistryRepository registries;
    private final ObjectMapper json;
    private final PhossSmpClient smp;
    private final UblDocumentRepository documents;
    private final UblDocumentReceiverService receiver;
    private final TransactionTemplate transactions;

    public PhossService(@Qualifier("phossApWebClient") WebClient ap, PhossSubmissionStore submissions,
                        RegistryRepository registries, ObjectMapper json, PhossSmpClient smp,
                        UblDocumentRepository documents, UblDocumentReceiverService receiver,
                        PlatformTransactionManager transactionManager) {
        this.ap = ap;
        this.submissions = submissions;
        this.registries = registries;
        this.json = json;
        this.smp = smp;
        this.documents = documents;
        this.receiver = receiver;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override public AccessPoint getType() { return AccessPoint.PHOSS; }

    @Override
    public void validateRegistration(String peppolId, RegistrationRequest data) {
        PhossEnvelope.requireParticipant(peppolId);
        if (data == null || data.country() == null || !data.country().matches("[A-Z]{2}")) {
            throw new IllegalArgumentException("PHOSS requires an uppercase two-letter C1 country");
        }
    }

    /** This is a local send-only association, not an SMP registration or public Peppol activation. */
    @Override
    public void register(Registry registry, RegistrationRequest data) {
        validateRegistration(registry.getPeppolId(), data);
        registry.setVariables(Map.of("c1Country", data.country(), "registrationMode", "send-only"));
        registry.setReceiveDocuments(false);
    }

    @Override public void unregister(String peppolId, Map<String, Object> variables) {
        // Only the caller's local association is removed. No remote metadata is owned by this adapter.
    }

    @Override public PeppolSettings getReceivingAvailability(String peppolId) {
        return new PeppolSettings(false, smp.getInvoiceMetadata(peppolId) == null ? null : "Configured PHOSS SMP");
    }

    @Override public PeppolSettings getSettings(Registry registry) {
        return new PeppolSettings(Boolean.TRUE.equals(registry.getReceiveDocuments()));
    }

    @Override public PeppolSettings updateSettings(Registry registry, PeppolSettings settings) {
        if (Boolean.TRUE.equals(settings.receiveDocuments())) {
            receiverCountry(registry);
            if (smp.getInvoiceMetadata(registry.getPeppolId()) == null) {
                throw new ConflictException("PHOSS receiver has no invoice metadata in the configured SMP");
            }
        }
        // This local switch does not provision SMP or prove participant ownership/routing.
        if (settings.receiveDocuments() != null) registry.setReceiveDocuments(settings.receiveDocuments());
        return getSettings(registry);
    }

    @Override
    public String sendDocument(UblDocument document) {
        Registry sender = registries.findById(document.getOwnerPeppolId())
                .orElseThrow(() -> new SendDocumentException("PHOSS sender has no local registration", null));
        Object country = sender.getVariables() == null ? null : sender.getVariables().get("c1Country");
        if (sender.getAccessPoint() != AccessPoint.PHOSS || country == null) {
            throw new SendDocumentException("PHOSS sender is not configured for sending", null);
        }
        // Validate before claiming an attempt. The fingerprint binds the durable ID to immutable content.
        String fingerprint = HashUtil.sha256(document.getUbl() + "\n" + document.getOwnerPeppolId()
                + "\n" + document.getPartnerPeppolId() + "\n" + country);
        final PhossSubmissionStore.Submission saved;
        try {
            PhossEnvelope.create(document, document.getId().toString(), document.getCreatedOn(), country.toString());
            saved = submissions.prepare(document.getId(), fingerprint);
        } catch (IllegalArgumentException e) {
            throw new SendDocumentException(e.getMessage(), null);
        }
        if (saved.failure() != null) throw new SendDocumentException(saved.failure(), null);
        String sbd = PhossEnvelope.create(document, saved.instanceId(), saved.createdOn(), country.toString());
        if (!submissions.claim(document.getId())) return saved.instanceId();

        // The claim is committed before HTTP. Never POST again after an ambiguous outcome or crash.
        try {
            String response = ap.post().uri("/api/outbound/submit-sbd")
                    .contentType(org.springframework.http.MediaType.APPLICATION_XML).bodyValue(sbd)
                    .retrieve().bodyToMono(String.class).block();
            saveReport(document, saved.instanceId(), response);
        } catch (WebClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 422) {
                // PHOSS may already have persisted this transaction and scheduled its own retry.
                saveReport(document, saved.instanceId(), e.getResponseBodyAsString());
            } else if (status == 400 || status == 401 || status == 403 || status == 404) {
                String reason = "PHOSS submission rejected (HTTP " + status + ")";
                submissions.fail(document.getId(), reason);
                throw new SendDocumentException(reason, null);
            } else {
                log.warn("PHOSS submission outcome uncertain for {}; reconciling status, not resubmitting", document.getId());
            }
        } catch (WebClientRequestException e) {
            log.warn("PHOSS submission connection failed for {}; reconciling status, not resubmitting", document.getId());
        } catch (RuntimeException e) {
            // Response decoding/storage can fail after delivery too. The committed claim still prevents replay.
            log.warn("PHOSS submission response unavailable for {}; reconciling status, not resubmitting", document.getId());
        }
        return saved.instanceId();
    }

    private void saveReport(UblDocument document, String instanceId, String response) {
        try {
            JsonNode report = json.readTree(response);
            if (!instanceId.equals(report.path("sbdhInstanceIdentifier").asText())) return;
            Map<String, Object> safe = new LinkedHashMap<>();
            for (String key : new String[]{"as4MessageId", "as4ReceivedSignalMsg", "sendingResult", "sendingSuccess", "overallSuccess"}) {
                JsonNode value = report.get(key);
                if (value != null && (value.isString() || value.isBoolean())) {
                    safe.put(key, value.isBoolean() ? value.asBoolean() : value.asText());
                }
            }
            submissions.report(document.getId(), json.writeValueAsString(safe));
        } catch (RuntimeException e) {
            log.warn("PHOSS report could not be recorded for {}; status reconciliation remains active", document.getId());
        }
    }

    @Override
    public StatusReport getStatus(UblDocument document) {
        var saved = submissions.load(document.getId());
        if (saved.failure() != null) return new StatusReport(false, saved.failure());
        try {
            JsonNode status = ap.get().uri(b -> b.path("/api/outbound/status/{id}")
                            .queryParam("includeArchive", true).build(saved.instanceId()))
                    .retrieve().bodyToMono(JsonNode.class).block();
            if (status == null || !saved.instanceId().equals(status.path("sbdhInstanceID").asText())) return null;
            return switch (status.path("status").asText()) {
                case "sent" -> {
                    document.setAccessPointDetails(getDeliveryDetails(document));
                    yield new StatusReport(true, null);
                }
                case "rejected", "permanently_failed" -> new StatusReport(false,
                        "PHOSS transport " + status.path("status").asText() + "; contact support with SBDH ID " + saved.instanceId());
                default -> null; // Includes retryable failed, unknown states and incomplete responses.
            };
        } catch (RuntimeException e) {
            // Includes 404 after an uncertain submit: an operator must reconcile; don't invent success/failure.
            log.warn("PHOSS status unavailable for {}; no automatic resubmission", document.getId());
            return null;
        }
    }

    @Override
    public Map<String, Object> getDeliveryDetails(UblDocument document) {
        var saved = submissions.load(document.getId());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sbdhInstanceId", saved.instanceId());
        if (saved.report() != null) {
            JsonNode report = json.readTree(saved.report());
            String sentId = report.path("as4MessageId").asText("");
            var receipt = PeppolReceipt.parse(report.path("as4ReceivedSignalMsg").asText(""), sentId);
            if (!sentId.isBlank()) details.put("as4MessageId", sentId);
            if (receipt.messageId() != null) details.put("receiptMessageId", receipt.messageId());
            if (receipt.timestamp() != null) details.put("receiptTimestamp", receipt.timestamp().toString());
        }
        return details;
    }

    @Override public void updateStatus(String id, String status) {
        throw new UnsupportedOperationException("PHOSS uses authenticated status polling");
    }
    @Override public void receiveDocument(UblDocument document) {
        throw new UnsupportedOperationException("PHOSS receives through authenticated API polling");
    }

    /** PHOSS's pending C4 reports are the handoff queue; never rescan already-reported history. */
    @Override public void receiveDocuments() {
        final JsonNode pending;
        try {
            pending = ap.get().uri("/api/inbound/missing-c4-country-code")
                    .retrieve().bodyToMono(JsonNode.class).block();
            if (pending == null || !pending.isArray()) throw new IllegalStateException();
        } catch (RuntimeException e) {
            throw new IllegalStateException("PHOSS pending inbound documents unavailable");
        }
        for (JsonNode item : pending) {
            try {
                // A transaction per document: isolate failures and serialize with receiving settings/other pollers.
                String country = transactions.execute(status -> receivePending(item));
                if (country != null) reportReceived(item.path("sbdhInstanceID").asText(), country);
            } catch (RuntimeException e) {
                // Do not log raw HTTP/XML diagnostics. Unreported items remain pending for the next poll.
                log.warn("PHOSS inbound transaction {} import/report failed; reconcile at AP or retry next poll",
                        item.path("id").asText("").replaceAll("[^A-Za-z0-9._-]", "_"));
            }
        }
    }

    private String receivePending(JsonNode item) {
        String verification = item.path("verificationResult").asText("");
        if (!"forwarded".equals(item.path("status").asText())
                || !(verification.isEmpty() || "passed".equals(verification))
                || !item.path("c4CountryCode").asText("").isEmpty()
                || !"pending".equals(item.path("reportingStatus").asText())
                || !("busdox-docid-qns::" + PhossEnvelope.DOCUMENT_ID).equals(item.path("docTypeID").asText())
                || !("cenbii-procid-ubl::" + PhossEnvelope.PROCESS_ID).equals(item.path("processID").asText())) return null;

        String sender = item.path("senderID").asText("").replaceFirst("^iso6523-actorid-upis::", "");
        String recipient = item.path("receiverID").asText("").replaceFirst("^iso6523-actorid-upis::", "");
        PhossEnvelope.requireParticipant(sender);
        PhossEnvelope.requireParticipant(recipient);
        Registry registry = registries.findByIdForSettings(recipient).orElse(null);
        if (registry == null || registry.getAccessPoint() != AccessPoint.PHOSS) return null;
        String transactionId = item.path("id").asText("");
        String instanceId = item.path("sbdhInstanceID").asText("");
        if (transactionId.isBlank() || transactionId.length() > 255 || instanceId.isBlank()) {
            throw new IllegalArgumentException("Missing PHOSS inbound identity");
        }
        Optional<UblDocument> existing = documents.findByAccessPointIdAndOwnerPeppolId(transactionId, recipient);
        if (existing.isEmpty() && !Boolean.TRUE.equals(registry.getReceiveDocuments())) return null;
        String country = receiverCountry(registry);
        if (existing.isPresent()) {
            requireSameIncoming(existing.get(), sender);
            return country; // Previous commit succeeded but its AP report may have timed out.
        }
        String sbd = ap.get().uri("/api/ops/inbound/{id}/payload", instanceId)
                .retrieve().bodyToMono(String.class).block();
        String ubl = PhossEnvelope.extractInvoice(sbd, instanceId, sender, recipient);
        existing = documents.findByHashAndOwnerPeppolId(HashUtil.sha256(ubl), recipient);
        if (existing.isPresent()) {
            requireSameIncoming(existing.get(), sender);
            return country; // AP replay of an already stored payload, including no-archive downloads.
        }
        receiver.createAsReceived(sender, recipient, ubl, AccessPoint.PHOSS, transactionId,
                () -> reportReceived(instanceId, country));
        return null; // The existing receiver acknowledges new documents only after commit.
    }

    private void reportReceived(String instanceId, String country) {
        try {
            ap.post().uri(b -> b.path("/api/inbound/report").queryParam("sbdhInstanceID", instanceId)
                            .queryParam("c4CountryCode", country).build())
                    .retrieve().toBodilessEntity().block();
        } catch (WebClientResponseException e) {
            if (e.getStatusCode().value() != 400) throw e;
            JsonNode status = ap.get().uri("/api/inbound/status/{id}", instanceId)
                    .retrieve().bodyToMono(JsonNode.class).block();
            if (status == null || !instanceId.equals(status.path("sbdhInstanceID").asText())
                    || !country.equals(status.path("c4CountryCode").asText())) throw e;
        }
    }

    private static void requireSameIncoming(UblDocument existing, String sender) {
        if (existing.getDirection() != DocumentDirection.INCOMING || existing.getAccessPoint() != AccessPoint.PHOSS
                || !sender.equals(existing.getPartnerPeppolId())) {
            throw new ConflictException("PHOSS inbound identity conflicts with an existing document");
        }
    }

    private static String receiverCountry(Registry registry) {
        Object country = registry.getVariables() == null ? null : registry.getVariables().get("c1Country");
        if (!(country instanceof String code) || !code.matches("[A-Z]{2}")) {
            throw new ConflictException("PHOSS receiver country is not configured");
        }
        return code;
    }
}
