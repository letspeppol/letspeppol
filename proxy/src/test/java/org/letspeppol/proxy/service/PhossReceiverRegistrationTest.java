package org.letspeppol.proxy.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.letspeppol.proxy.dto.PeppolSettings;
import org.letspeppol.proxy.dto.RegistrationRequest;
import org.letspeppol.proxy.exception.ConflictException;
import org.letspeppol.proxy.exception.ServiceUnavailableException;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.model.Registry;
import org.letspeppol.proxy.repository.RegistryRepository;
import org.letspeppol.proxy.repository.UblDocumentRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PhossReceiverRegistrationTest {
    private static final String ID = "0208:0123456789";
    private static final String PATH = "/api/receivers/" + ID;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Registry registry = new Registry(ID, AccessPoint.PHOSS, null);
    private final CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private PhossService service;
    private volatile int getStatus = 204, putStatus = 204, deleteStatus = 204;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, exchange -> {
            String method = exchange.getRequestMethod();
            calls.add(method + " " + exchange.getRequestURI().getPath());
            int status = switch (method) {
                case "GET" -> getStatus;
                case "PUT" -> putStatus;
                case "DELETE" -> deleteStatus;
                default -> 405;
            };
            if (!"ap-token".equals(exchange.getRequestHeaders().getFirst("X-Token"))) status = 401;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        var ap = WebClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).defaultHeader("X-Token", "ap-token").build();
        service = new PhossService(ap, mock(PhossSubmissionStore.class), mock(RegistryRepository.class), JSON,
                mock(UblDocumentRepository.class), mock(UblDocumentReceiverService.class), mock(PlatformTransactionManager.class));
        service.register(registry, new RegistrationRequest("Example", "EN", "BE"));
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void tracksAnUnconfirmedWriteForCleanupWithoutEnablingLocalReceiving() {
        putStatus = 503;
        assertThatThrownBy(() -> service.updateSettings(registry, new PeppolSettings(true))).isInstanceOf(ServiceUnavailableException.class);
        assertThat(registry.getReceiveDocuments()).isFalse();
        assertThat(registry.getVariables()).containsEntry("apReceiver", true);

        deleteStatus = 404;
        assertThatThrownBy(() -> service.updateSettings(registry, new PeppolSettings(false))).isInstanceOf(ServiceUnavailableException.class);
        deleteStatus = 204;
        assertThat(service.updateSettings(registry, new PeppolSettings(false)).receiveDocuments()).isFalse();
        assertThat(registry.getVariables()).doesNotContainKey("apReceiver");
        assertThat(calls).containsExactly("PUT " + PATH, "DELETE " + PATH, "DELETE " + PATH);
    }

    @Test
    void apCanRefuseAnExistingRegistration() {
        getStatus = putStatus = 409;
        assertThat(service.getReceivingAvailability(ID).receivingSmpUrl()).isNotBlank();
        assertThatThrownBy(() -> service.updateSettings(registry, new PeppolSettings(true))).isInstanceOf(ConflictException.class);
        assertThat(registry.getReceiveDocuments()).isFalse();
        assertThat(registry.getVariables()).doesNotContainKey("apReceiver");
        assertThat(calls).containsExactly("GET " + PATH, "PUT " + PATH);
    }

    @Test
    void olderApCannotEnableNewReceiversButKeepsExistingManualReceivers() {
        getStatus = putStatus = 404;
        registry.setReceiveDocuments(true);
        assertThat(service.getSettings(registry).receiveDocuments()).isTrue();
        assertThat(service.updateSettings(registry, new PeppolSettings(false)).receiveDocuments()).isFalse();
        assertThat(calls).isEmpty();

        assertThat(service.getReceivingAvailability(ID).receivingSetupRequired()).isTrue();
        assertThatThrownBy(() -> service.updateSettings(registry, new PeppolSettings(true))).isInstanceOf(ConflictException.class);
        assertThat(registry.getReceiveDocuments()).isFalse();
        assertThat(registry.getVariables()).doesNotContainKey("apReceiver");
        assertThat(calls).containsExactly("GET " + PATH, "PUT " + PATH);
    }
}
