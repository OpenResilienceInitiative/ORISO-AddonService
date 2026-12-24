package org.oriso.addonservice.host;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.oriso.addonservice.manifest.AddonManifest;
import org.oriso.addonservice.manifest.Slot;
import org.oriso.addonservice.registry.RegisteredAddon;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The optional buttons of a notification. Each leads to a slot of an app of the add-on and may
 * pass a few ids to that app. Params are stored in the recipient's feed in plain text, so they
 * must be ids, never personal data.
 */
public final class NotificationActions {

  public static final int MAX_ACTIONS = 2;
  public static final int MAX_LABEL_LENGTH = 40;
  public static final int MAX_PARAMS = 5;

  private static final Pattern PARAM_KEY = Pattern.compile("^[a-z][a-zA-Z0-9]{0,31}$");
  private static final Pattern PARAM_VALUE = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");

  public record Action(Map<String, String> label, Target target) {}

  public record Target(String appId, String slot, Map<String, String> params) {}

  private NotificationActions() {}

  /** Problems with the shape of the actions, before the add-on and recipient are known. */
  public static List<String> problems(List<Action> actions) {
    var problems = new ArrayList<String>();
    if (actions == null) {
      return problems;
    }
    if (actions.size() > MAX_ACTIONS) {
      problems.add("at most " + MAX_ACTIONS + " actions are allowed");
      return problems;
    }
    for (int i = 0; i < actions.size(); i++) {
      String field = "actions[" + i + "]";
      Action action = actions.get(i);
      if (action == null) {
        problems.add(field + " is empty");
        continue;
      }
      problems.addAll(LocalizedText.notificationProblems(field + ".label", action.label(), MAX_LABEL_LENGTH, false));
      Target target = action.target();
      if (target == null) {
        problems.add(field + ".target is required");
        continue;
      }
      if (target.appId() == null || target.appId().isBlank()) {
        problems.add(field + ".target.appId is required");
      }
      if (target.slot() == null || target.slot().isBlank()) {
        problems.add(field + ".target.slot is required");
      }
      problems.addAll(paramProblems(field + ".target.params", target.params()));
    }
    return problems;
  }

  private static List<String> paramProblems(String field, Map<String, String> params) {
    var problems = new ArrayList<String>();
    if (params == null) {
      return problems;
    }
    if (params.size() > MAX_PARAMS) {
      problems.add(field + " has more than " + MAX_PARAMS + " entries");
    }
    params.forEach(
        (key, value) -> {
          if (key == null || !PARAM_KEY.matcher(key).matches()) {
            problems.add(field + " has an invalid key '" + key + "' (" + PARAM_KEY.pattern() + ")");
          } else if (value == null || !PARAM_VALUE.matcher(value).matches()) {
            problems.add(field + "." + key + " must match " + PARAM_VALUE.pattern());
          }
        });
    return problems;
  }

  /**
   * Checks that every action leads to a slot of an app of the add-on that the recipient can open
   * and returns them as UserService stores them.
   */
  public static List<Map<String, Object>> resolve(
      RegisteredAddon addon, List<Action> actions, Collection<String> recipientRoles) {
    var resolved = new ArrayList<Map<String, Object>>();
    if (actions == null) {
      return resolved;
    }
    for (int i = 0; i < actions.size(); i++) {
      String field = "actions[" + i + "].target";
      Target target = actions.get(i).target();
      AddonManifest.App app =
          addon
              .app(target.appId())
              .orElseThrow(() -> badRequest(field + ".appId '" + target.appId() + "' is not an app of the add-on"));
      if (!app.slots().contains(target.slot())) {
        throw badRequest(field + ": app '" + app.id() + "' has no slot '" + target.slot() + "'");
      }
      if (!Slot.fromId(target.slot()).map(s -> s.isVisibleTo(recipientRoles)).orElse(false)) {
        throw badRequest(field + ": the recipient cannot open slot '" + target.slot() + "'");
      }
      var resolvedTarget = new LinkedHashMap<String, Object>();
      resolvedTarget.put("appId", app.id());
      resolvedTarget.put("slot", target.slot());
      resolvedTarget.put("params", target.params() == null ? Map.of() : target.params());
      var action = new LinkedHashMap<String, Object>();
      action.put("label", actions.get(i).label());
      action.put("target", resolvedTarget);
      resolved.add(action);
    }
    return resolved;
  }

  public static boolean needSession(List<Action> actions) {
    return actions != null
        && actions.stream()
            .anyMatch(a -> Slot.fromId(a.target().slot()).map(Slot::requiresSession).orElse(false));
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
