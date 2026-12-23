package org.oriso.addonservice.host;

import java.util.List;
import org.oriso.addonservice.security.Role;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

/** The claims of an add-on token, as an add-on backend presents it to the host API. */
public record HostToken(
    String addon,
    String userId,
    String username,
    List<String> roles,
    Long tenantId,
    Long agencyId,
    Long sessionId,
    String askerId,
    String eventId,
    String consultantId) {

  public static HostToken from(Jwt jwt) {
    List<String> audience = jwt.getAudience();
    if (audience == null || audience.size() != 1) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token is not for one add-on");
    }
    List<String> roles = jwt.getClaimAsStringList("roles");
    return new HostToken(
        audience.getFirst(),
        jwt.getSubject(),
        jwt.getClaimAsString("username"),
        roles == null ? List.of() : List.copyOf(roles),
        number(jwt.getClaim("tenantId")),
        number(jwt.getClaim("agencyId")),
        number(jwt.getClaim("sessionId")),
        jwt.getClaimAsString("askerId"),
        jwt.getClaimAsString("eventId"),
        jwt.getClaimAsString("consultantId"));
  }

  /** A token of the AddonService's own calls (statistics, lifecycle events), not of a user request. */
  public boolean isService() {
    return roles.contains(AddonTokenIssuer.SERVICE_ROLE);
  }

  /** The service token of a lifecycle event delivery that names its session and counsellor. */
  public boolean isEventScoped() {
    return isService() && eventId != null && sessionId != null && consultantId != null && !consultantId.isBlank();
  }

  public boolean isAnonymous() {
    return roles.contains(Role.ANONYMOUS);
  }

  /** Visitors in the registration have no account: nothing personal can be read or written for them. */
  public HostToken requireUser() {
    if (isAnonymous() || userId == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not available with an anonymous token");
    }
    return this;
  }

  public long requireTenant() {
    if (tenantId == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No Träger in token");
    }
    return tenantId;
  }

  private static Long number(Object claim) {
    return claim instanceof Number number ? number.longValue() : null;
  }
}
