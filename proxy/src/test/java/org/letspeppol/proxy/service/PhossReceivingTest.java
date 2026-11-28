package org.letspeppol.proxy.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.letspeppol.proxy.config.Scheduler;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.exception.ConflictException;
import org.letspeppol.proxy.model.*;
import org.letspeppol.proxy.repository.*;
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

/** Actual HTTP polling and PostgreSQL inbox transactions; never calls or modifies the PHOSS lab. */
@SpringBootTest(properties = {
        "e-invoice.organisation.api-key=", "scrada.company-key=", "scrada.api-key=",
        "recommand.api-key=", "recommand.api-secret=", "phoss.enabled=true"
})
class PhossReceivingTest {
    private static final String SENDER = "9915:poll-test-sender";
    private static final String RECIPIENT = "9915:poll-test-recipient";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Map<String, Object>> PENDING = new CopyOnWriteArrayList<>();
    private static final Map<String, String> PAYLOADS = new ConcurrentHashMap<>();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger FAILED_REPORTS = new AtomicInteger();
    private static final AtomicBoolean COMMITTED_AT_REPORT = new AtomicBoolean();
    private static HttpServer server;
    private static Path tokenFile;
    private static volatile Runnable onReport = () -> {};
    private static volatile int smpStatus;
    private static volatile String reportedCountry;

