package org.oriso.addonservice.serviceaccess;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Optional;

/**
 * Add-ons outside Kubernetes prove who they are with a configured secret
 * ({@code addons.service-access.static-secrets}).
 */
public class StaticSecretIdentity implements AddonIdentity {

  private static final int MIN_LENGTH = 32;

  private final Map<String, String> secrets;

  public StaticSecretIdentity(Map<String, String> secrets) {
    this.secrets = Map.copyOf(secrets);
  }

  @Override
  public Optional<String> addonOf(String credential) {
    if (credential == null) {
      return Optional.empty();
    }
    byte[] presented = credential.getBytes(StandardCharsets.UTF_8);
    String match = null;
    for (var entry : secrets.entrySet()) {
      String secret = entry.getValue();
      if (secret != null
          && secret.length() >= MIN_LENGTH
          && MessageDigest.isEqual(presented, secret.getBytes(StandardCharsets.UTF_8))) {
        match = entry.getKey();
      }
    }
    return Optional.ofNullable(match);
  }
}
