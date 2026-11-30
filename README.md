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

## Contrat de l’API

Le mapper envoie `GET /v1/profile?realm=mon-realm&userId=<id>`, avec `Accept: application/json`. Les paramètres sont encodés en UTF-8. `userId` est l’identifiant interne Keycloak de l’utilisateur. L’API doit renvoyer un statut HTTP 200 et un objet JSON d’au plus 8 Kio. Les champs sélectionnés conservent leur type JSON. Les valeurs absentes et nulles sont omises.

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
