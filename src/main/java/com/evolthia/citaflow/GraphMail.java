package com.evolthia.citaflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class GraphMail {
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private final boolean enabled;
    private final URI tokenUri;
    private final String clientId;
    private final String clientSecret;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private String token;
    private Instant refreshAt = Instant.EPOCH;

    GraphMail(@Value("${CITAFLOW_GRAPH_MAIL_ENABLED:false}") boolean enabled,
              @Value("${CITAFLOW_GRAPH_TENANT_ID:}") String tenantId,
              @Value("${CITAFLOW_GRAPH_CLIENT_ID:}") String clientId,
              @Value("${CITAFLOW_GRAPH_CLIENT_SECRET:}") String clientSecret, ObjectMapper json) {
        this.enabled = enabled;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.json = json;
        if (enabled && clientSecret.isBlank()) {
            throw new IllegalArgumentException("CITAFLOW_GRAPH_CLIENT_SECRET is required for Graph mail");
        }
        if (enabled) {
            UUID.fromString(clientId);
        }
        tokenUri = enabled
                ? URI.create("https://login.microsoftonline.com/" + UUID.fromString(tenantId) + "/oauth2/v2.0/token")
                : null;
    }

    boolean enabled() {
        return enabled;
    }

    void send(String sender, MimeMessage message) throws MessagingException {
        try {
            var mime = new ByteArrayOutputStream();
            message.saveChanges();
            message.writeTo(mime);
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("https://graph.microsoft.com/v1.0/users/" + encode(sender) + "/sendMail"))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + accessToken())
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(Base64.getEncoder().encodeToString(mime.toByteArray())))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 202) {
                throw new GraphMailException("Graph sendMail", response.statusCode());
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new MessagingException("Graph mail request interrupted", failure);
        } catch (IOException failure) {
            throw new MessagingException("Graph mail transport failed", failure);
        }
    }

    private synchronized String accessToken() throws IOException, InterruptedException, MessagingException {
        Instant now = Instant.now();
        if (token != null && now.isBefore(refreshAt)) {
            return token;
        }
        String form = "grant_type=client_credentials&scope=" + encode("https://graph.microsoft.com/.default")
                + "&client_id=" + encode(clientId) + "&client_secret=" + encode(clientSecret);
        HttpRequest request = HttpRequest.newBuilder(tokenUri).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new GraphMailException("Graph token", response.statusCode());
        }
        var result = json.readTree(response.body());
        String nextToken = result.path("access_token").asText();
        long seconds = result.path("expires_in").asLong();
        if (nextToken.isBlank() || seconds <= 0) {
            throw new MessagingException("Graph token response is incomplete");
        }
        token = nextToken;
        refreshAt = now.plusSeconds(Math.max(0, seconds - 60));
        return token;
    }

    private static String encode(String input) {
        return URLEncoder.encode(input, StandardCharsets.UTF_8);
    }

    static final class GraphMailException extends MessagingException {
        GraphMailException(String operation, int status) {
            super(operation + " rejected the request (HTTP " + status + ")");
        }
    }
}
