package fr.keycloak.mapper;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import org.jboss.logging.Logger;
import org.keycloak.models.ClientSessionContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ProtocolMapperModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.protocol.oidc.mappers.AbstractOIDCProtocolMapper;
import org.keycloak.protocol.oidc.mappers.OIDCIDTokenMapper;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.representations.IDToken;
import org.keycloak.util.JsonSerialization;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class RestIdTokenMapper extends AbstractOIDCProtocolMapper implements OIDCIDTokenMapper {
    private static final Logger LOG = Logger.getLogger(RestIdTokenMapper.class);
    private static final String CLAIM = "rest_profile";
    private static final String FIELDS = "rest.fields";
    private static final String SESSION_NOTE = "rest.sessionNote";
    private static final int MAX_RESPONSE_BYTES = 8192;
    private static final Duration DEADLINE = Duration.ofSeconds(2);
    private static final List<ProviderConfigProperty> PROPERTIES = List.of(
            new ProviderConfigProperty(FIELDS, "Champs JSON",
                    "Champs de premier niveau séparés par des virgules, par exemple department,customerTier.",
                    ProviderConfigProperty.STRING_TYPE, ""),
            new ProviderConfigProperty(SESSION_NOTE, "Note de session utilisateur",
                    "Clé facultative de la note à transmettre dans le paramètre sessionNote.",
                    ProviderConfigProperty.STRING_TYPE, ""));

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(1))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public String getId() {
        return "rest-id-token-mapper";
    }

    @Override
    public String getDisplayType() {
        return "Profil REST (ID Token)";
    }

    @Override
    public String getDisplayCategory() {
        return TOKEN_MAPPER_CATEGORY;
    }

    @Override
    public String getHelpText() {
        return "Ajoute les champs sélectionnés de l’API REST au claim rest_profile de l’ID Token.";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return PROPERTIES;
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    @Override
    public IDToken transformIDToken(IDToken token, ProtocolMapperModel mapping, KeycloakSession session,
                                   UserSessionModel userSession, ClientSessionContext clientSession) {
        String fields = mapping.getConfig().getOrDefault(FIELDS, "");
        if (userSession == null || fields.isBlank() || token.getOtherClaims().containsKey(CLAIM)) {
            return token;
        }

        // Sans clé configurée, garder le contrat historique de l’API.
        String noteKey = mapping.getConfig().get(SESSION_NOTE);
        String noteValue = null;
        if (noteKey != null && !noteKey.isBlank()) {
            noteValue = userSession.getNote(noteKey.strip());
            if (noteValue == null || noteValue.isBlank()) {
                return token;
            }
        }

        try {
            JsonNode profile = fetchProfile(userSession, noteValue);
            Map<String, JsonNode> selected = new LinkedHashMap<>();
            for (String field : fields.split(",")) {
                String name = field.strip();
                JsonNode value = profile.get(name);
                if (!name.isEmpty() && value != null && !value.isNull()) {
                    selected.put(name, value);
                }
            }
            if (!selected.isEmpty()) {
                token.getOtherClaims().put(CLAIM, selected);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException | TimeoutException | IllegalArgumentException e) {
            LOG.debugf("Enrichissement REST de l’ID Token ignoré (%s).", e.getClass().getSimpleName());
        }
        return token;
    }

    private JsonNode fetchProfile(UserSessionModel userSession, String noteValue)
            throws IOException, ExecutionException, InterruptedException, TimeoutException {
        String endpoint = System.getenv("KC_REST_PROFILE_URL");
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("KC_REST_PROFILE_URL est obligatoire");
        }
        URI base = URI.create(endpoint);
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null
                || base.getUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("Une URL HTTPS sans paramètres est requise");
        }
        String query = "?realm=" + encode(userSession.getRealm().getName())
                + "&userId=" + encode(userSession.getUser().getId());
        if (noteValue != null) {
            query += "&sessionNote=" + encode(noteValue);
        }
        URI uri = URI.create(base.toASCIIString() + query);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(DEADLINE)
                .header("Accept", "application/json")
                .GET();
        String secret = System.getenv("KC_REST_PROFILE_BEARER_TOKEN");
        if (secret != null && !secret.isBlank()) {
            request.header("Authorization", "Bearer " + secret);
        }

        var pending = http.sendAsync(request.build(), response -> new LimitedBodySubscriber());
        HttpResponse<byte[]> response;
        try {
            response = pending.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException | TimeoutException e) {
            pending.cancel(true);
            throw e;
        }
        if (response.statusCode() != 200) {
            throw new IOException("Statut HTTP inattendu");
        }
        JsonNode json = JsonSerialization.mapper.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(response.body());
        if (json == null || !json.isObject()) {
            throw new IOException("Objet JSON attendu");
        }
        return json;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = MAX_RESPONSE_BYTES;

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    delegate.onError(new IOException("Réponse REST trop volumineuse"));
                    return;
                }
            }
            delegate.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            delegate.onError(error);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
