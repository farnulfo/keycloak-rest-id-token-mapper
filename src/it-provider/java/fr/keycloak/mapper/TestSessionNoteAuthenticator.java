package fr.keycloak.mapper;

import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.authenticators.directgrant.AbstractDirectGrantAuthenticator;
import org.keycloak.models.AuthenticationExecutionModel.Requirement;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.provider.ProviderConfigProperty;

import java.util.List;

public final class TestSessionNoteAuthenticator extends AbstractDirectGrantAuthenticator {
    @Override
    public void authenticate(AuthenticationFlowContext context) {
        // Keycloak copie cette note dans la session utilisateur avant d’émettre l’ID token.
        if ("present".equals(context.getHttpRequest().getHttpHeaders().getHeaderString("X-Test-Session-Note"))) {
            context.getAuthenticationSession().setUserSessionNote("test-profile-context", "équipe A & B + 1");
        }
        context.success();
    }

    @Override
    public String getId() {
        return "test-session-note";
    }

    @Override
    public String getDisplayType() {
        return "Note de session de test";
    }

    @Override
    public String getHelpText() {
        return "Ajoute une note de session pour le test d’intégration du mapper REST.";
    }

    @Override
    public String getReferenceCategory() {
        return null;
    }

    @Override
    public Requirement[] getRequirementChoices() {
        return new Requirement[]{Requirement.REQUIRED};
    }

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return List.of();
    }

    @Override
    public boolean requiresUser() {
        return true;
    }

    @Override
    public boolean configuredFor(KeycloakSession session, RealmModel realm, UserModel user) {
        return true;
    }

    @Override
    public boolean isUserSetupAllowed() {
        return false;
    }

    @Override
    public void setRequiredActions(KeycloakSession session, RealmModel realm, UserModel user) {
    }
}
