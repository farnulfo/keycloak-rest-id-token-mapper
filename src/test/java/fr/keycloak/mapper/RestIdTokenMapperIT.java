package fr.keycloak.mapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.keycloak.util.JsonSerialization;
import org.keycloak.testframework.annotations.InjectRealm;
import org.keycloak.testframework.annotations.KeycloakIntegrationTest;
import org.keycloak.testframework.realm.ManagedRealm;
import org.keycloak.testframework.server.KeycloakServerConfig;
import org.keycloak.testframework.server.KeycloakServerConfigBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

// Framework de test Keycloak : démarre le serveur avec la configuration ServerConfig.
@KeycloakIntegrationTest(config = RestIdTokenMapperIT.ServerConfig.class)
// JUnit Jupiter : exécute les cas sur le même thread pour éviter qu’ils partagent
// simultanément la réponse simulée (reply) et le compteur de requêtes.
@Execution(ExecutionMode.SAME_THREAD)
public class RestIdTokenMapperIT {
    private static final String STORE_PASSWORD = "changeit";
    private static final String CLAIM = "rest_profile";
    private static final String PROFILE_QUERY =
            "realm=mapper-test&userId=8f97a013-03a2-4f96-8767-4fc8136d16d8"
                    + "&sessionNote=%C3%A9quipe+A+%26+B+%2B+1";
    private static final String PROFILE = """
            {"department":"Support","flags":[true,2],"nullable":null,"private":"hidden"}
            """;
    // Le serveur HTTPS incrémente ce compteur depuis ses propres threads. Le test le lit
    // avant et après le scénario pour mesurer les appels reçus pendant ce seul scénario.
    private static final AtomicInteger PROFILE_REQUESTS = new AtomicInteger();
    private static final AtomicInteger TOTAL_PROFILE_REQUESTS = new AtomicInteger();

    // JUnit Jupiter : crée et nettoie le répertoire temporaire partagé par la classe pour les fichiers TLS.
    @TempDir
    static Path temp;

    private static HttpsServer profiles;
    private static ExecutorService profileExecutor;
    private static HttpClient client;
    private static volatile ApiResponse reply;

    // Framework de test Keycloak : importe le realm depuis realm.json et injecte le ManagedRealm.
    @InjectRealm(fromJson = "/realm.json")
    ManagedRealm realm;

    public static class ServerConfig implements KeycloakServerConfig {
        // Java : le compilateur vérifie que cette méthode implémente celle de KeycloakServerConfig.
        @Override
        public KeycloakServerConfigBuilder configure(KeycloakServerConfigBuilder config) {
            config.log().categoryLevel("fr.keycloak.mapper", "DEBUG");
            return config.dependencyCurrentProject()
                    .option("http-host", "127.0.0.1")
                    .spiOption("sticky-session-encoder", "infinispan", "should-attach-route", "false")
                    .option("truststore-paths", temp.resolve("profile-api.pem").toString());
        }
    }

    // JUnit Jupiter : démarre l’API HTTPS simulée et crée le client HTTP une fois pour la classe.
    @BeforeAll
    static void startServices() throws Exception {
        int port = Integer.getInteger("profile.test.port", 18469);
        profiles = HttpsServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        profiles.setHttpsConfigurator(new HttpsConfigurator(createTlsContext()));
        profileExecutor = Executors.newVirtualThreadPerTaskExecutor();
        profiles.setExecutor(profileExecutor);
        profiles.createContext("/profile", RestIdTokenMapperIT::serveProfile);
        profiles.start();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    // JUnit Jupiter : libère les ressources HTTP après tous les cas de la classe.
    @AfterAll
    static void stopServices() {
        if (profiles != null) {
            profiles.stop(0);
        }
        if (profileExecutor != null) {
            profileExecutor.shutdownNow();
        }
        if (client != null) {
            client.close();
        }
    }

    // JUnit Jupiter : exécute une fois ce scénario où l’API renvoie un profil valide.
    @Test
    void enrichesOnlyIdTokenWithSelectedFields() throws Exception {
        // On configure l'API REst appelée pour qu'elle renvoie OK
        reply = ApiResponse.SUCCESS;
        // On compte avant le test combien d'appels a été reàu par l'API
        int before = PROFILE_REQUESTS.get();
        // Lance la séquence de connexion pour récuperer ID Token, Access Token
        JsonNode tokens = issueTokens(true);
        // Extraction de l'ID Token
        JsonNode idToken = payload(tokens, "id_token");
        // Vérification que l'ID Token contient bien la valeur que l'on veut y ajouter
        assertEquals(JsonSerialization.mapper.readTree("""
                {"department":"Support","flags":[true,2]}
                """), idToken.get(CLAIM));
        assertFalse(payload(tokens, "access_token").has(CLAIM));

        // Vérification que l'on n'a pas modifié /userinfo
        HttpRequest userInfo = oidcRequest("/userinfo")
                .header("Authorization", "Bearer " + tokens.get("access_token").asText())
                .GET().build();
        assertFalse(sendJson(userInfo).has(CLAIM));
        
        // L’émission des jetons et la lecture de UserInfo doivent totaliser un seul appel à /profile.
        assertEquals(before + 1, PROFILE_REQUESTS.get());
    }

    // JUnit Jupiter : @ParameterizedTest rejoue la méthode avec chaque réponse fournie
    // par @EnumSource. Ici, toutes les valeurs de ApiResponse sauf SUCCESS sont testées.
    // Le nom affiché ({0}) correspond à la valeur de l’enum passée en premier argument.
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ApiResponse.class, names = "SUCCESS", mode = EnumSource.Mode.EXCLUDE)
    void issuesTokensWithoutProfileWhenEnrichmentIsUnavailable(ApiResponse response) throws Exception {
        reply = response;
        int before = PROFILE_REQUESTS.get();
        JsonNode tokens = issueTokens(true);
        assertFalse(payload(tokens, "id_token").has(CLAIM));
        assertFalse(payload(tokens, "access_token").has(CLAIM));
        // Même si l’enrichissement échoue, l’API doit avoir reçu exactement un appel, sans nouvelle tentative.
        assertEquals(before + 1, PROFILE_REQUESTS.get());
    }

