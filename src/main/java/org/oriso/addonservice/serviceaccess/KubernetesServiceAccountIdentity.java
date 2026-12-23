package org.oriso.addonservice.serviceaccess;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.oriso.addonservice.config.AddonProperties;
import org.oriso.addonservice.discovery.KubernetesServiceLister;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Add-ons in the cluster prove who they are with a token of their pod's service account, issued
 * for the AddonService's audience (a projected service account token). The Kubernetes API checks it
 * (TokenReview, which needs {@code create} on {@code tokenreviews}, e.g. the cluster role
 * {@code system:auth-delegator}). The service account must live in the add-on namespace and be
 * named like the add-on.
 */
public class KubernetesServiceAccountIdentity implements AddonIdentity {

  private static final Logger log = LoggerFactory.getLogger(KubernetesServiceAccountIdentity.class);
  private static final String PREFIX = "system:serviceaccount:";

  private final AddonProperties.Discovery discovery;
  private final String audience;

  public KubernetesServiceAccountIdentity(AddonProperties.Discovery discovery, String audience) {
    this.discovery = discovery;
    this.audience = audience;
  }

  @Override
  public Optional<String> addonOf(String credential) {
    if (credential == null || credential.isBlank()) {
      return Optional.empty();
    }
    try {
      return addonOf(review(credential), discovery.namespace(), audience);
    } catch (IOException | GeneralSecurityException | RestClientException e) {
      log.warn("Could not check an add-on's service account token: {}", e.getMessage());
      return Optional.empty();
    }
  }

  /** The add-on of a TokenReview answer: authenticated, for our audience, in the add-on namespace. */
  static Optional<String> addonOf(Map<?, ?> review, String namespace, String audience) {
    if (review == null
        || !(review.get("status") instanceof Map<?, ?> status)
        || !Boolean.TRUE.equals(status.get("authenticated"))
        || !(status.get("audiences") instanceof Collection<?> audiences)
        || !audiences.contains(audience)
        || !(status.get("user") instanceof Map<?, ?> user)
        || !(user.get("username") instanceof String username)
        || !username.startsWith(PREFIX)) {
      return Optional.empty();
    }
    String[] parts = username.substring(PREFIX.length()).split(":", -1);
    if (parts.length != 2 || !parts[0].equals(namespace) || parts[1].isBlank()) {
      return Optional.empty();
    }
    return Optional.of(parts[1]);
  }

  private Map<?, ?> review(String credential) throws IOException, GeneralSecurityException {
    Path accountDir = Path.of(discovery.serviceAccountDir());
    String token = Files.readString(accountDir.resolve("token")).trim();
    HttpClient httpClient =
        HttpClient.newBuilder()
            .sslContext(KubernetesServiceLister.sslContext(accountDir.resolve("ca.crt")))
            .build();
    var body =
        Map.of(
            "apiVersion", "authentication.k8s.io/v1",
            "kind", "TokenReview",
            "spec", Map.of("token", credential, "audiences", List.of(audience)));
    return RestClient.builder()
        .requestFactory(new JdkClientHttpRequestFactory(httpClient))
        .build()
        .post()
        .uri(URI.create(discovery.kubernetesApiUrl() + "/apis/authentication.k8s.io/v1/tokenreviews"))
        .header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON)
        .body(body)
        .retrieve()
        .body(Map.class);
  }
}
