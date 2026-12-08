package org.oriso.addonservice.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.host.NotificationActions.Action;
import org.oriso.addonservice.host.NotificationActions.Target;

class NotificationActionsTest {

  private static Action action(String label, Map<String, String> params) {
    return new Action(Map.of("de", label), new Target("case-panel", "consultant.session", params));
  }

  @Test
  void acceptsNoActionsAndUpToTwoValidOnes() {
    assertThat(NotificationActions.problems(null)).isEmpty();
    assertThat(NotificationActions.problems(List.of())).isEmpty();
    assertThat(
            NotificationActions.problems(
                List.of(
                    action("Ja, dokumentieren", Map.of("reminder", "r-1:2", "answer", "yes")),
                    action("Nein", null))))
        .isEmpty();
  }

  @Test
  void limitsTheNumberOfActionsAndTheLabel() {
    assertThat(NotificationActions.problems(List.of(action("a", null), action("b", null), action("c", null))))
        .containsExactly("at most 2 actions are allowed");
    assertThat(NotificationActions.problems(List.of(action("x".repeat(41), null))))
        .containsExactly("actions[0].label.de is longer than 40 characters");
    assertThat(NotificationActions.problems(List.of(new Action(Map.of("en", "Yes"), new Target("a", "b", null)))))
        .containsExactly("actions[0].label.de is required");
  }

  @Test
  void requiresATarget() {
    assertThat(NotificationActions.problems(List.of(new Action(Map.of("de", "Ja"), null))))
        .containsExactly("actions[0].target is required");
    assertThat(NotificationActions.problems(List.of(new Action(Map.of("de", "Ja"), new Target(" ", null, null)))))
        .containsExactly("actions[0].target.appId is required", "actions[0].target.slot is required");
  }

  @Test
  void allowsOnlyAFewIdLikeParams() {
    assertThat(NotificationActions.problems(List.of(action("Ja", Map.of("Reminder", "1")))))
        .singleElement()
        .asString()
        .startsWith("actions[0].target.params has an invalid key 'Reminder'");
    assertThat(NotificationActions.problems(List.of(action("Ja", Map.of("name", "Erika Mustermann")))))
        .singleElement()
        .asString()
        .startsWith("actions[0].target.params.name must match");
    assertThat(NotificationActions.problems(List.of(action("Ja", Map.of("id", "x".repeat(65)))))).hasSize(1);
    assertThat(NotificationActions.problems(List.of(action("Ja", Map.of("id", ""))))).hasSize(1);
    assertThat(
            NotificationActions.problems(
                List.of(action("Ja", Map.of("a", "1", "b", "2", "c", "3", "d", "4", "e", "5", "f", "6")))))
        .containsExactly("actions[0].target.params has more than 5 entries");
  }
}
