package org.letspeppol.proxy.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.letspeppol.proxy.config.Scheduler;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.dto.RegistrationRequest;
import org.letspeppol.proxy.exception.ConflictException;
import org.letspeppol.proxy.model.*;
import org.letspeppol.proxy.repository.*;
import org.letspeppol.proxy.util.PhossDocumentProfile;
import org.letspeppol.proxy.util.PhossEnvelope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Delivered native pull contract over HTTP and actual PostgreSQL inbox transactions; no live lab calls. */
@SpringBootTest(properties = {
        "e-invoice.organisation.api-key=", "scrada.company-key=", "scrada.api-key=",
        "recommand.api-key=", "recommand.api-secret=", "phoss.enabled=true"
})
class PhossReceivingTest {
    private static final String SENDER = "9915:poll-test-sender";
    private static final String RECIPIENT = "9915:poll-test-recipient";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Map<String, Object>> PENDING = new CopyOnWriteArrayList<>();
    private static final Map<String, Map<String, Object>> COMPLETED = new ConcurrentHashMap<>();
    private static final Map<String, String> PAYLOADS = new ConcurrentHashMap<>();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger FAILED_ACKS = new AtomicInteger();
    private static final AtomicInteger PAGE_SIZE = new AtomicInteger(100);
    private static final AtomicBoolean COMMITTED_AT_ACK = new AtomicBoolean();
    private static final AtomicBoolean LOST_ACK_RESPONSE = new AtomicBoolean();
    private static HttpServer server;
    private static Path tokenFile;
    private static volatile Runnable onAck = () -> {};
    private static volatile int registrationStatus;
    private static volatile String receiverPayload;
    private static volatile String pageOverride;
    private static volatile int pageStatus;

