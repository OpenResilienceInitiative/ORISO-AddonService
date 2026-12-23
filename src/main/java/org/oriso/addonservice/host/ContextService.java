package org.oriso.addonservice.host;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.oriso.addonservice.config.AddonProperties;
import org.oriso.addonservice.manifest.AddonManifest;
import org.oriso.addonservice.security.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Who a person is in counselling, from UserService: their sessions with agency and counsellor,
 * their agencies and the counsellors involved. Always within the Träger of the token; with an
 * agency in the token, only that agency's sessions and counsellors.
 */
@Service
public class ContextService {

  private static final Logger log = LoggerFactory.getLogger(ContextService.class);

  public static final String SELF = "self";
  public static final String ASKER = "asker";

  private final AddonProperties.UserService properties;
  private final CoreReadClient core;
  private final Clock clock;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  public ContextService(AddonProperties properties, CoreReadClient core, Clock clock) {
    this.properties = properties.userService();
    this.core = core;
    this.clock = clock;
  }

  /**
   * {@code subject} is {@code self} (the token's user) or {@code asker} (the client of the
   * token's session, verified by the AddonService when the token was issued). Without a subject,
   * the token's client is meant if it has one, else the token's user.
   */
  public Map<String, Object> context(HostToken token, String subject) {
    long tenantId = token.requireTenant();
    String userId = subjectId(token, subject);
    Map<String, Object> context = read(userId, tenantId);
    return token.agencyId() == null ? context : withinAgency(context, token.agencyId());
  }

  /**
   * The context, and for an add-on that declares {@code client.profile}:
   *
   * <ul>
   *   <li>{@code clientProfile} when the token is a counsellor's in a case: the registration data
   *       the counsellor's client profile shows for that session;
   *   <li>{@code registration} when the token is a client's own and the subject is that client:
   *       the registration data of each of the client's sessions in the context.
   * </ul>
   *
   * Without them (older UserService, core not reachable) the rest of the context is still answered.
   */
  public Map<String, Object> context(AddonManifest manifest, HostToken token, String subject) {
    Map<String, Object> context = context(token, subject);
    if (!manifest.wantsClientProfile()) {
      return context;
    }
    if (isOwnClientContext(token, subject)) {
      return withRegistration(context, token);
    }
    if (!isCounsellorCase(token) || !token.askerId().equals(subjectId(token, subject))) {
      return context;
    }
    Map<String, Object> profile = clientProfile(token);
    if (profile == null) {
      return context;
    }
    var withProfile = new LinkedHashMap<>(context);
    withProfile.put("clientProfile", profile);
    return withProfile;
  }

  private static boolean isOwnClientContext(HostToken token, String subject) {
    return token.roles().contains(Role.ASKER)
        && !token.roles().contains(Role.CONSULTANT)
        && (token.askerId() == null || token.askerId().isBlank())
        && token.userId().equals(subjectId(token, subject));
  }

  /**
   * Adds the registration data of the client's own sessions, limited to the sessions the context
   * holds (so to the token's agency, if any).
   */
  private Map<String, Object> withRegistration(Map<String, Object> context, HostToken token) {
    List<Map<?, ?>> registration = registrationOf(token.userId(), token.requireTenant());
    if (registration == null) {
      return context;
    }
    var sessionIds = maps(context.get("sessions")).stream().map(session -> number(session.get("id"))).filter(Objects::nonNull).toList();
    var withRegistration = new LinkedHashMap<>(context);
    withRegistration.put(
        "registration",
        registration.stream().filter(entry -> sessionIds.contains(number(entry.get("sessionId")))).toList());
    return withRegistration;
  }

  private List<Map<?, ?>> registrationOf(String userId, long tenantId) {
    String key = "registration|" + tenantId + "|" + userId;
    Instant now = clock.instant();
    Cached cached = cache.get(key);
    if (cached == null || !now.isBefore(cached.until())) {
      var uri =
          UriComponentsBuilder.fromUri(properties.baseUrl())
              .path(properties.registrationPath())
              .queryParam("userId", userId)
              .queryParam("tenantId", tenantId)
              .encode()
              .build()
              .toUri();
      try {
        cached = new Cached(core.get(uri, "Registration data of a client"), now.plus(properties.contextCacheTtl()));
      } catch (ResponseStatusException e) {
        log.warn("Registration data of a client left out of the context: {}", e.getStatusCode().value());
        return null;
      }
      cache.put(key, cached);
    }
    return maps(cached.context().get("sessions"));
  }

  private static boolean isCounsellorCase(HostToken token) {
    return token.roles().contains(Role.CONSULTANT)
        && token.sessionId() != null
        && token.askerId() != null
        && !token.askerId().isBlank();
  }

