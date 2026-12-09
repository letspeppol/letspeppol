package org.letspeppol.proxy.service;

import io.micrometer.core.instrument.Counter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.dto.RegistrationRequest;
import org.letspeppol.proxy.dto.StatusReport;
import org.letspeppol.proxy.dto.scrada.*;
import org.letspeppol.proxy.exception.AlreadyRegisteredException;
import org.letspeppol.proxy.exception.ServiceUnavailableException;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.model.UblDocument;
import org.letspeppol.proxy.model.Registry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@Slf4j
@RequiredArgsConstructor
@Transactional
public class ScradaService implements AccessPointServiceInterface {

    public static final String PARTICIPANT_SCHEME = "iso6523-actorid-upis";
    public static final String INVOICES_SCHEME = "busdox-docid-qns";
    public static final String INVOICES_VALUE = "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2::Invoice##urn:cen.eu:en16931:2017#compliant#urn:fdc:peppol.eu:2017:poacc:billing:3.0::2.1";
    public static final String CREDIT_NOTES_SCHEME = "busdox-docid-qns";
    public static final String CREDIT_NOTES_VALUE = "urn:oasis:names:specification:ubl:schema:xsd:CreditNote-2::CreditNote##urn:cen.eu:en16931:2017#compliant#urn:fdc:peppol.eu:2017:poacc:billing:3.0::2.1";
    public static final String PROCESS_SCHEME = "cenbii-procid-ubl";
    public static final String PROCESS_VALUE = "urn:fdc:peppol.eu:2017:poacc:billing:01:1.0";
    public static final String SELF_BILLING_INVOICES_VALUE = INVOICES_VALUE.replace(":billing:", ":selfbilling:");
    public static final String SELF_BILLING_CREDIT_NOTES_VALUE = CREDIT_NOTES_VALUE.replace(":billing:", ":selfbilling:");
    public static final String SELF_BILLING_PROCESS_VALUE = PROCESS_VALUE.replace(":billing:", ":selfbilling:");

    /// Peppol participant id as `scheme:value`, e.g. `0208:1029545627`.
    /// Restricted to a safe header character set (no CR/LF/control chars) to prevent HTTP header injection.
    private static final java.util.regex.Pattern PEPPOL_ID_PATTERN =
            java.util.regex.Pattern.compile("[0-9A-Za-z]{1,16}:[0-9A-Za-z._\\-]{1,128}");

    private final UblDocumentReceiverService ublDocumentReceiverService;
    @Qualifier("scradaWebClient")
    private final WebClient scradaWebClient;
    private final Counter registerCounter;
    private final Counter unregisterCounter;
    private final Counter documentSendCounter;
    private final Counter documentReceivedCounter;
    private final ObjectMapper objectMapper;

    @Override
    public AccessPoint getType() {
        return AccessPoint.SCRADA;
    }

    @Override
    public boolean supportsSendOnly() { return true; }

    @Override
    public void validateRegistration(String peppolId, RegistrationRequest data) {
        normalizePeppolId(peppolId);
        if (data == null || data.name() == null || data.name().isBlank() || data.country() == null || data.country().isBlank()) {
            throw new IllegalArgumentException("Company name and country are required for SCRADA registration");
        }
    }

    @Override
    public void register(Registry registry, RegistrationRequest data) {
        validateRegistration(registry.getPeppolId(), data);
        var business = new BusinessEntity(data.name(), data.language(), data.country());
        if (data.sendOnly()) {
            // Scrada's outbound API does not require publishing the sender as a receiver.
            registry.setVariables(Map.of("businessEntity", business));
            registry.setReceiveDocuments(false);
        } else {
            registerReceiver(registry, business);
        }
    }

    @Override
    public PeppolSettings getReceivingAvailability(String peppolId) {
        return new PeppolSettings(false, lookupParticipant(peppolId) == null ? null : "Peppol");
    }

    @Override
    public PeppolSettings getSettings(Registry registry) {
        return Boolean.TRUE.equals(registry.getReceiveDocuments()) ? new PeppolSettings(true) : getReceivingAvailability(registry.getPeppolId());
    }

