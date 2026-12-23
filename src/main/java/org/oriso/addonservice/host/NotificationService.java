package org.oriso.addonservice.host;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.oriso.addonservice.config.AddonProperties;
import org.oriso.addonservice.lifecycle.EventDeliveryRepository;
import org.oriso.addonservice.manifest.AddonManifest;
import org.oriso.addonservice.manifest.Slot;
import org.oriso.addonservice.registry.RegisteredAddon;
import org.oriso.addonservice.security.Role;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.oriso.addonservice.visibility.VisibilityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Notifications from add-ons. An add-on can only address the user of its token, for a counsellor
 * in a session that session's client, the counsellors of the token's client, or, with the token
 * of a lifecycle event delivery, the counsellor that event names; UserService decides how they
 * are delivered.
 */
@Service
public class NotificationService {

  public static final String SELF = "self";
  public static final String ASKER = "asker";
  public static final String COUNSELLORS = "counsellors";
  public static final String EVENT_CONSULTANT = "event-consultant";
  private static final Set<String> RECIPIENTS = Set.of(SELF, ASKER, COUNSELLORS, EVENT_CONSULTANT);

  private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final RestClient userService;
  private final String notificationsPath;
  private final TechnicalClientToken technicalToken;
  private final VisibilityService visibility;
  private final ContextService context;
  private final EventDeliveryRepository deliveries;
  private final Clock clock;

  public NotificationService(
      AddonProperties properties,
      TechnicalClientToken technicalToken,
      VisibilityService visibility,
      ContextService context,
      EventDeliveryRepository deliveries,
      Clock clock,
      RestClient.Builder restClient) {
    var requestFactory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    requestFactory.setReadTimeout(TIMEOUT);
    this.userService =
        restClient
            .requestFactory(requestFactory)
            .baseUrl(properties.userService().baseUrl().toString())
            .build();
    this.notificationsPath = properties.userService().notificationsPath();
    this.technicalToken = technicalToken;
    this.visibility = visibility;
    this.context = context;
    this.deliveries = deliveries;
    this.clock = clock;
  }

