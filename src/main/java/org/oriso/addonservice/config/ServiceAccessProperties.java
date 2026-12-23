package org.oriso.addonservice.config;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * An add-on's own access to the host API, without a user: for work it schedules itself, such as a
 * reminder a week after a release ({@code POST /addons/service-token}).
 *
 * @param audience the audience the add-on's Kubernetes service account token must be issued for
 * @param tokenTtl lifetime of the token the AddonService gives the add-on in exchange
 * @param staticSecrets add-on name to secret, for add-ons outside Kubernetes (development,
 *     {@code addons.discovery.static-addons}); unused in the cluster
 * @param notificationsPerDay notifications one add-on may send per Träger and day with its own
 *     token, per AddonService replica
 */
@ConfigurationProperties("addons.service-access")
public record ServiceAccessProperties(
    @DefaultValue("oriso-addonservice") String audience,
    @DefaultValue("5m") Duration tokenTtl,
    Map<String, String> staticSecrets,
    @DefaultValue("2000") int notificationsPerDay) {

  public ServiceAccessProperties {
    staticSecrets = staticSecrets == null ? Map.of() : Map.copyOf(staticSecrets);
  }
}