    @Override
    public PeppolSettings updateSettings(Registry registry, PeppolSettings settings) {
        if (settings.receiveDocuments() == null || settings.receiveDocuments() == Boolean.TRUE.equals(registry.getReceiveDocuments())) {
            return getSettings(registry);
        }
        var business = getBusinessEntity(registry);
        if (settings.receiveDocuments()) {
            registerReceiver(registry, business);
        } else {
            unregister(registry.getPeppolId(), registry.getVariables());
            registry.setVariables(Map.of("businessEntity", business));
            registry.setReceiveDocuments(false);
        }
        return new PeppolSettings(settings.receiveDocuments());
    }

    private BusinessEntity getBusinessEntity(Registry registry) {
        var variables = registry.getVariables();
        if (variables != null && variables.containsKey("businessEntity")) {
            return objectMapper.convertValue(variables.get("businessEntity"), BusinessEntity.class);
        }
        // Older receiving registrations stored only the UUID. Save their details before removing the SMP record.
        JsonNode participant = lookupParticipant(registry.getPeppolId());
        if (participant == null || !participant.path("businessEntity").isObject()) {
            throw new ServiceUnavailableException("Scrada did not return the existing receiver's business details");
        }
        var business = objectMapper.convertValue(participant.path("businessEntity"), BusinessEntity.class);
        if (business.name() == null || business.countryCode() == null || business.languageCode() == null) {
            throw new ServiceUnavailableException("Scrada returned incomplete business details");
        }
        return business;
    }

    private JsonNode lookupParticipant(String peppolId) {
        try {
            return scradaWebClient.get()
                    .uri("/lookup/{scheme}/{id}", PARTICIPANT_SCHEME, normalizePeppolId(peppolId))
                    .retrieve().bodyToMono(JsonNode.class).blockOptional()
                    .orElseThrow(() -> new ServiceUnavailableException("Scrada returned no participant information"));
        } catch (WebClientResponseException.NotFound e) {
            return null;
        }
    }

