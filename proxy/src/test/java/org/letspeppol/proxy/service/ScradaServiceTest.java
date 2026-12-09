package org.letspeppol.proxy.service;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.dto.RegistrationRequest;
import org.letspeppol.proxy.exception.AlreadyRegisteredException;
import org.letspeppol.proxy.exception.GlobalExceptionHandler;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.model.DocumentType;
import org.letspeppol.proxy.model.Registry;
import org.letspeppol.proxy.model.UblDocument;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ScradaServiceTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activatesSendingWithoutPublishingAndManagesReceivingSeparately(boolean legacyReceiver) throws Exception {
        String id = "0208:0123456789";
        var calls = new CopyOnWriteArrayList<String>();
        var registration = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(exchange.getRequestMethod() + " " + path);
            String response = switch (path) {
                case "/register" -> {
                    registration.set(body);
                    yield "\"uuid\"";
                }
                case "/lookup/iso6523-actorid-upis/0208:0123456789" -> """
                        {"businessEntity":{"name":"Example","languageCode":"EN","countryCode":"BE"}}
                        """;
                default -> "\"uuid\"";
            };
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var mapper = new JsonMapper();
            var service = new ScradaService(mock(UblDocumentReceiverService.class),
                    WebClient.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    mock(Counter.class), mock(Counter.class), mock(Counter.class), mock(Counter.class), mapper);
            var registry = new Registry(id, AccessPoint.SCRADA, Map.of("uuid", "\"uuid\""));
            registry.setReceiveDocuments(true);
            String delete = "DELETE /deregister/iso6523-actorid-upis/" + id;
            if (legacyReceiver) {
                assertThat(service.updateSettings(registry, new PeppolSettings(false)).receiveDocuments()).isFalse();
                assertThat(calls).containsExactly("GET /lookup/iso6523-actorid-upis/" + id, delete);
                calls.clear();
            } else {
                service.register(registry, new RegistrationRequest("Example", "EN", "BE", null, null, null, null, null, true));
                assertThat(registry.getReceiveDocuments()).isFalse();
                service.unregister(id, registry.getVariables());
                assertThat(calls).isEmpty();
            }
            // Exercise the same Map/Jackson conversion as a registry row round-tripped through the database.
            registry.setVariables(mapper.readValue(mapper.writeValueAsString(registry.getVariables()), new tools.jackson.core.type.TypeReference<>() {}));
            assertThat(service.updateSettings(registry, new PeppolSettings(true)).receiveDocuments()).isTrue();
            var payload = mapper.readTree(registration.get());
            assertThat(payload.path("businessEntity").path("name").asText()).isEqualTo("Example");
            assertThat(payload.path("documentTypes")).hasSize(4);
            for (DocumentType type : DocumentType.values()) {
                String root = type.isInvoice() ? "Invoice" : "CreditNote";
                String profile = type.isSelfBilling() ? "selfbilling" : "billing";
                assertThat(payload.path("documentTypes")).anySatisfy(entry -> {
                    assertThat(entry.path("value").asText()).contains("::" + root + "##").endsWith(":" + profile + ":3.0::2.1");
                    assertThat(entry.path("processIdentifier").path("value").asText()).endsWith(":" + profile + ":01:1.0");
                });
            }
            assertThat(service.updateSettings(registry, new PeppolSettings(false)).receiveDocuments()).isFalse();
            assertThat(registry.getAccessPoint()).isEqualTo(AccessPoint.SCRADA);
            assertThat(calls).containsExactly("POST /register", delete);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"errorCode\":110554,\"errorType\":1,\"defaultFormat\":\"Already registered\",\"parameters\":[\"0208:0123456789\",\"https://other-smp.example\"],\"innerErrors\":[]}",
            "{\"errorCode\":100008,\"errorType\":1,\"defaultFormat\":\"Registration failed\",\"innerErrors\":[{\"errorCode\":110554,\"errorType\":1,\"parameters\":[\"0208:0123456789\",\"https://other-smp.example\"]}]}",
            "{\"errorCode\":110554,\"defaultFormat\":\"Already registered\",\"parameters\":[\"0208:0123456789\",\"https://other-smp.example\"]}",
            "{\"errorCode\":100008,\"errorType\":null,\"innerErrors\":[{\"errorCode\":110554,\"errorType\":null,\"parameters\":[\"0208:0123456789\",\"https://other-smp.example\"]}]}"
    })
    void mapsScrada500RegistrationConflictsTo409WithTheProvider(String body) throws Exception {
        assertRegistrationConflict(body, "https://other-smp.example");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"errorCode\":110554}",
            "{\"errorCode\":110554,\"parameters\":null}",
            "{\"errorCode\":110554,\"parameters\":[]}",
            "{\"errorCode\":110554,\"parameters\":[\"0208:0123456789\"]}",
            "{\"errorCode\":110554,\"parameters\":[\"0208:0123456789\",null]}",
            "{\"errorCode\":110554,\"parameters\":[\"0208:0123456789\",\" \" ]}",
            "{\"errorCode\":100008,\"innerErrors\":[{\"errorCode\":110554,\"parameters\":null}]}"
    })
    void preservesRegistrationConflictsWhenScradaOmitsTheProvider(String body) throws Exception {
        assertRegistrationConflict(body, "another Peppol provider");
    }

    private void assertRegistrationConflict(String body, String expectedProvider) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/register", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var service = new ScradaService(mock(UblDocumentReceiverService.class),
                    WebClient.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    mock(Counter.class), mock(Counter.class), mock(Counter.class), mock(Counter.class), new JsonMapper());
            assertThatThrownBy(() -> service.register(new Registry("0208:0123456789", AccessPoint.NONE, null),
                    new RegistrationRequest("Example", "EN", "BE")))
                    .isInstanceOfSatisfying(AlreadyRegisteredException.class, conflict -> {
                        var response = new GlobalExceptionHandler().handleAlreadyRegisteredException(conflict);
                        assertThat(response.getStatusCode().value()).isEqualTo(409);
                        assertThat(response.getBody()).isEqualTo(expectedProvider);
                    });
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(DocumentType.class)
    void sendsUploadedXmlWithTheCorrectDocumentAndProcessIdentifiers(DocumentType type) throws Exception {
        var receivedType = new AtomicReference<String>();
        var receivedProcess = new AtomicReference<String>();
        var receivedBody = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/outbound/document", exchange -> {
            receivedType.set(exchange.getRequestHeaders().getFirst("x-scrada-peppol-document-type-value"));
            receivedProcess.set(exchange.getRequestHeaders().getFirst("x-scrada-peppol-process-value"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "\"document-id\"".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var service = new ScradaService(mock(UblDocumentReceiverService.class),
                    WebClient.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    mock(Counter.class), mock(Counter.class), mock(Counter.class), mock(Counter.class), new JsonMapper());
            var document = new UblDocument();
            document.setId(UUID.randomUUID());
            document.setType(type);
            document.setOwnerPeppolId("0208:0123456789");
            document.setPartnerPeppolId("0208:9876543210");
            document.setUbl("<uploaded-document>Original XML</uploaded-document>");

            assertThat(service.sendDocument(document)).isEqualTo("document-id");
            String root = type.isInvoice() ? "Invoice" : "CreditNote";
            String profile = type.isSelfBilling() ? "selfbilling" : "billing";
            assertThat(receivedType.get()).isEqualTo("urn:oasis:names:specification:ubl:schema:xsd:" + root + "-2::" + root
                    + "##urn:cen.eu:en16931:2017#compliant#urn:fdc:peppol.eu:2017:poacc:" + profile + ":3.0::2.1");
            assertThat(receivedProcess.get()).isEqualTo("urn:fdc:peppol.eu:2017:poacc:" + profile + ":01:1.0");
            assertThat(receivedBody.get()).isEqualTo(document.getUbl());
        } finally {
            server.stop(0);
        }
    }
}
