package org.oriso.addonservice.serviceaccess;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KubernetesServiceAccountIdentityTest {

  private static Map<String, Object> review(boolean authenticated, String username, List<String> audiences) {
    return Map.of(
        "status",
        Map.of("authenticated", authenticated, "user", Map.of("username", username), "audiences", audiences));
  }

  @Test
  void namesTheAddonOfAServiceAccountInTheAddonNamespace() {
    assertThat(
            KubernetesServiceAccountIdentity.addonOf(
                review(true, "system:serviceaccount:addons:befragungen", List.of("oriso-addonservice")),
                "addons",
                "oriso-addonservice"))
        .contains("befragungen");
  }

  @Test
  void refusesEverythingElse() {
    var audience = List.of("oriso-addonservice");
    for (var answer :
        List.of(
            review(false, "system:serviceaccount:addons:befragungen", audience),
            review(true, "system:serviceaccount:other:befragungen", audience),
            review(true, "system:serviceaccount:addons:befragungen", List.of("kubernetes")),
            review(true, "jane", audience),
            review(true, "system:serviceaccount:addons:", audience),
            Map.<String, Object>of())) {
      assertThat(KubernetesServiceAccountIdentity.addonOf(answer, "addons", "oriso-addonservice"))
          .as(answer.toString())
          .isEmpty();
    }
  }

  @Test
  void staticSecretsNeedTheExactSecretOfSomeLength() {
    var identity =
        new StaticSecretIdentity(Map.of("demo", "x".repeat(32), "weak", "short"));
    assertThat(identity.addonOf("x".repeat(32))).contains("demo");
    assertThat(identity.addonOf("x".repeat(31))).isEmpty();
    assertThat(identity.addonOf("short")).isEmpty();
    assertThat(identity.addonOf(null)).isEmpty();
  }
}
