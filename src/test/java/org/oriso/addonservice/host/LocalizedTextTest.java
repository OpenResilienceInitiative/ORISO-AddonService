package org.oriso.addonservice.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LocalizedTextTest {

  @Test
  void requiresGermanAndLimitsLength() {
    assertThat(LocalizedText.problems("title", Map.of("de", "Hallo", "en", "Hello"), 10)).isEmpty();
    assertThat(LocalizedText.problems("title", null, 10)).containsExactly("title.de is required");
    assertThat(LocalizedText.problems("title", Map.of("en", "Hello"), 10)).containsExactly("title.de is required");
    assertThat(LocalizedText.problems("title", Map.of("de", "x".repeat(11)), 10))
        .containsExactly("title.de is longer than 10 characters");
  }

  @Test
  void rejectsInvalidLocalesAndEmptyTexts() {
    assertThat(LocalizedText.problems("text", Map.of("de", "Hallo", "<b>", "x"), 10)).anyMatch(p -> p.contains("invalid locale"));
    assertThat(LocalizedText.problems("text", Map.of("de", "Hallo", "en", " "), 10)).containsExactly("text.en is empty");
  }

  /** The same inputs as AddonNotificationServiceTest#localizedTextRulesOfTheContract in UserService. */
  @Test
  void notificationTextsFollowTheRulesOfUserService() {
    assertThat(notificationTitle(Map.of("de", "„Ja“ & –", "en", "x", "de-AT", "x", "de_CH", "x"))).isEmpty();
    assertThat(notificationTitle(Map.of("de", " " + "x".repeat(10) + "\n"))).isEmpty();
    assertThat(notificationTitle(Map.of("de", "\uD83D\uDE00".repeat(10)))).isEmpty();
    assertThat(notificationTitle(Map.of("de", "x".repeat(11)))).containsExactly("title.de is longer than 10 characters");
    for (String text : List.of("< 1 Woche", "a > b", "Ja\nNein", "a\tb", "a\u202Eb")) {
      assertThat(notificationTitle(Map.of("de", text))).as(text).singleElement().asString().startsWith("title.de must be plain text");
    }
    assertThat(notificationTitle(Map.of("de", "Ja", "gsw", "Jo"))).containsExactly("title has an invalid locale 'gsw'");
    assertThat(notificationTitle(Map.of("de", "Ja", "en", " "))).containsExactly("title.en is empty");
    assertThat(notificationTitle(Map.of("en", "Yes"))).containsExactly("title.de is required");
    assertThat(notificationTitle(null)).containsExactly("title.de is required");

    assertThat(LocalizedText.notificationProblems("text", Map.of("de", "a\r\nb\nc"), 10, true)).isEmpty();
    assertThat(LocalizedText.notificationProblems("text", Map.of("de", "a\tb"), 10, true)).hasSize(1);
  }

  @Test
  void notificationTextsHaveAtMostTenLocales() {
    var texts = new HashMap<String, String>();
    for (String locale : List.of("de", "en", "fr", "it", "es", "pl", "ru", "uk", "tr", "ar")) {
      texts.put(locale, "x");
    }
    assertThat(notificationTitle(texts)).isEmpty();
    texts.put("fa", "x");
    assertThat(notificationTitle(texts)).containsExactly("title has more than 10 locales");
  }

  private static List<String> notificationTitle(Map<String, String> texts) {
    return LocalizedText.notificationProblems("title", texts, 10, false);
  }
}