    @DynamicPropertySource
    static void api(DynamicPropertyRegistry properties) throws Exception {
        tokenFile = Files.createTempFile("phoss-poll-test-token", ".txt");
        Files.writeString(tokenFile, "poll-test-only-server-secret");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            REQUESTS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            Map<String, String> query = new HashMap<>();
            if (exchange.getRequestURI().getRawQuery() != null) {
                for (String part : exchange.getRequestURI().getRawQuery().split("&")) {
                    String[] pair = part.split("=", 2);
                    query.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
            }
            int code = 200;
            String body = "{}";
            if (!"poll-test-only-server-secret".equals(exchange.getRequestHeaders().getFirst("X-Token"))
                    && path.startsWith("/api/")) {
                code = 401;
            } else if (path.equals("/api/inbound/pull")) {
                var rows = PENDING.stream().filter(p -> !query.containsKey("cursor")
                                || p.getOrDefault("ID", "").toString().compareTo(query.get("cursor")) > 0)
                        .sorted(Comparator.comparing(p -> p.getOrDefault("ID", "").toString())).toList();
                int limit = Math.min(PAGE_SIZE.get(), Integer.parseInt(query.get("limit")));
                Map<String, Object> page = new HashMap<>();
                page.put("items", rows.subList(0, Math.min(rows.size(), limit)));
                page.put("nextCursor", rows.size() > limit ? rows.get(limit - 1).get("ID") : null);
                code = pageStatus;
                body = pageOverride == null ? JSON.writeValueAsString(page) : pageOverride;
            } else if (path.startsWith("/api/inbound/pull/") && path.endsWith("/payload")) {
                String id = path.substring("/api/inbound/pull/".length(), path.lastIndexOf('/'));
                body = PAYLOADS.get(id);
                if (COMPLETED.containsKey(id)) { code = 409; body = "no longer pending"; }
                else if (body == null) { code = 404; body = "payload missing"; }
            } else if (path.startsWith("/api/inbound/pull/") && path.endsWith("/ack")) {
                onAck.run();
                String id = path.substring("/api/inbound/pull/".length(), path.lastIndexOf('/'));
                if (!exchange.getRequestMethod().equals("POST") || exchange.getRequestBody().readAllBytes().length != 0) {
                    code = 400;
                } else if (FAILED_ACKS.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    code = 503; body = "private provider diagnostics";
                } else {
                    synchronized (COMPLETED) {
                        if (!COMPLETED.containsKey(id)) {
                            var row = PENDING.stream().filter(p -> id.equals(p.get("ID"))).findFirst().orElseThrow();
                            var completed = new HashMap<>(row);
                            completed.put("status", "forwarded");
                            completed.put("completedDT", "2026-11-29T00:00:00Z");
                            COMPLETED.put(id, completed);
                            PENDING.remove(row);
                        }
                        body = JSON.writeValueAsString(COMPLETED.get(id));
                    }
                    if (LOST_ACK_RESPONSE.getAndSet(false)) { code = 503; body = "response lost after commit"; }
                }
            } else if (path.equals("/api/receivers/" + RECIPIENT)) {
                code = registrationStatus;
                if (exchange.getRequestMethod().equals("PUT")) {
                    receiverPayload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                }
            } else {
                code = 404;
            }
            exchange.getResponseHeaders().set("Content-Type", path.endsWith("/payload") ? "application/octet-stream" : "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, code == 204 ? -1 : bytes.length);
            if (code != 204) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        properties.add("phoss.ap-url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
        properties.add("phoss.token-file", tokenFile::toString);
    }

    @AfterAll static void stopApi() throws Exception { server.stop(0); Files.deleteIfExists(tokenFile); }

    @Autowired PhossService phoss;
    @Autowired RegistryService registryService;
    @Autowired RegistryRepository registries;
    @Autowired UblDocumentRepository documents;
    @Autowired AppLinkRepository links;
    @Autowired UblDocumentReceiverService receiver;
    @Autowired JdbcTemplate jdbc;
    @Autowired BalanceService balance;
    @MockitoBean Scheduler scheduler;
    @MockitoBean BackupService backups;
    private UUID app;
    private long balanceBefore;

    @BeforeEach void prepare() {
        cleanup();
        PENDING.clear(); COMPLETED.clear(); PAYLOADS.clear(); REQUESTS.clear();
        FAILED_ACKS.set(0); PAGE_SIZE.set(100); LOST_ACK_RESPONSE.set(false);
        COMMITTED_AT_ACK.set(false); registrationStatus = 204; receiverPayload = null; pageOverride = null;
        pageStatus = 200; balanceBefore = balance.get();
        onAck = () -> COMMITTED_AT_ACK.set(countDocuments() > 0);
        Registry registry = new Registry(RECIPIENT, AccessPoint.PHOSS, Map.of());
        registry.setReceiveDocuments(true);
        registries.saveAndFlush(registry);
        app = UUID.randomUUID();
        links.saveAndFlush(new AppLink(new AppLink.AppLinkId(RECIPIENT, app)));
        pending("one");
    }

    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM proxy.ubl_document WHERE owner_peppol_id = ?", RECIPIENT);
        jdbc.update("DELETE FROM proxy.app_link WHERE peppol_id = ?", RECIPIENT);
        jdbc.update("DELETE FROM proxy.registry WHERE peppol_id = ?", RECIPIENT);
    }

    @Test void pollsDownloadsCommitsAndAcknowledgesThroughTheExistingLinkedAppInbox() {
        phoss.receiveDocuments();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/pull?limit=100",
                "GET /api/inbound/pull/" + transactionId("one") + "/payload",
                "POST /api/inbound/pull/" + transactionId("one") + "/ack");
        assertThat(COMMITTED_AT_ACK).isTrue();
        assertThat(PENDING).isEmpty();
        var inbox = receiver.findAllNew(RECIPIENT, 100);
        assertThat(inbox).hasSize(1);
        assertThat(receiver.findAllNewByAppLink(app, 100)).extracting(d -> d.id()).containsExactly(inbox.getFirst().id());
        var saved = documents.findById(inbox.getFirst().id()).orElseThrow();
        assertThat(saved.getAccessPoint()).isEqualTo(AccessPoint.PHOSS);
        assertThat(saved.getAccessPointId()).isEqualTo(transactionId("one"));
        assertThat(saved.getDirection()).isEqualTo(DocumentDirection.INCOMING);
        assertThat(saved.getPartnerPeppolId()).isEqualTo(SENDER);
        assertThat(saved.getUbl()).contains("example &amp; special").doesNotContain("StandardBusinessDocumentHeader");
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void selfBillingWithOrdinarySupplierAndBuyerTransportRolesIsNotAcknowledged() {
        setProfile("one", PhossDocumentProfile.SELF_BILLING_INVOICE, false);
        phoss.receiveDocuments();
        assertThat(PENDING).hasSize(1);
        assertThat(countDocuments()).isZero();
        assertThat(REQUESTS).noneMatch(r -> r.startsWith("POST "));
    }

    private void setProfile(String instance, PhossDocumentProfile profile, boolean reverseParties) {
        var item = PENDING.stream().filter(row -> instance.equals(row.get("sbdhInstanceID"))).findFirst().orElseThrow();
        item.put("docTypeID", profile.qualifiedDocumentId());
        item.put("processID", profile.qualifiedProcessId());
        String supplier = reverseParties ? RECIPIENT : SENDER;
        String customer = reverseParties ? SENDER : RECIPIENT;
        PAYLOADS.put(transactionId(instance), """
                <StandardBusinessDocument xmlns="%s">
                  <StandardBusinessDocumentHeader>
                    <Sender><Identifier>%s</Identifier></Sender><Receiver><Identifier>%s</Identifier></Receiver>
                    <DocumentIdentification><InstanceIdentifier>%s</InstanceIdentifier></DocumentIdentification>
                  </StandardBusinessDocumentHeader>
                  <%s xmlns="%s" xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"
                      xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2">
                    <cbc:CustomizationID>%s</cbc:CustomizationID><cbc:ProfileID>%s</cbc:ProfileID>
                    <cac:AccountingSupplierParty><cac:Party><cbc:EndpointID schemeID="9915">%s</cbc:EndpointID></cac:Party></cac:AccountingSupplierParty>
                    <cac:AccountingCustomerParty><cac:Party><cbc:EndpointID schemeID="9915">%s</cbc:EndpointID></cac:Party></cac:AccountingCustomerParty>
                  </%s>
                </StandardBusinessDocument>
                """.formatted(PhossEnvelope.SBD, SENDER, RECIPIENT, instance, profile.root(), profile.namespace(), profile.customization(),
                profile.processId(), supplier.substring(5), customer.substring(5), profile.root()));
    }

    @Test void failedAckRetriesWithoutRecreatingANoArchiveDocumentEvenAfterReceivingIsDisabled() {
        FAILED_ACKS.set(1);
        phoss.receiveDocuments();
        assertThat(PENDING).hasSize(1);
        UUID id = receiver.findAllNew(RECIPIENT, 100).getFirst().id();
        receiver.downloaded(List.of(id), RECIPIENT, true);
        registryService.updateSettings(RECIPIENT, new PeppolSettings(false));
        REQUESTS.clear();
        phoss.receiveDocuments();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/pull?limit=100",
                "POST /api/inbound/pull/" + transactionId("one") + "/ack");
        assertThat(PENDING).isEmpty();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(documents.findById(id).orElseThrow().getUbl()).isNull();
        assertThat(balance.get()).isEqualTo(balanceBefore - 1);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void backupFailureRollsBackWithoutAcknowledgementAndDoesNotBlockAnotherDocument() {
        pending("two");
        doThrow(new IllegalStateException("fixture failure")).doNothing().when(backups).backupFile(any());
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).extracting(p -> p.get("ID")).containsExactly(transactionId("one"));
        assertThat(REQUESTS).noneMatch(r -> r.equals("POST /api/inbound/pull/" + transactionId("one") + "/ack"));
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(2);
        assertThat(PENDING).isEmpty();
    }

    @Test void apReplayWithAnotherTransactionAndInstanceReusesTheExistingNoArchivePayloadHash() {
        phoss.receiveDocuments();
        receiver.downloaded(List.of(receiver.findAllNew(RECIPIENT, 100).getFirst().id()), RECIPIENT, true);
        pending("two");
        PAYLOADS.computeIfPresent(transactionId("two"), (id, xml) -> xml.replace("example &amp; special-two", "example &amp; special"));
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
        assertThat(COMPLETED).hasSize(2);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void concurrentPollersImportOnceEvenWithoutAPeppolRegistration() {
        registries.deleteById(RECIPIENT);
        var first = CompletableFuture.runAsync(phoss::receiveDocuments);
        var second = CompletableFuture.runAsync(phoss::receiveDocuments);
        CompletableFuture.allOf(first, second).join();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
        assertThat(COMPLETED).hasSize(1);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void lostSuccessfulAckResponseNeverCausesAnotherImport() {
        LOST_ACK_RESPONSE.set(true);
        phoss.receiveDocuments();
        assertThat(PENDING).isEmpty();
        assertThat(COMPLETED).hasSize(1);
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void paginatesPastUnsupportedAndFailedItemsEvenWhenCursorRowsAreAcknowledged() {
        PAGE_SIZE.set(1);
        PENDING.getFirst().put("docTypeID", "unsupported");
        pending("two"); pending("three");
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(2);
        assertThat(PENDING).extracting(p -> p.get("ID")).containsExactly(transactionId("one"));
        assertThat(REQUESTS).contains("GET /api/inbound/pull?limit=100&cursor=" + transactionId("two"));
        REQUESTS.clear();
        PENDING.getFirst().put("docTypeID", "busdox-docid-qns::" + PhossEnvelope.DOCUMENT_ID);
        phoss.receiveDocuments();
        assertThat(REQUESTS.getFirst()).isEqualTo("GET /api/inbound/pull?limit=100");
        assertThat(countDocuments()).isEqualTo(3);
        assertThat(PENDING).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{}", "{\"items\":[],\"nextCursor\":\"invalid\"}",
            "{\"items\":[],\"nextCursor\":\"00000000-0000-0000-0000-000000000001\"}"})
    void refusesMalformedPagesWithoutImporting(String body) {
        pageOverride = body;
        assertThatThrownBy(phoss::receiveDocuments).isInstanceOf(IllegalStateException.class)
                .hasMessage("PHOSS native pull page unavailable or invalid");
        assertThat(countDocuments()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 409, 500})
    void failsClosedWhenNativePullIsUnavailable(int status) {
        pageStatus = status;
        assertThatThrownBy(phoss::receiveDocuments).isInstanceOf(IllegalStateException.class)
                .hasMessage("PHOSS native pull page unavailable or invalid").hasNoCause();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/pull?limit=100");
        assertThat(countDocuments()).isZero();
    }

    @Test void refusesANonAdvancingCursorInsteadOfPollingForever() {
        PENDING.getFirst().put("docTypeID", "unsupported");
        pageOverride = JSON.writeValueAsString(Map.of("items", PENDING, "nextCursor", transactionId("one")));
        assertThatThrownBy(phoss::receiveDocuments).isInstanceOf(IllegalStateException.class);
        assertThat(REQUESTS).hasSize(2);
        assertThat(countDocuments()).isZero();
    }

    @Test void acceptsPreparedDocumentsWhenNoBusinessVerifierWasConfiguredAtTheAp() {
        var metadata = new HashMap<>(PENDING.getFirst());
        metadata.put("verificationResult", null);
        PENDING.set(0, metadata);
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
    }

    @Test void publishesImportsAndWithdrawsAllFourProfilesThroughTheAp() {
        registryService.unregister(RECIPIENT);
        var registration = new RegistrationRequest("Test receiver", "EN", "BE");
        assertThat(registryService.register(RECIPIENT, registration, AccessPoint.PHOSS).peppolActive()).isTrue();
        assertThat(registries.findById(RECIPIENT).orElseThrow().getVariables()).containsExactlyEntriesOf(Map.of("c1Country", "BE"));
        assertThat(REQUESTS).isEmpty();
        assertThat(registryService.getSettings(RECIPIENT)).isEqualTo(new PeppolSettings(false));
        var receiving = new PeppolSettings(true);
        registrationStatus = 404;
        assertThatThrownBy(() -> registryService.updateSettings(RECIPIENT, receiving)).isInstanceOf(ConflictException.class);
        var afterFailure = registries.findById(RECIPIENT).orElseThrow();
        assertThat(afterFailure.getAccessPoint()).isEqualTo(AccessPoint.PHOSS);
        assertThat(afterFailure.getReceiveDocuments()).isFalse();

        registrationStatus = 204;
        REQUESTS.clear();
        assertThat(registryService.updateSettings(RECIPIENT, receiving)).isEqualTo(receiving);
        var body = JSON.readTree(receiverPayload);
        assertThat(body.size()).isEqualTo(1);
        var types = body.path("documentTypes");
        assertThat(types).hasSize(4);
        String[] instances = {"one", "two", "three", "four"};
        for (var profile : PhossDocumentProfile.values()) {
            assertThat(types).anySatisfy(type -> {
                assertThat(type.path("documentId").asText()).isEqualTo(profile.qualifiedDocumentId());
                assertThat(type.path("processId").asText()).isEqualTo(profile.qualifiedProcessId());
            });
            String instance = instances[profile.ordinal()];
            if (!instance.equals("one")) pending(instance);
            setProfile(instance, profile, profile.type().isSelfBilling());
        }
        registryService.register(RECIPIENT, registration, AccessPoint.PHOSS);
        assertThat(registryService.updateSettings(RECIPIENT, receiving)).isEqualTo(receiving);
        String path = "/api/receivers/" + RECIPIENT.replace(":", "%3A");
        assertThat(REQUESTS).containsExactly("PUT " + path);

        phoss.receiveDocuments();
        assertThat(PENDING).isEmpty();
        assertThat(COMPLETED).hasSize(4);
        var inbox = receiver.findAllNew(RECIPIENT, 100);
        assertThat(inbox).extracting(d -> d.type()).containsExactlyInAnyOrder(DocumentType.values());
        assertThat(inbox).allSatisfy(d -> assertThat(d.partnerPeppolId()).isEqualTo(SENDER));

        REQUESTS.clear();
        assertThat(registryService.updateSettings(RECIPIENT, new PeppolSettings(false)).receiveDocuments()).isFalse();
        assertThat(REQUESTS).containsExactly("DELETE " + path);
        var withdrawn = registries.findById(RECIPIENT).orElseThrow();
        assertThat(withdrawn.getAccessPoint()).isEqualTo(AccessPoint.PHOSS);
        assertThat(withdrawn.getVariables()).doesNotContainKey("apReceiver");

        // The AP can still have accepted a delivery before the withdrawal took effect.
        pending("five");
        phoss.receiveDocuments();
        assertThat(COMPLETED).containsKey(transactionId("five"));
        assertThat(receiver.findAllNew(RECIPIENT, 100)).hasSize(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejected", "unverified",
            "verification_deferred", "forwarded", "unsupported-document", "identity-collision", "lowercase-id", "bad-id"})
    void leavesUnacceptableDocumentsPending(String reason) {
        var item = PENDING.getFirst();
        switch (reason) {
            case "rejected", "unverified" -> item.put("verificationResult", reason);
            case "verification_deferred", "forwarded" -> item.put("status", reason);
            case "unsupported-document" -> item.put("docTypeID", "unsupported");
            case "lowercase-id" -> item.put("id", item.remove("ID"));
            case "bad-id" -> item.put("ID", "not-a-uuid");
            case "identity-collision" -> {
                var outgoing = PhossServiceTest.invoice();
                outgoing.setOwnerPeppolId(RECIPIENT);
                outgoing.setAccessPoint(AccessPoint.PHOSS);
                outgoing.setAccessPointId(transactionId("one"));
                outgoing.setHash(org.letspeppol.proxy.util.HashUtil.sha256(outgoing.getUbl()));
                outgoing.setDownloadCount(0);
                documents.saveAndFlush(outgoing);
            }
        }
        phoss.receiveDocuments();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/pull?limit=100");
        assertThat(PENDING).hasSize(1);
        assertThat(receiver.findAllNew(RECIPIENT, 100)).noneMatch(d -> d.direction() == DocumentDirection.INCOMING);
        verifyNoInteractions(backups);
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "parties", "doctype", "depth", "duplicate-payload", "malformed"})
    void refusesInvalidOrMismatchedDownloadedPayloadsWithoutAcknowledging(String reason) {
        String xml = PAYLOADS.get(transactionId("one"));
        PAYLOADS.put(transactionId("one"), switch (reason) {
            case "instance" -> xml.replace(">one<", ">wrong<");
            case "parties" -> xml.replace("poll-test-recipient", "different-recipient");
            case "doctype" -> "<!DOCTYPE Invoice [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>" + xml;
            case "depth" -> xml.replace("example &amp; special", "<nested>".repeat(300) + "deep" + "</nested>".repeat(300));
            case "duplicate-payload" -> xml.replace("</StandardBusinessDocument>",
                    "<Invoice xmlns=\"" + PhossEnvelope.INVOICE_NS + "\"/></StandardBusinessDocument>");
            default -> "not xml";
        });
        phoss.receiveDocuments();
        assertThat(countDocuments()).isZero();
        assertThat(PENDING).hasSize(1);
        assertThat(REQUESTS).noneMatch(r -> r.startsWith("POST "));
    }

    private static String transactionId(String instance) {
        return new UUID(0, switch (instance) { case "one" -> 1; case "two" -> 2; case "three" -> 3; case "four" -> 4; case "five" -> 5; default -> throw new IllegalArgumentException(instance); }).toString();
    }

    private static void pending(String instance) {
        Map<String, Object> row = new ConcurrentHashMap<>(Map.of("ID", transactionId(instance),
                "sbdhInstanceID", instance, "senderID", "iso6523-actorid-upis::" + SENDER,
                "receiverID", "iso6523-actorid-upis::" + RECIPIENT, "status", "forwarding",
                "verificationResult", "passed",
                "docTypeID", "busdox-docid-qns::" + PhossEnvelope.DOCUMENT_ID,
                "processID", "cenbii-procid-ubl::" + PhossEnvelope.PROCESS_ID));
        PENDING.add(row);
        var invoice = PhossServiceTest.invoice();
        invoice.setOwnerPeppolId(SENDER); invoice.setPartnerPeppolId(RECIPIENT);
        invoice.setUbl(invoice.getUbl().replace(">sender<", ">poll-test-sender<")
                .replace(">receiver<", ">poll-test-recipient<")
                .replace("example &amp; special", "one".equals(instance) ? "example &amp; special" : "example &amp; special-" + instance));
        PAYLOADS.put(transactionId(instance), PhossEnvelope.create(invoice, instance, invoice.getCreatedOn(), "GB"));
    }

    private int countDocuments() {
        return jdbc.queryForObject("SELECT count(*) FROM proxy.ubl_document WHERE owner_peppol_id = ?", Integer.class, RECIPIENT);
    }
}
