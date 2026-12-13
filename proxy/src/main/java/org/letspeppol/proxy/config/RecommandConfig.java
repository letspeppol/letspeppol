package org.letspeppol.proxy.config;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

@Configuration
public class RecommandConfig {

    @Bean
    public WebClient recommandWebClient(
            @Value("${recommand.url}") String apiUrl,
            @Value("${recommand.api-key}") String apiKey,
            @Value("${recommand.api-secret}") String apiSecret,
            @Value("${recommand.max-response-bytes}") int maxResponseBytes
    ) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("recommand.max-response-bytes must be positive");
        }
        // A single JSON string (the UBL, including attachments) can occupy most of the response.
        JsonFactory jsonFactory = JsonFactory.builder().streamReadConstraints(
                StreamReadConstraints.builder().maxStringLength(maxResponseBytes).build()).build();
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .responseTimeout(Duration.ofSeconds(30))
                .doOnConnected(connection -> connection
                        .addHandlerLast(new ReadTimeoutHandler(30))
                        .addHandlerLast(new WriteTimeoutHandler(30))
                );

        return WebClient.builder()
                .baseUrl(apiUrl + "/api/v1")
                .codecs(codecs -> {
                    var defaults = codecs.defaultCodecs();
                    defaults.maxInMemorySize(maxResponseBytes);
                    defaults.jacksonJsonDecoder(new JacksonJsonDecoder(JsonMapper.builder(jsonFactory)));
                })
                .defaultHeaders(headers -> {
                    headers.setBasicAuth(apiKey, apiSecret);
                    headers.set(HttpHeaders.ACCEPT, "application/json");
                })
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }
}