    @DynamicPropertySource
    static void api(DynamicPropertyRegistry properties) throws Exception {
        tokenFile = Files.createTempFile("phoss-poll-test-token", ".txt");
        Files.writeString(tokenFile, "poll-test-only-server-secret");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            REQUESTS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            int code = 200;
            String body = "{}";
            if (!"poll-test-only-server-secret".equals(exchange.getRequestHeaders().getFirst("X-Token"))
                    && path.startsWith("/api/")) {
                code = 401;
            } else if (path.equals("/api/inbound/missing-c4-country-code")) {
                body = JSON.writeValueAsString(PENDING);
            } else if (path.startsWith("/api/ops/inbound/")) {
                body = PAYLOADS.get(path.substring("/api/ops/inbound/".length(), path.lastIndexOf("/payload")));
                if (body == null) { code = 404; body = "payload missing"; }
            } else if (path.equals("/api/inbound/report")) {
                onReport.run();
                String instance = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                        .filter(p -> p.startsWith("sbdhInstanceID=")).findFirst().orElseThrow().substring("sbdhInstanceID=".length());
                instance = URLDecoder.decode(instance, StandardCharsets.UTF_8);
                String id = instance;
                if (FAILED_REPORTS.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    code = 503; body = "private provider diagnostics";
                } else if (PENDING.removeIf(p -> id.equals(p.get("sbdhInstanceID")))) {
                    reportedCountry = "BE";
                } else {
                    code = 400; // Concurrent poller or a response lost after successful reporting.
                }
            } else if (path.startsWith("/api/inbound/status/")) {
                body = JSON.writeValueAsString(Map.of("sbdhInstanceID", path.substring("/api/inbound/status/".length()),
                        "c4CountryCode", Objects.toString(reportedCountry, "")));
            } else {
                code = smpStatus;
                body = "<SignedServiceMetadata/>";
                if (exchange.getRequestHeaders().containsKey("X-Token")) code = 403;
            }
            exchange.getResponseHeaders().set("Content-Type", path.endsWith("/payload") ? "application/octet-stream" : "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        properties.add("phoss.ap-url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
        properties.add("phoss.smp-url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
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
    @MockitoBean Scheduler scheduler;
    @MockitoBean BackupService backups;
    private UUID app;

    @BeforeEach void prepare() {
        cleanup();
        PENDING.clear(); PAYLOADS.clear(); REQUESTS.clear(); FAILED_REPORTS.set(0);
        COMMITTED_AT_REPORT.set(false); reportedCountry = null; smpStatus = 200;
        onReport = () -> COMMITTED_AT_REPORT.set(countDocuments() > 0);
        Registry registry = new Registry(RECIPIENT, AccessPoint.PHOSS, Map.of("c1Country", "BE"));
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

    @Test void pollsDownloadsCommitsAndReportsBeforeExposingTheExistingLinkedAppInbox() {
        phoss.receiveDocuments();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/missing-c4-country-code",
                "GET /api/ops/inbound/one/payload", "POST /api/inbound/report?sbdhInstanceID=one&c4CountryCode=BE");
        assertThat(COMMITTED_AT_REPORT).isTrue();
        assertThat(PENDING).isEmpty();
        var inbox = receiver.findAllNew(RECIPIENT, 100);
        assertThat(inbox).hasSize(1);
        assertThat(receiver.findAllNewByAppLink(app, 100)).extracting(d -> d.id()).containsExactly(inbox.getFirst().id());
        var saved = documents.findById(inbox.getFirst().id()).orElseThrow();
        assertThat(saved.getAccessPoint()).isEqualTo(AccessPoint.PHOSS);
        assertThat(saved.getAccessPointId()).isEqualTo("transaction-one");
        assertThat(saved.getDirection()).isEqualTo(DocumentDirection.INCOMING);
        assertThat(saved.getPartnerPeppolId()).isEqualTo(SENDER);
        assertThat(saved.getUbl()).contains("example &amp; special").doesNotContain("StandardBusinessDocumentHeader");
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        verify(backups, times(1)).backupFile(any());
    }

    @Test void failedReportRetriesWithoutRecreatingANoArchiveDocumentEvenAfterReceivingIsDisabled() {
        FAILED_REPORTS.set(1);
        phoss.receiveDocuments();
        assertThat(PENDING).hasSize(1);
        UUID id = receiver.findAllNew(RECIPIENT, 100).getFirst().id();
        receiver.downloaded(List.of(id), RECIPIENT, true);
        registryService.updateSettings(RECIPIENT, new PeppolSettings(false));
        REQUESTS.clear();
        phoss.receiveDocuments();
        assertThat(REQUESTS).hasSize(2).noneMatch(r -> r.endsWith("/payload"));
        assertThat(PENDING).isEmpty();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(documents.findById(id).orElseThrow().getUbl()).isNull();
        verify(backups, times(1)).backupFile(any());
    }

    @Test void backupFailureRollsBackWithoutReportingAndDoesNotBlockAnotherDocument() {
        pending("two");
        doThrow(new IllegalStateException("fixture failure")).doNothing().when(backups).backupFile(any());
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).extracting(p -> p.get("id")).containsExactly("transaction-one");
        assertThat(REQUESTS).noneMatch(r -> r.contains("sbdhInstanceID=one"));
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(2);
        assertThat(PENDING).isEmpty();
    }

    @Test void apReplayWithAnotherTransactionAndInstanceReusesTheExistingPayload() {
        phoss.receiveDocuments();
        pending("two");
        PAYLOADS.put("two", PAYLOADS.get("two").replace("example &amp; special-two", "example &amp; special"));
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
        verify(backups, times(1)).backupFile(any());
    }

    @Test void concurrentPollersCreateOneDocumentAndCanReconcileAnAlreadyReportedCountry() {
        var first = CompletableFuture.runAsync(phoss::receiveDocuments);
        var second = CompletableFuture.runAsync(phoss::receiveDocuments);
        CompletableFuture.allOf(first, second).join();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
        verify(backups, times(1)).backupFile(any());
    }

    @Test void reconcilesAReportThatWasAlreadyAcceptedByTheAp() {
        onReport = () -> { PENDING.clear(); reportedCountry = "BE"; };
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(REQUESTS).contains("GET /api/inbound/status/one");
        assertThat(PENDING).isEmpty();
    }

    @Test void acceptsForwardedDocumentsWhenNoBusinessVerifierWasConfiguredAtTheAp() {
        var metadata = new HashMap<>(PENDING.getFirst());
        metadata.put("verificationResult", null);
        metadata.put("c4CountryCode", null);
        PENDING.set(0, metadata);
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
        assertThat(PENDING).isEmpty();
    }

    @Test void localReceivingSwitchUsesTheExistingSettingsApiWithoutSmpWrites() {
        assertThat(registryService.updateSettings(RECIPIENT, new PeppolSettings(false)).receiveDocuments()).isFalse();
        assertThat(registryService.updateSettings(RECIPIENT, new PeppolSettings(null)).receiveDocuments()).isFalse();
        phoss.receiveDocuments();
        assertThat(countDocuments()).isZero();
        smpStatus = 404;
        assertThatThrownBy(() -> registryService.updateSettings(RECIPIENT, new PeppolSettings(true))).isInstanceOf(ConflictException.class);
        smpStatus = 200;
        assertThat(registryService.updateSettings(RECIPIENT, new PeppolSettings(true)).receiveDocuments()).isTrue();
        assertThat(REQUESTS).allMatch(r -> r.startsWith("GET "));
        phoss.receiveDocuments();
        assertThat(countDocuments()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown-recipient", "disabled", "other-provider", "missing-country", "rejected", "unverified", "verification_deferred", "already-reported", "unsupported-document", "identity-collision"})
    void leavesUnacceptableOrUnownedDocumentsPending(String reason) {
        var item = PENDING.getFirst();
        var registry = registries.findById(RECIPIENT).orElseThrow();
        switch (reason) {
            case "unknown-recipient" -> item.put("receiverID", "iso6523-actorid-upis::9915:unowned");
            case "disabled" -> registry.setReceiveDocuments(false);
            case "other-provider" -> registry.setAccessPoint(AccessPoint.RECOMMAND);
            case "missing-country" -> registry.setVariables(Map.of());
            case "rejected", "unverified" -> item.put("verificationResult", reason);
            case "verification_deferred" -> item.put("status", reason);
            case "already-reported" -> item.put("c4CountryCode", "BE");
            case "unsupported-document" -> item.put("docTypeID", "unsupported");
            case "identity-collision" -> {
                var outgoing = PhossServiceTest.invoice();
                outgoing.setOwnerPeppolId(RECIPIENT);
                outgoing.setAccessPoint(AccessPoint.PHOSS);
                outgoing.setAccessPointId("transaction-one");
                outgoing.setHash(org.letspeppol.proxy.util.HashUtil.sha256(outgoing.getUbl()));
                outgoing.setDownloadCount(0);
                documents.saveAndFlush(outgoing);
            }
        }
        registries.saveAndFlush(registry);
        phoss.receiveDocuments();
        assertThat(REQUESTS).containsExactly("GET /api/inbound/missing-c4-country-code");
        assertThat(PENDING).hasSize(1);
        assertThat(receiver.findAllNew(RECIPIENT, 100)).noneMatch(d -> d.direction() == DocumentDirection.INCOMING);
        verifyNoInteractions(backups);
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "parties", "doctype", "depth", "duplicate-payload", "malformed"})
    void refusesInvalidOrMismatchedDownloadedPayloadsWithoutReporting(String reason) {
        String xml = PAYLOADS.get("one");
        PAYLOADS.put("one", switch (reason) {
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

    private static void pending(String instance) {
        Map<String, Object> row = new ConcurrentHashMap<>(Map.of("id", "transaction-" + instance,
                "sbdhInstanceID", instance, "senderID", "iso6523-actorid-upis::" + SENDER,
                "receiverID", "iso6523-actorid-upis::" + RECIPIENT, "status", "forwarded",
                "reportingStatus", "pending", "verificationResult", "passed",
                "docTypeID", "busdox-docid-qns::" + PhossEnvelope.DOCUMENT_ID,
                "processID", "cenbii-procid-ubl::" + PhossEnvelope.PROCESS_ID));
        PENDING.add(row);
        var invoice = PhossServiceTest.invoice();
        invoice.setOwnerPeppolId(SENDER); invoice.setPartnerPeppolId(RECIPIENT);
        invoice.setUbl(invoice.getUbl().replace(">sender<", ">poll-test-sender<")
                .replace(">receiver<", ">poll-test-recipient<")
                .replace("example &amp; special", "one".equals(instance) ? "example &amp; special" : "example &amp; special-" + instance));
        PAYLOADS.put(instance, PhossEnvelope.create(invoice, instance, invoice.getCreatedOn(), "GB"));
    }

    private int countDocuments() {
        return jdbc.queryForObject("SELECT count(*) FROM proxy.ubl_document WHERE owner_peppol_id = ?", Integer.class, RECIPIENT);
    }
}
