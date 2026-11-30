# Enrichir l’ID Token Keycloak via une API REST

Ce module Maven fournit un mapper de protocole OpenID Connect pour Keycloak 26.8.2 et Java 21. Lors de l’émission d’un ID Token pour un client équipé du mapper, Keycloak interroge l’API et ajoute les champs sélectionnés sous le claim `rest_profile`. L’access token et la réponse UserInfo conservent leur contenu habituel.

## Compiler et installer

```sh
mvn clean package
cp target/rest-id-token-mapper-1.0.0.jar /opt/keycloak/providers/
```

Pour un démarrage optimisé, exécuter `/opt/keycloak/bin/kc.sh build` après la copie. Redémarrer Keycloak avec les variables suivantes. Pour une image Docker, copier le JAR dans `/opt/keycloak/providers/` avant l’étape de build de l’image. [Documentation Keycloak sur les providers](https://www.keycloak.org/server/configuration-provider)

| Variable | Valeur |
| --- | --- |
| `KC_REST_PROFILE_URL` | URL HTTPS de l’endpoint, sans paramètres ni fragment, par exemple `https://profiles.example.com/v1/profile`. Elle est définie au niveau du serveur. |
| `KC_REST_PROFILE_BEARER_TOKEN` | Jeton Bearer facultatif de l’API, injecté depuis le gestionnaire de secrets du déploiement. |

Le certificat HTTPS de l’API doit être approuvé par le magasin de confiance de la JVM. Si le serveur cible utilise une autre version de Keycloak, compiler avec `-Dkeycloak.version=VERSION` et vérifier la compatibilité du provider sur cette version.

## Configurer le client OIDC

1. Dans la console, ouvrir **Clients → votre client → Client scopes → votre-client-dedicated → Mappers**.
2. Choisir **Add mapper → By configuration → Profil REST (ID Token)**.
3. Indiquer un nom et saisir les propriétés autorisées dans **Champs JSON**, par exemple `department,customerTier`. Enregistrer.
4. Si l’API attend une note de session, saisir sa clé dans **Note de session utilisateur** (`rest.sessionNote`). Le flux d’authentification doit avoir renseigné cette note avant l’émission de l’ID Token.

## Contrat de l’API

Le mapper envoie `GET /v1/profile?realm=mon-realm&userId=<id>`, avec `Accept: application/json`. Les paramètres sont encodés en UTF-8. `userId` est l’identifiant interne Keycloak de l’utilisateur. L’API doit renvoyer un statut HTTP 200 et un objet JSON d’au plus 8 Kio. Les champs sélectionnés conservent leur type JSON. Les valeurs absentes et nulles sont omises.

Si une clé de note est configurée, le mapper ajoute sa valeur au paramètre de requête `sessionNote`. Une note absente ou vide entraîne l’émission de l’ID Token sans appel REST et sans `rest_profile`. Utiliser une valeur prévue pour être transmise dans une URL.

Pour une réponse API `{"department":"Support","customerTier":"gold","internalNotes":"..."}`, l’ID Token contient notamment le claim suivant.

```json
{
  "rest_profile": {
    "department": "Support",
    "customerTier": "gold"
  }
}
```

L’appel attend au maximum deux secondes. En cas d’erreur HTTP, de réponse invalide ou de dépassement du délai, Keycloak émet l’ID Token sans `rest_profile`. Le claim est également omis si aucun champ sélectionné ne possède de valeur. Réserver ce claim aux données que l’application cliente peut lire et prévoir son absence côté client.

## Exécuter les tests d’intégration

Les tests utilisent JUnit et `@KeycloakIntegrationTest`. Le JDK 21 et Maven suffisent pour les exécuter.

```sh
mvn -Pintegration-tests clean verify
```

Maven Failsafe exécute la suite après la compilation. Le framework lance localement la distribution Keycloak avec une base H2 en mémoire, déploie le mapper depuis les classes compilées et crée le realm de test. Une API HTTPS simulée tourne dans la JVM de test. [Documentation du framework Keycloak](https://github.com/keycloak/keycloak/blob/26.8.2/test-framework/docs/RUNNING_TESTS.md)

Les ports locaux 8080 et 9001 doivent être libres pour Keycloak. L’API simulée utilise le port 18469, modifiable avec `-Dprofile.test.port=19069`.

La suite vérifie la sélection et les types des champs JSON, la présence du claim uniquement dans l’ID Token, ainsi que son omission en cas de réponse HTTP 503, de JSON invalide, de champs absents ou nuls, de réponse supérieure à 8 Kio ou de dépassement du délai. Les rapports sont disponibles dans `target/failsafe-reports/`.

### Injection d’une note de session pendant le test

L’authentificateur `TestSessionNoteAuthenticator` et son descripteur SPI `META-INF/services/org.keycloak.authentication.AuthenticatorFactory` se trouvent dans [`src/it-provider`](src/it-provider). Le profil Maven `integration-tests` ajoute ces sources et ressources aux classes que le framework de test déploie dans Keycloak. Le JAR de production exclut l’authentificateur et son descripteur.

1. Le [realm de test](src/test/resources/realm.json) ajoute l’authentificateur au flux Direct Grant, après la validation du mot de passe.
2. Le test appelle `/token` avec `X-Test-Session-Note: present`. Cet en-tête déclenche l’injection. L’authentificateur définit lui-même la clé et la valeur de test.

   ```java
   context.getAuthenticationSession()
           .setUserSessionNote("test-profile-context", "équipe A & B + 1");
   ```

3. Avant de générer l’ID Token, Keycloak rattache la session utilisateur et y copie les notes enregistrées avec `setUserSessionNote(...)`. Le mapper, configuré avec `rest.sessionNote=test-profile-context`, lit alors la valeur avec `userSession.getNote(...)`.
4. L’API HTTPS simulée vérifie qu’elle reçoit `sessionNote=%C3%A9quipe+A+%26+B+%2B+1`. Le scénario qui omet l’en-tête vérifie que l’ID Token est émis sans `rest_profile` et qu’aucune requête ne parvient à l’API.
