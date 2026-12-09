package cl.duoc.andesstay.bff.controller;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Headers del proxy BFF -> administradores, por HTTP real (no mocks del cliente).
 *
 * Un servidor HTTP local hace de ms-andesstay-kafka-admin y anota lo que recibe.
 * Se comprueba que el BFF:
 *  - reenvía el método (incluido PATCH), la ruta y el cuerpo JSON;
 *  - reenvía el header Authorization (el mismo JWT del usuario);
 *  - manda la IP real del usuario en X-Forwarded-For (sacada del header
 *    Forwarded que agrega AWS API Gateway);
 *  - devuelve al frontend Content-Type y Location del microservicio.
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@Import(AdminProxyHeadersTest.LocalJwtDecoder.class)
class AdminProxyHeadersTest {

    private static final Map<String, String> received = new ConcurrentHashMap<>();
    private static final HttpServer stub = startStub();

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        String url = "http://localhost:" + stub.getAddress().getPort();
        registry.add("andesstay.services.kafka-admin-url", () -> url);
        registry.add("andesstay.services.rabbit-admin-url", () -> url);
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @BeforeEach
    void clear() {
        received.clear();
    }

    @Test
    void patchLlegaConTokenCuerpoEIpDelUsuario() throws Exception {
        mockMvc.perform(patch("/api/kafka/topics/demo.events/configs")
                        .header("Authorization", "Bearer token-admin")
                        .header("Forwarded", "by=52.1.2.3;for=190.100.20.30;proto=https")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"configs\":{\"retention.ms\":\"86400000\"}}"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"ok\":true}"));

        assertThat(received)
                .containsEntry("method", "PATCH")
                .containsEntry("path", "/api/kafka/topics/demo.events/configs")
                .containsEntry("authorization", "Bearer token-admin")
                .containsEntry("body", "{\"configs\":{\"retention.ms\":\"86400000\"}}");
        assertThat(received.get("x-forwarded-for")).startsWith("190.100.20.30");
    }

    @Test
    void elLocationDelCreatedLlegaAlFrontend() throws Exception {
        mockMvc.perform(post("/api/rabbit/queues")
                        .header("Authorization", "Bearer token-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"demo.q\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/rabbit/queues/demo.q"));

        assertThat(received).containsEntry("method", "POST");
    }

    @Test
    void sinRolAdminNoLlegaAlMicroservicio() throws Exception {
        mockMvc.perform(patch("/api/kafka/topics/demo.events/partitions")
                        .header("Authorization", "Bearer token-operador")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partitions\":6}"))
                .andExpect(status().isForbidden());

        assertThat(received).isEmpty();
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                received.put("method", exchange.getRequestMethod());
                received.put("path", exchange.getRequestURI().getPath());
                received.put("authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                received.put("x-forwarded-for", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-For")));
                received.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

                boolean created = "POST".equals(exchange.getRequestMethod());
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                if (created) {
                    exchange.getResponseHeaders().add("Location", exchange.getRequestURI().getPath() + "/demo.q");
                }
                exchange.sendResponseHeaders(created ? 201 : 200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @TestConfiguration
    static class LocalJwtDecoder {

        @Bean
        JwtDecoder jwtDecoder() {
            return token -> {
                List<String> roles = switch (token) {
                    case "token-admin" -> List.of("ADMIN");
                    case "token-operador" -> List.of("OPERADOR");
                    default -> throw new JwtException("Token de prueba desconocido");
                };
                return Jwt.withTokenValue(token)
                        .header("alg", "none")
                        .claim("roles", roles)
                        .build();
            };
        }
    }
}