    @Test
    void issuesTokensWithoutCallingProfileWhenSessionNoteIsMissing() throws Exception {
        reply = ApiResponse.SUCCESS;
        // Ce compteur inclut les requêtes que le mock rejette pour une query incorrecte.
        int before = TOTAL_PROFILE_REQUESTS.get();
        JsonNode tokens = issueTokens(false);
        assertFalse(payload(tokens, "id_token").has(CLAIM));
        assertFalse(payload(tokens, "access_token").has(CLAIM));
        assertEquals(before, TOTAL_PROFILE_REQUESTS.get());
    }

    private JsonNode issueTokens(boolean withNote) throws Exception {
        HttpRequest.Builder request = oidcRequest("/token")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "grant_type=password&client_id=mapper-test&username=alice&password=test-password&scope=openid"));
        if (withNote) {
            // L’authentificateur de test traduit ce signal en note côté serveur.
            request.header("X-Test-Session-Note", "present");
        }
        return sendJson(request.build());
    }

    private HttpRequest.Builder oidcRequest(String resource) {
        URI uri = URI.create(realm.getBaseUrl() + "/protocol/openid-connect" + resource);
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10));
    }

    private static JsonNode sendJson(HttpRequest request) throws Exception {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response::body);
        return JsonSerialization.mapper.readTree(response.body());
    }

    private static JsonNode payload(JsonNode tokens, String name) throws IOException {
        String[] jwt = tokens.path(name).asText().split("\\.");
        assertEquals(3, jwt.length, "JWT attendu pour " + name);
        return JsonSerialization.mapper.readTree(Base64.getUrlDecoder().decode(jwt[1]));
    }

    private static void serveProfile(HttpExchange exchange) throws IOException {
        try (exchange) {
            TOTAL_PROFILE_REQUESTS.incrementAndGet();
            if (!"GET".equals(exchange.getRequestMethod())
                    || !"/profile".equals(exchange.getRequestURI().getPath())
                    || !PROFILE_QUERY.equals(exchange.getRequestURI().getRawQuery())
                    || !"Bearer mock-secret".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || !"application/json".equals(exchange.getRequestHeaders().getFirst("Accept"))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }

            ApiResponse response = reply;
            // Compte la requête validée dès sa réception, même si la réponse qui suit
            // est en erreur ou si son corps arrive après le délai d’attente du mapper.
            PROFILE_REQUESTS.incrementAndGet();
            byte[] body = response.body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status, body.length);
            if (response == ApiResponse.SLOW_BODY) {
                try {
                    Thread.sleep(Duration.ofSeconds(4));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            exchange.getResponseBody().write(body);
        }
    }

    private static SSLContext createTlsContext() throws Exception {
        Path serverStore = temp.resolve("server.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process generator = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "profile-api",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost", "-storetype", "PKCS12", "-keystore", serverStore.toString(),
                "-storepass", STORE_PASSWORD, "-noprompt").inheritIO().start();
        if (!generator.waitFor(30, TimeUnit.SECONDS)) {
            generator.destroyForcibly();
            throw new IllegalStateException("La génération du certificat de test a dépassé le délai");
        }
        assertEquals(0, generator.exitValue(), "Échec de keytool");

        char[] password = STORE_PASSWORD.toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(serverStore)) {
            keys.load(input, password);
        }
        String encodedCertificate = Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(keys.getCertificate("profile-api").getEncoded());
        Files.writeString(temp.resolve("profile-api.pem"),
                "-----BEGIN CERTIFICATE-----\n" + encodedCertificate + "\n-----END CERTIFICATE-----\n");

        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }

    enum ApiResponse {
        SUCCESS(200, PROFILE),
        SERVICE_UNAVAILABLE(503, "{}"),
        INVALID_JSON(200, "not JSON"),
        MISSING_OR_NULL_FIELDS(200, "{\"nullable\":null,\"private\":\"hidden\"}"),
        OVERSIZED_BODY(200, PROFILE + " ".repeat(9000)),
        SLOW_BODY(200, PROFILE);

        private final int status;
        private final String body;

        ApiResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}