  /**
   * Validates the notification, sends it to UserService and returns UserService's id; for
   * {@code counsellors} one notification per counsellor of the client and the list of ids.
   */
  public Object send(RegisteredAddon addon, HostToken token, NotificationRequest request) {
    long tenantId = token.requireTenant();
    var problems = new ArrayList<String>();
    if (!RECIPIENTS.contains(request.recipient())) {
      problems.add("recipient must be 'self', 'asker', 'counsellors' or 'event-consultant'");
    }
    problems.addAll(LocalizedText.problems("title", request.title(), 120));
    problems.addAll(LocalizedText.problems("text", request.text(), 500));
    if (request.appId() == null || request.appId().isBlank()) {
      problems.add("appId is required");
    }
    String slot = request.target() == null ? null : request.target().slot();
    if (slot == null || slot.isBlank()) {
      problems.add("target.slot is required");
    }
    problems.addAll(NotificationActions.problems(request.actions()));
    if (!problems.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join("; ", problems));
    }
    if (EVENT_CONSULTANT.equals(request.recipient()) && !token.isEventScoped()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the token of a lifecycle event can notify its counsellor");
    }
    if (!EVENT_CONSULTANT.equals(request.recipient()) && token.isService()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "A service token can only notify the counsellor of its event");
    }

    AddonManifest.App app = requireApp(addon, request.appId());
    if (!app.slots().contains(slot)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "App '" + app.id() + "' has no slot '" + slot + "'");
    }
    if (COUNSELLORS.equals(request.recipient())) {
      return sendToCounsellors(addon, token, request, app, slot, tenantId);
    }
    if (EVENT_CONSULTANT.equals(request.recipient())) {
      return sendToEventConsultant(addon, token, request, app, slot, tenantId);
    }
    String recipientId = recipient(token, request.recipient());
    List<String> recipientRoles = ASKER.equals(request.recipient()) ? List.of(Role.ASKER) : token.roles();
    if (!Slot.fromId(slot).map(s -> s.isVisibleTo(recipientRoles)).orElse(false)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The recipient cannot open slot '" + slot + "'");
    }
    var actions = NotificationActions.resolve(addon, request.actions(), recipientRoles);
    Long sessionId = null;
    if (requiresSession(slot, request)) {
      if (token.sessionId() == null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The target or an action needs a session in the token");
      }
      sessionId = token.sessionId();
    }

    var payload = new LinkedHashMap<String, Object>();
    payload.put("userId", recipientId);
    payload.put("tenantId", tenantId);
    payload.put("addon", addon.name());
    payload.put("appId", app.id());
    payload.put("slot", slot);
    payload.put("sessionId", sessionId);
    payload.put("important", Boolean.TRUE.equals(request.important()));
    payload.put("title", request.title());
    payload.put("text", request.text());
    putActions(payload, actions);
    visibility.evict(recipientId, addon.name());
    return deliver(addon.name(), payload);
  }

  /**
   * The counsellors of the token's client (a client's own token, or a counsellor's token with a
   * verified session): within the token's agency and, with a session in the token, that session.
   */
  private List<Object> sendToCounsellors(
      RegisteredAddon addon,
      HostToken token,
      NotificationRequest request,
      AddonManifest.App app,
      String slot,
      long tenantId) {
    if (!Slot.fromId(slot).map(s -> s.isVisibleTo(List.of(Role.CONSULTANT))).orElse(false)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Counsellors cannot open slot '" + slot + "'");
    }
    var actions = NotificationActions.resolve(addon, request.actions(), List.of(Role.CONSULTANT));
    var ids = new ArrayList<Object>();
    for (ContextService.Counsellor counsellor : context.counsellorsOf(token)) {
      if (counsellor.userId().equals(token.userId())) {
        continue;
      }
      var payload = new LinkedHashMap<String, Object>();
      payload.put("userId", counsellor.userId());
      payload.put("tenantId", tenantId);
      payload.put("addon", addon.name());
      payload.put("appId", app.id());
      payload.put("slot", slot);
      payload.put("sessionId", requiresSession(slot, request) ? counsellor.sessionId() : null);
      payload.put("important", Boolean.TRUE.equals(request.important()));
      payload.put("title", request.title());
      payload.put("text", request.text());
      putActions(payload, actions);
      visibility.evict(counsellor.userId(), addon.name());
      ids.add(deliver(addon.name(), payload));
    }
    return ids;
  }

  /**
   * The counsellor named by the token of a lifecycle event delivery, if still assigned to the
   * event's session; at most once per event and add-on.
   */
  private Object sendToEventConsultant(
      RegisteredAddon addon,
      HostToken token,
      NotificationRequest request,
      AddonManifest.App app,
      String slot,
      long tenantId) {
    if (!Slot.fromId(slot).map(s -> s.isVisibleTo(List.of(Role.CONSULTANT))).orElse(false)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Counsellors cannot open slot '" + slot + "'");
    }
    var actions = NotificationActions.resolve(addon, request.actions(), List.of(Role.CONSULTANT));
    if (!context.isAssigned(token.consultantId(), tenantId, token.sessionId(), token.agencyId())) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_CONTENT, "The counsellor of the event is no longer assigned to its session");
    }
    // Millisecond precision, so that the stored value compares equal when the claim is released.
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    if (deliveries.markNotified(token.eventId(), addon.name(), now) == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The counsellor of this event has already been notified");
    }
    var payload = new LinkedHashMap<String, Object>();
    payload.put("userId", token.consultantId());
    payload.put("tenantId", tenantId);
    payload.put("addon", addon.name());
    payload.put("appId", app.id());
    payload.put("slot", slot);
    payload.put("sessionId", requiresSession(slot, request) ? token.sessionId() : null);
    payload.put("important", Boolean.TRUE.equals(request.important()));
    payload.put("title", request.title());
    payload.put("text", request.text());
    putActions(payload, actions);
    visibility.evict(token.consultantId(), addon.name());
    try {
      return deliver(addon.name(), payload);
    } catch (ResponseStatusException e) {
      deliveries.unmarkNotified(token.eventId(), addon.name(), now);
      throw e;
    }
  }

  public static AddonManifest.App requireApp(RegisteredAddon addon, String appId) {
    return addon
        .app(appId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown app '" + appId + "'"));
  }

  private static boolean requiresSession(String slot) {
    return Slot.fromId(slot).map(Slot::requiresSession).orElse(false);
  }

  private static boolean requiresSession(String slot, NotificationRequest request) {
    return requiresSession(slot) || NotificationActions.needSession(request.actions());
  }

  private static void putActions(Map<String, Object> payload, List<Map<String, Object>> actions) {
    if (!actions.isEmpty()) {
      payload.put("actions", actions);
    }
  }

  private static String recipient(HostToken token, String recipient) {
    if (SELF.equals(recipient)) {
      return token.userId();
    }
    if (token.askerId() == null || token.askerId().isBlank()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token has no client to notify");
    }
    return token.askerId();
  }

  private Object deliver(String addon, Map<String, Object> payload) {
    try {
      Map<?, ?> response =
          userService
              .post()
              .uri(notificationsPath)
              .header("Authorization", "Bearer " + technicalToken.get())
              .contentType(MediaType.APPLICATION_JSON)
              .body(payload)
              .retrieve()
              .body(Map.class);
      if (response == null || response.get("id") == null) {
        log.warn("UserService accepted a notification of {} without returning an id", addon);
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "UserService returned no id");
      }
      return response.get("id");
    } catch (RestClientResponseException e) {
      if (e.getStatusCode().value() == 401) {
        technicalToken.invalidate();
      }
      log.warn("UserService answered {} for a notification of {}", e.getStatusCode().value(), addon);
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "UserService refused the notification");
    } catch (RestClientException | IllegalStateException e) {
      log.warn("Could not send a notification of {} to UserService: {}", addon, e.getMessage());
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "UserService not reachable");
    }
  }

  public record NotificationRequest(
      String recipient,
      String appId,
      Boolean important,
      Map<String, String> title,
      Map<String, String> text,
      Target target,
      List<NotificationActions.Action> actions) {}

  public record Target(String slot) {}
}
