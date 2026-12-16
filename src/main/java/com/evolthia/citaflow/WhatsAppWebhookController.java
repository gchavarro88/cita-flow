package com.evolthia.citaflow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

@RestController
@RequestMapping(WhatsAppWebhookController.PATH)
class WhatsAppWebhookController {
    static final String PATH = "/api/v1/webhooks/whatsapp";
    private static final Logger LOGGER = LoggerFactory.getLogger(WhatsAppWebhookController.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final byte[] verifyToken;
    private final byte[] appSecret;

    WhatsAppWebhookController(
            @Value("${CITAFLOW_WHATSAPP_WEBHOOK_VERIFY_TOKEN:}") String verifyToken,
            @Value("${CITAFLOW_WHATSAPP_APP_SECRET:}") String appSecret) {
        this.verifyToken = verifyToken.getBytes(StandardCharsets.UTF_8);
        this.appSecret = appSecret.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping(produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> verify(@RequestParam("hub.mode") String mode,
                                  @RequestParam("hub.verify_token") String token,
                                  @RequestParam("hub.challenge") String challenge) {
        if (verifyToken.length == 0) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (!"subscribe".equals(mode)
                || !MessageDigest.isEqual(verifyToken, token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> receive(
            @RequestHeader(value = "X-Hub-Signature-256", defaultValue = "") String signature,
            @RequestBody byte[] body) throws GeneralSecurityException {
        if (appSecret.length == 0) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        Mac mac = Mac.getInstance(HMAC_ALGORITHM);
        mac.init(new SecretKeySpec(appSecret, HMAC_ALGORITHM));
        String expected = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        LOGGER.info("Se recibió un webhook de WhatsApp con firma válida");
        return ResponseEntity.ok().build();
    }
}