    /// DOCS : [Scrada : Register company](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1%7BcompanyID%7D~1peppol~1register/post)
    private void registerReceiver(Registry registry, BusinessEntity business) {
        try {
            RegisterRequest registerRequest = new RegisterRequest(
                    new ParticipantIdentifier(PARTICIPANT_SCHEME, registry.getPeppolId()), business,
                    List.of(
                            new DocumentType(INVOICES_SCHEME, INVOICES_VALUE, new ProcessIdentifier(PROCESS_SCHEME, PROCESS_VALUE)),
                            new DocumentType(CREDIT_NOTES_SCHEME, CREDIT_NOTES_VALUE, new ProcessIdentifier(PROCESS_SCHEME, PROCESS_VALUE)),
                            new DocumentType(INVOICES_SCHEME, SELF_BILLING_INVOICES_VALUE, new ProcessIdentifier(PROCESS_SCHEME, SELF_BILLING_PROCESS_VALUE)),
                            new DocumentType(CREDIT_NOTES_SCHEME, SELF_BILLING_CREDIT_NOTES_VALUE, new ProcessIdentifier(PROCESS_SCHEME, SELF_BILLING_PROCESS_VALUE))
                    ), null);
            String uuid = scradaWebClient
                    .post()
                    .uri("/register")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(registerRequest)
                    .retrieve()
                    .bodyToMono(String.class)
                    .blockOptional()
                    .orElseThrow(() -> new IllegalStateException("Empty response from Scrada register company"));

            registerCounter.increment();
            registry.setVariables(Map.of("uuid", uuid, "businessEntity", business));
            registry.setReceiveDocuments(true);
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            String body = e.getResponseBodyAsString();
            ErrorResponse errorResponse = null;
            try {
                errorResponse = objectMapper.readValue(body, ErrorResponse.class);
            } catch (Exception parseFail) {
                log.error("Scrada register API error {} {}: {} & parsing failed {}", e.getStatusCode().value(), e.getStatusText(), body, parseFail.getMessage(), e);
                throw new RuntimeException("Scrada API error: " + e.getStatusCode(), e);
            }
            log.warn("Scrada register API could not succeed (code={} type={}) {}: {}", errorResponse.errorCode(), errorResponse.errorType(), errorResponse.defaultFormat(), body);
            throw processErrorResponse(errorResponse);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada register API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    /// Validates and normalizes a Peppol participant id before it is reflected into outbound HTTP headers.
    /// Rejects null/blank ids and anything that does not match the strict `scheme:value` pattern,
    /// which also excludes CR/LF and other control characters (header-injection defense).
    private static String normalizePeppolId(String peppolId) {
        if (peppolId == null) {
            throw new IllegalArgumentException("Peppol ID must not be null");
        }
        String trimmed = peppolId.trim();
        if (!PEPPOL_ID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid Peppol ID format");
        }
        return trimmed;
    }

    private RuntimeException processErrorResponse(ErrorResponse errorResponse) {
        return switch (errorResponse.errorCode()) {
            case 110554 -> {
                List<String> parameters = errorResponse.parameters();
                String provider = parameters != null && parameters.size() > 1 ? parameters.get(1) : null;
                yield new AlreadyRegisteredException(provider == null || provider.isBlank()
                        ? "another Peppol provider" : provider);
            }
            case 100008 -> processErrorResponse(errorResponse.innerErrors().getFirst());
            case 110552 -> new AlreadyRegisteredException("scrada.be");
            case 100030 -> new ServiceUnavailableException(errorResponse.defaultFormat());
            default -> new IllegalStateException("Unexpected value: " + errorResponse.errorCode());
        };
    }

    /// DOCS : [Scrada : Deregister company](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1%7BcompanyID%7D~1peppol~1deregister~1%7BparticipantIdentifierScheme%7D~1%7BparticipantIdentifierValue%7D/delete)
    @Override
    public void unregister(String peppolId, Map<String, Object> variables) {
        if (variables == null || !variables.containsKey("uuid")) return; // Local send-only registration.
        try {
            String uuid = scradaWebClient
                .delete()
                .uri("/deregister/{participantIdentifierScheme}/{participantIdentifierValue}", PARTICIPANT_SCHEME, peppolId)
                .retrieve()
                .bodyToMono(String.class)
                .blockOptional()
                .orElseThrow(() -> new IllegalStateException("Empty response from Scrada register company"));
            if (!uuid.equals(variables.get("uuid"))) {
                log.warn("Scrada unregister API for account {} gave different uuid {} than during registration {}", peppolId, uuid, variables.get("uuid"));
            }
            unregisterCounter.increment();
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            log.error("Scrada unregister API error {} {}: {}", e.getStatusCode().value(), e.getStatusText(), e.getResponseBodyAsString(), e);
            throw new RuntimeException("Scrada API error: " + e.getStatusCode(), e);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada unregister API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    /// DOCS : [Scrada : Send document](https://www.scrada.be/api-documentation/#tag/Peppol-outbound/paths/~1v1~1company~1%7BcompanyID%7D~1peppol~1outbound~1document/post)
    @Override
    public String sendDocument(UblDocument ublDocument) {
        String senderId = normalizePeppolId(ublDocument.getOwnerPeppolId());
        String receiverId = normalizePeppolId(ublDocument.getPartnerPeppolId());
        String documentTypeValue = switch (ublDocument.getType()) {
            case INVOICE -> INVOICES_VALUE;
            case CREDIT_NOTE -> CREDIT_NOTES_VALUE;
            case SELF_BILLING_INVOICE -> SELF_BILLING_INVOICES_VALUE;
            case SELF_BILLING_CREDIT_NOTE -> SELF_BILLING_CREDIT_NOTES_VALUE;
        };
        try {
            String uuid = scradaWebClient
                    .post()
                    .uri("/outbound/document")
                    .contentType(MediaType.APPLICATION_XML)
                    .header("x-scrada-peppol-sender-scheme", PARTICIPANT_SCHEME)
                    .header("x-scrada-peppol-sender-id", senderId)
                    .header("x-scrada-peppol-receiver-scheme", PARTICIPANT_SCHEME)
                    .header("x-scrada-peppol-receiver-id", receiverId)
                    .header("x-scrada-peppol-c1-country-code", "BE") //This is Peppol Corner Stone 1 and always Belgium for Scrada
                    .header("x-scrada-peppol-document-type-scheme", ublDocument.getType().isInvoice() ? INVOICES_SCHEME : CREDIT_NOTES_SCHEME)
                    .header("x-scrada-peppol-document-type-value", documentTypeValue)
                    .header("x-scrada-peppol-process-scheme", PROCESS_SCHEME)
                    .header("x-scrada-peppol-process-value", ublDocument.getType().isSelfBilling() ? SELF_BILLING_PROCESS_VALUE : PROCESS_VALUE)
                    .header("x-scrada-external-reference", ublDocument.getId().toString()) //This is useful for Scrada debugging in https://scrada.be/en/company/{CompanyId}/settings/integrations/peppol/peppol-history
                    .bodyValue(ublDocument.getUbl())
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .map(JsonNode::asString)
                    .blockOptional()
                    .orElseThrow(() -> new IllegalStateException("Empty response from Scrada send document"));
            documentSendCounter.increment();
            return uuid;
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            log.error("Scrada outbound API error {} {}: {}", e.getStatusCode().value(), e.getStatusText(), e.getResponseBodyAsString(), e);
            throw new RuntimeException("Scrada outbound API error: " + e.getStatusCode(), e);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada outbound API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    /// DOCS : [Scrada : Get outbound document status](https://www.scrada.be/api-documentation/#tag/Peppol-outbound/paths/~1v1~1company~1{companyID}~1peppol~1outbound~1document~1{documentID}~1info/get)
    @Override
    public StatusReport getStatus(UblDocument ublDocument) {
        System.out.print("?");
        try {
            OutboundDocument outboundDocument = getOutboundDocumentInfo(ublDocument);
            ublDocument.setAccessPointDetails(toMap(outboundDocument));
            return switch (outboundDocument.status()) {
                case "Created" -> null;
                case "Processed" -> new StatusReport(true, null);
                case "Retry" -> {
                    log.info("Scrada tried {} time(s) to send {} with feedback {}", outboundDocument.attempt(), outboundDocument.externalReference(), outboundDocument.errorMessage());
                    yield null;
                }
                case "Error" -> new StatusReport(false, outboundDocument.status() + " : " + outboundDocument.errorMessage());
                default -> new StatusReport(false, outboundDocument.status());
            };
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            log.error("Scrada outbound status API error {} {}: {}", e.getStatusCode().value(), e.getStatusText(), e.getResponseBodyAsString(), e);
            throw new RuntimeException("Scrada API error: " + e.getStatusCode(), e);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada outbound status API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    @Override
    public Map<String, Object> getDeliveryDetails(UblDocument ublDocument) {
        try {
            OutboundDocument outboundDocument = getOutboundDocumentInfo(ublDocument);
            Map<String, Object> details = toMap(outboundDocument);
            ublDocument.setAccessPointDetails(details);
            return details;
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            log.error("Scrada outbound details API error {} {}: {}", e.getStatusCode().value(), e.getStatusText(), e.getResponseBodyAsString(), e);
            throw new RuntimeException("Scrada API error: " + e.getStatusCode(), e);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada outbound details API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    private OutboundDocument getOutboundDocumentInfo(UblDocument ublDocument) {
        return scradaWebClient
                .get()
                .uri("/outbound/document/{documentID}/info", ublDocument.getAccessPointId())
                .retrieve()
                .bodyToMono(OutboundDocument.class)
                .blockOptional()
                .orElseThrow(() -> new IllegalStateException("Empty response from Scrada get outbound document info"));
    }

    private Map<String, Object> toMap(OutboundDocument outboundDocument) {
        return objectMapper.convertValue(outboundDocument, new TypeReference<>() {});
    }

    @Override
    public void updateStatus(String id, String status) {

    }

    @Override
    public void receiveDocument(UblDocument ublDocument) {

    }

    /// DOCS : [Scrada : Get unconfirmed inbound documents](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1{companyID}~1peppol~1inbound~1document~1unconfirmed/get)
    /// DOCS : [Scrada : Get inbound document](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1{companyID}~1peppol~1inbound~1document~1{documentID}/get)
    /// DOCS : [Scrada : Confirm inbound document](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1%7BcompanyID%7D~1peppol~1inbound~1document~1%7BdocumentID%7D~1confirm/put)
    @Override
    public void receiveDocuments() {
        System.out.print("?");
        try {
            UnconfirmedInboundDocuments unconfirmedInboundDocuments = scradaWebClient
                    .get()
                    .uri("/inbound/document/unconfirmed")
                    .retrieve()
                    .bodyToMono(UnconfirmedInboundDocuments.class)
                    .blockOptional()
                    .orElseThrow(() -> new IllegalStateException("Empty response from Scrada get unconfirmed inbound documents"));

            for (InboundDocument inboundDocument : unconfirmedInboundDocuments.results()) {
                log.debug("Received document {} from {} to {}", inboundDocument.id(), inboundDocument.peppolSenderID(), inboundDocument.peppolReceiverID());
                documentReceivedCounter.increment();
                String ubl = scradaWebClient
                        .get()
                        .uri("/inbound/document/{documentID}", inboundDocument.id())
                        .retrieve()
                        .bodyToMono(String.class)
                        .blockOptional()
                        .orElseThrow(() -> new IllegalStateException("Empty response from Scrada get inbound document"));

                ublDocumentReceiverService.createAsReceived(
                        inboundDocument.peppolSenderID(),
                        inboundDocument.peppolReceiverID(),
                        ubl,
                        AccessPoint.SCRADA,
                        inboundDocument.id(),
                        () -> {
                            scradaWebClient
                                    .put()
                                    .uri("/inbound/document/{documentID}/confirm", inboundDocument.id())
                                    .retrieve()
                                    .toBodilessEntity()
                                    .block();
                        }
                );
            }
        } catch (WebClientResponseException e) { // HTTP error (non-2xx)
            log.error("Scrada inbound API error {} {}: {}", e.getStatusCode().value(), e.getStatusText(), e.getResponseBodyAsString(), e);
            throw new RuntimeException("Scrada API error: " + e.getStatusCode(), e);
        } catch (Exception e) { // timeouts, connection issues, deserialization errors, etc.
            log.error("Scrada inbound API call error {}", e.toString(), e);
            throw new RuntimeException("Failed to call Scrada API", e);
        }
    }

    /// NOT IMPLEMENTED
    /// DOCS : [Scrada : Get PDF of inbound document](https://www.scrada.be/api-documentation/#tag/Peppol-inbound/paths/~1v1~1company~1{companyID}~1peppol~1inbound~1document~1{documentID}~1pdf/get)
    /// DOCS : [Scrada : Send sales invoice](https://www.scrada.be/api-documentation/#tag/Peppol/paths/~1v1~1company~1{companyID}~1peppol~1lookup/post)
    /// DOCS : [Scrada : Send self-billing invoice](https://www.scrada.be/api-documentation/#tag/Peppol-outbound/paths/~1v1~1company~1{companyID}~1peppol~1outbound~1selfBillingInvoice/post)
    /// DOCS : [Scrada : Get outbound document](https://www.scrada.be/api-documentation/#tag/Peppol-outbound/paths/~1v1~1company~1{companyID}~1peppol~1outbound~1document~1{documentID}~1ubl/get)
    /// DOCS : [Scrada : Party lookup (JSON)](https://www.scrada.be/api-documentation/#tag/Peppol/paths/~1v1~1company~1{companyID}~1peppol~1lookup/post)

}
