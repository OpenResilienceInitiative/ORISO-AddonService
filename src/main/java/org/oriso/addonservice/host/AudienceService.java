package org.oriso.addonservice.host;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.oriso.addonservice.audit.AuditService;
import org.oriso.addonservice.config.AddonProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Which users of a Träger match, for an add-on's own schedule (e.g. everybody whose first enquiry
 * was four weeks ago): only with the add-on's own token, only within its Träger, user ids or their
 * number only. Every query is recorded in the audit log.
 */
@Service
public class AudienceService {

  static final int MAX_LIMIT = 1000;
  private static final int MAX_VALUES = 200;
  private static final Set<String> ROLES = Set.of("asker", "consultant");
  private static final Set<String> DATES =
      Set.of("registeredFrom", "registeredUntil", "lastUsedFrom", "lastUsedUntil", "enquiryFrom", "enquiryUntil");
  private static final Set<String> FLAGS = Set.of("accepted", "email", "enquiry", "groupChat");
  private static final Set<String> AGES = Set.of("ageFrom", "ageTo");
  private static final Set<String> NUMBERS =
      Set.of(
          "appointmentsMin", "appointmentsMax",
          "activeCasesMin", "activeCasesMax",
          "closedCasesMin", "closedCasesMax");
  /** The other criteria are for one role only. */
  private static final Set<String> FOR_BOTH =
      Set.of(
          "role", "agencyId", "agencyTopic", "agencyRelation", "agencyPostcode",
          "registeredFrom", "registeredUntil", "lastUsedFrom", "lastUsedUntil", "appointmentsMin", "appointmentsMax", "groupChat", "limit", "after");
  private static final Set<String> CONSULTANTS_ONLY =
      Set.of("activeCasesMin", "activeCasesMax", "closedCasesMin", "closedCasesMax");
  /** Criteria that can be given several times: one of the values is enough. */
  private static final Map<String, Pattern> LISTS =
      Map.of(
          "agencyId", Pattern.compile("\\d{1,18}"),
          "gender", Pattern.compile("[A-Za-z_]{1,50}"),
          "relation", Pattern.compile("[A-Za-z_]{1,50}"),
          "topic", Pattern.compile("[^\\p{Cntrl}]{1,200}"),
          "postcode", Pattern.compile("\\d{1,5}"),
          "agencyTopic", Pattern.compile("[^\\p{Cntrl}]{1,200}"),
          "agencyRelation", Pattern.compile("[A-Za-z_]{1,50}"),
          "agencyPostcode", Pattern.compile("\\d{1,5}"));

  private static final Pattern AGE = Pattern.compile("\\d{1,3}");
  private static final Pattern USER_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

  private final AddonProperties.UserService properties;
  private final CoreReadClient core;
  private final AuditService audit;

  public AudienceService(AddonProperties properties, CoreReadClient core, AuditService audit) {
    this.properties = properties.userService();
    this.core = core;
    this.audit = audit;
  }

  /** {@code total}, {@code userIds} and {@code next}, as UserService answers them. */
  public Map<String, Object> find(HostToken token, MultiValueMap<String, String> criteria) {
    if (!token.isAddon()) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Only with the add-on's own token (POST /addons/service-token)");
    }
    long tenantId = token.requireTenant();
    var problems = problems(criteria);
    if (!problems.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join("; ", problems));
    }
    var uri = UriComponentsBuilder.fromUri(properties.baseUrl()).path(properties.audiencePath()).queryParam("tenantId", tenantId);
    // As URI variables, so a value with "&" or "=" stays a value.
    var variables = new ArrayList<Object>();
    criteria.forEach(
        (name, values) ->
            values.forEach(
                value -> {
                  uri.queryParam(name, "{v" + variables.size() + "}");
                  variables.add(value);
                }));
    var answer = core.get(uri.encode().buildAndExpand(variables.toArray()).toUri(), "Audience query of add-on " + token.addon());
    var result = new LinkedHashMap<String, Object>();
    result.put("total", answer.get("total"));
    result.put("userIds", answer.getOrDefault("userIds", List.of()));
    result.put("next", answer.get("next"));
    audit.recordAudienceQuery(token.addon(), tenantId, describe(criteria), answer.get("total"));
    return result;
  }

  /** Unknown criteria are refused, so an add-on never takes a wider answer for the one it meant. */
  private static List<String> problems(MultiValueMap<String, String> criteria) {
    var problems = new ArrayList<String>();
    criteria.forEach(
        (name, values) -> {
          Pattern allowed = LISTS.get(name);
          if (allowed != null) {
            if (values.size() > MAX_VALUES || !values.stream().allMatch(v -> allowed.matcher(v).matches())) {
              problems.add(name + " must match " + allowed.pattern() + ", at most " + MAX_VALUES + " times");
            }
            return;
          }
          if (values.size() != 1) {
            problems.add(name + " can be given once");
            return;
          }
          String value = values.getFirst();
          if (DATES.contains(name)) {
            if (!isInstant(value)) {
              problems.add(name + " must be a time in UTC like 2026-01-31T00:00:00Z");
            }
          } else if (name.equals("role")) {
            // Checked below, also when it is missing.
          } else if (FLAGS.contains(name)) {
            if (!value.equals("true") && !value.equals("false")) {
              problems.add(name + " must be true or false");
            }
          } else if (AGES.contains(name)) {
            if (!AGE.matcher(value).matches()) {
              problems.add(name + " must be an age in years");
            }
          } else if (NUMBERS.contains(name)) {
            if (!value.matches("\\d{1,6}")) {
              problems.add(name + " must be a number");
            }
          } else if (name.equals("after")) {
            if (!USER_ID.matcher(value).matches()) {
              problems.add("after must be the 'next' of the page before");
            }
          } else if (name.equals("limit")) {
            if (!value.matches("\\d{1,4}") || Integer.parseInt(value) > MAX_LIMIT) {
              problems.add("limit must be between 0 and " + MAX_LIMIT);
            }
          } else {
            problems.add("unknown criterion '" + name.replaceAll("[^A-Za-z0-9_-]", "?") + "'");
          }
        });
    String role = criteria.getFirst("role");
    if (role == null || !ROLES.contains(role)) {
      problems.add("role must be 'asker' or 'consultant'");
    } else {
      criteria.keySet().stream()
          .filter(name -> role.equals("asker") ? CONSULTANTS_ONLY.contains(name) : !FOR_BOTH.contains(name) && !CONSULTANTS_ONLY.contains(name))
          .forEach(name -> problems.add(name.replaceAll("[^A-Za-z0-9_-]", "?") + " does not apply to role '" + role + "'"));
    }
    return problems;
  }

  private static boolean isInstant(String value) {
    try {
      Instant.parse(value);
      return true;
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  /** The criteria for the audit log, without the paging. */
  private static String describe(MultiValueMap<String, String> criteria) {
    var parts = new ArrayList<String>();
    criteria.forEach(
        (name, values) -> {
          if (!name.equals("after") && !name.equals("limit")) {
            parts.add(name + "=" + (values.size() > 10 ? values.size() + " values" : String.join(",", values)));
          }
        });
    return String.join(", ", parts);
  }
}
