package org.oriso.addonservice.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Plain text per locale, as add-ons send it for titles and summaries; {@code de} is required. */
public final class LocalizedText {

  private static final Pattern LOCALE = Pattern.compile("^[a-z]{2,3}(-[A-Za-z0-9]{2,8})?$");
  private static final int MAX_LOCALES = 20;

  /** The rules of UserService's AddonNotificationService; keep both in step. */
  private static final Pattern NOTIFICATION_LOCALE = Pattern.compile("[a-z]{2}(?:[_-][A-Za-z0-9]{2,8})?");

  private static final int MAX_NOTIFICATION_LOCALES = 10;
  private static final String MARKUP_AND_BIDI_CONTROLS = "<>\\u202A-\\u202E\\u2066-\\u2069";
  private static final Pattern NOT_PLAIN = Pattern.compile("[\\p{Cc}" + MARKUP_AND_BIDI_CONTROLS + "]");
  private static final Pattern NOT_PLAIN_LINES = Pattern.compile("[[\\p{Cc}&&[^\\n]]" + MARKUP_AND_BIDI_CONTROLS + "]");

  private LocalizedText() {}

  public static List<String> problems(String field, Map<String, String> text, int maxLength) {
    var problems = new ArrayList<String>();
    if (text == null || text.get("de") == null || text.get("de").isBlank()) {
      problems.add(field + ".de is required");
      return problems;
    }
    if (text.size() > MAX_LOCALES) {
      problems.add(field + " has more than " + MAX_LOCALES + " locales");
    }
    text.forEach(
        (locale, value) -> {
          if (locale == null || !LOCALE.matcher(locale).matches()) {
            problems.add(field + " has an invalid locale '" + locale + "'");
          } else if (value == null || value.isBlank()) {
            problems.add(field + "." + locale + " is empty");
          } else if (value.length() > maxLength) {
            problems.add(field + "." + locale + " is longer than " + maxLength + " characters");
          }
        });
    return problems;
  }

  /** Problems with a text of a notification, which UserService would otherwise refuse. */
  public static List<String> notificationProblems(
      String field, Map<String, String> text, int maxLength, boolean lineBreaks) {
    var problems = new ArrayList<String>();
    if (text == null || !text.containsKey("de")) {
      problems.add(field + ".de is required");
      return problems;
    }
    if (text.size() > MAX_NOTIFICATION_LOCALES) {
      problems.add(field + " has more than " + MAX_NOTIFICATION_LOCALES + " locales");
    }
    text.forEach(
        (locale, raw) -> {
          String value = raw == null ? "" : raw.replace("\r\n", "\n").strip();
          if (locale == null || !NOTIFICATION_LOCALE.matcher(locale).matches()) {
            problems.add(field + " has an invalid locale '" + locale + "'");
          } else if (value.isEmpty()) {
            problems.add(field + "." + locale + " is empty");
          } else if (value.codePointCount(0, value.length()) > maxLength) {
            problems.add(field + "." + locale + " is longer than " + maxLength + " characters");
          } else if ((lineBreaks ? NOT_PLAIN_LINES : NOT_PLAIN).matcher(value).find()) {
            problems.add(
                field + "." + locale + " must be plain text without < or >, control characters"
                    + (lineBreaks ? "" : " or line breaks"));
          }
        });
    return problems;
  }
}
