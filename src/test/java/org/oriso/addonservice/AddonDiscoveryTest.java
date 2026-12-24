package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.config.AddonProperties;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.registry.AddonRegistry;
import org.springframework.util.unit.DataSize;

class AddonDiscoveryTest {

  @Test
  void aBadManifestNeverStopsTheDiscoveryOfTheOthers() throws Exception {
    String nullContext = FakeAddon.MANIFEST.replace("\"events\"", "\"context\": [null], \"events\"");
    String nullApp = FakeAddon.MANIFEST.replace("\"apps\": [", "\"apps\": [ null,");
    try (var first = new FakeAddon("null-context", nullContext);
        var second = new FakeAddon("null-app", nullApp);
        var good = new FakeAddon()) {
      var registry = new AddonRegistry();
      discovery(registry, first.baseUrl(), second.baseUrl(), good.baseUrl()).refresh();

      assertThat(registry.find("demo")).isPresent();
      assertThat(registry.find("null-context")).isEmpty();
      assertThat(registry.find("null-app")).isEmpty();
    }
  }

  private static AddonDiscovery discovery(AddonRegistry registry, URI... addons) {
    var discovery =
        new AddonProperties.Discovery(false, null, null, null, null, null, Duration.ofSeconds(5), List.of(addons));
    var readme =
        new AddonProperties.Readme(
            List.of("raw.githubusercontent.com"), Duration.ofSeconds(1), DataSize.ofKilobytes(1), Duration.ZERO);
    var properties =
        new AddonProperties("/service/addons", discovery, null, null, null, null, null, null, null, null, readme, null);
    return new AddonDiscovery(properties, registry, Clock.systemUTC());
  }
}