  private Map<String, Object> clientProfile(HostToken token) {
    long tenantId = token.requireTenant();
    String key = "profile|" + tenantId + "|" + token.sessionId() + "|" + token.askerId();
    Instant now = clock.instant();
    Cached cached = cache.get(key);
    if (cached != null && now.isBefore(cached.until())) {
      return cached.context();
    }
    var uri =
        UriComponentsBuilder.fromUri(properties.baseUrl())
            .path(properties.clientProfilePath())
            .queryParam("userId", token.askerId())
            .queryParam("sessionId", token.sessionId())
            .queryParam("tenantId", tenantId)
            .encode()
            .build()
            .toUri();
    Map<String, Object> profile;
    try {
      profile = core.get(uri, "Client profile of a session");
    } catch (ResponseStatusException e) {
      log.warn("Client profile of a session left out of the context: {}", e.getStatusCode().value());
      return null;
    }
    cache.put(key, new Cached(profile, now.plus(properties.contextCacheTtl())));
    return profile;
  }

  /** The counsellors of a client, for notifications: id and the session they counsel the client in. */
  public List<Counsellor> counsellorsOf(HostToken token) {
    String askerId = token.askerId() != null && !token.askerId().isBlank() ? token.askerId() : null;
    if (askerId == null && token.roles().contains(Role.ASKER)) {
      askerId = token.userId();
    }
    if (askerId == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token has no client whose counsellors to notify");
    }
    Map<String, Object> context = read(askerId, token.requireTenant());
    if (token.agencyId() != null) {
      context = withinAgency(context, token.agencyId());
    }
    var counsellors = new ArrayList<Counsellor>();
    var seen = new LinkedHashSet<String>();
    for (Map<?, ?> session : maps(context.get("sessions"))) {
      Object consultantId = session.get("consultantId");
      Long sessionId = number(session.get("id"));
      if (consultantId == null || sessionId == null) {
        continue;
      }
      if (token.sessionId() != null && !token.sessionId().equals(sessionId)) {
        continue;
      }
      if (seen.add(consultantId.toString())) {
        counsellors.add(new Counsellor(consultantId.toString(), sessionId));
      }
    }
    return counsellors;
  }

  /** One of the client's own sessions within the Träger, or empty when it is not theirs. */
  public Optional<OwnSession> ownSession(String userId, long tenantId, long sessionId) {
    Map<String, Object> context;
    try {
      context = read(userId, tenantId);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
        return Optional.empty();
      }
      throw e;
    }
    return maps(context.get("sessions")).stream()
        .filter(session -> Objects.equals(number(session.get("id")), sessionId))
        .findFirst()
        .map(session -> new OwnSession(sessionId, number(session.get("agencyId"))));
  }

  private static String subjectId(HostToken token, String subject) {
    String effective = subject == null || subject.isBlank() ? (token.askerId() != null ? ASKER : SELF) : subject;
    if (SELF.equals(effective)) {
      return token.userId();
    }
    if (ASKER.equals(effective)) {
      if (token.askerId() == null || token.askerId().isBlank()) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token has no client");
      }
      return token.askerId();
    }
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "subject must be 'self' or 'asker'");
  }

  private Map<String, Object> read(String userId, long tenantId) {
    String key = tenantId + "|" + userId;
    Instant now = clock.instant();
    Cached cached = cache.get(key);
    if (cached != null && now.isBefore(cached.until())) {
      return cached.context();
    }
    var uri =
        UriComponentsBuilder.fromUri(properties.baseUrl())
            .path(properties.contextPath())
            .queryParam("userId", userId)
            .queryParam("tenantId", tenantId)
            .encode()
            .build()
            .toUri();
    Map<String, Object> context = core.get(uri, "Context of a user");
    cache.put(key, new Cached(context, now.plus(properties.contextCacheTtl())));
    return context;
  }

  /** Keeps only the sessions of one agency and the counsellors of those sessions. */
  static Map<String, Object> withinAgency(Map<String, Object> context, long agencyId) {
    var sessions =
        maps(context.get("sessions")).stream()
            .filter(session -> Objects.equals(number(session.get("agencyId")), agencyId))
            .toList();
    var counsellorIds =
        sessions.stream().map(session -> session.get("consultantId")).filter(Objects::nonNull).map(Object::toString).toList();
    var consultants =
        "consultant".equals(context.get("type"))
            ? maps(context.get("consultants"))
            : maps(context.get("consultants")).stream()
                .filter(consultant -> counsellorIds.contains(String.valueOf(consultant.get("id"))))
                .toList();
    List<?> agencyIds =
        context.get("agencyIds") instanceof List<?> ids
            ? ids.stream().filter(id -> Objects.equals(number(id), agencyId)).toList()
            : List.of();
    var filtered = new LinkedHashMap<>(context);
    filtered.put("agencyIds", agencyIds);
    filtered.put("sessions", sessions);
    filtered.put("consultants", consultants);
    return filtered;
  }

  private static List<Map<?, ?>> maps(Object value) {
    if (!(value instanceof List<?> list)) {
      return List.of();
    }
    return list.stream().filter(Map.class::isInstance).<Map<?, ?>>map(item -> (Map<?, ?>) item).toList();
  }

  private static Long number(Object value) {
    return value instanceof Number number ? number.longValue() : null;
  }

  public record Counsellor(String userId, long sessionId) {}

  public record OwnSession(long sessionId, Long agencyId) {}

  private record Cached(Map<String, Object> context, Instant until) {}
}
