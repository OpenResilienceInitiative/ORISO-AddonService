package org.oriso.addonservice.serviceaccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.oriso.addonservice.config.AddonProperties;
import org.oriso.addonservice.config.ServiceAccessProperties;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.registry.AddonRegistry;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Gives an add-on a token for itself (role {@code addon}), for host calls it makes on its own
 * schedule. The add-on proves who it is with its Kubernetes service account token or, outside the
 * cluster, a configured secret; the token covers one Träger in which the add-on is switched on.
 */
@Service
public class ServiceAccessService {

  private static final Logger log = LoggerFactory.getLogger(ServiceAccessService.class);

  private final List<AddonIdentity> identities;
  private final AddonRegistry registry;
  private final EnablementService enablement;
  private final AddonTokenIssuer tokens;
  private final ServiceAccessProperties properties;

  public ServiceAccessService(
      AddonProperties addons,
      ServiceAccessProperties properties,
      AddonRegistry registry,
      EnablementService enablement,
      AddonTokenIssuer tokens) {
    var identities = new ArrayList<AddonIdentity>();
    if (!properties.staticSecrets().isEmpty()) {
      identities.add(new StaticSecretIdentity(properties.staticSecrets()));
    }
    if (addons.discovery().kubernetes()) {
      identities.add(new KubernetesServiceAccountIdentity(addons.discovery(), properties.audience()));
    }
    this.identities = List.copyOf(identities);
    this.registry = registry;
    this.enablement = enablement;
    this.tokens = tokens;
    this.properties = properties;
  }

  /** The token, or 401 for an unknown credential and 403 where the add-on is not switched on. */
  public Map<String, Object> issue(String credential, Long tenantId) {
    if (tenantId == null || tenantId <= 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tenantId must be a positive number");
    }
    String addon =
        identities.stream()
            .map(identity -> identity.addonOf(credential))
            .flatMap(java.util.Optional::stream)
            .findFirst()
            .filter(name -> registry.find(name).isPresent())
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown add-on credential"));
    if (!enablement.isEnabled(addon, tenantId, null)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Add-on '" + addon + "' is not switched on for Träger " + tenantId);
    }
    log.info("Add-on {} got a token of its own for Träger {}", addon, tenantId);
    return Map.of(
        "token", tokens.issueForAddon(addon, tenantId, properties.tokenTtl()),
        "expiresIn", properties.tokenTtl().toSeconds());
  }
}
