package org.letspeppol.app.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.letspeppol.app.dto.UblDocumentDto;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class ProxyConfigTest {

    @Test
    void readsAnInboxDocumentLargerThanTheOld32MiBLimit() throws Exception {
        int payloadBytes = 33 * 1024 * 1024;
        byte[] chunk = new byte[64 * 1024];
        Arrays.fill(chunk, (byte) 'a');
        byte[] prefix = "[{\"ubl\":\"".getBytes(StandardCharsets.UTF_8);
        byte[] suffix = "\"}]".getBytes(StandardCharsets.UTF_8);

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sapi/document", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, prefix.length + payloadBytes + suffix.length);
            try (var body = exchange.getResponseBody()) {
                body.write(prefix);
                for (int remaining = payloadBytes; remaining > 0; remaining -= chunk.length) {
                    body.write(chunk, 0, Math.min(remaining, chunk.length));
                }
                body.write(suffix);
            }
        });
        server.start();
        try {
            var client = new ProxyConfig().proxyWebClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), 128 * 1024 * 1024);
            var documents = client.get().uri("/sapi/document").retrieve()
                    .bodyToFlux(UblDocumentDto.class).collectList().block(Duration.ofSeconds(30));
            assertThat(documents).singleElement().satisfies(doc -> assertThat(doc.ubl()).hasSize(payloadBytes));
        } finally {
            server.stop(0);
        }
    }
}
