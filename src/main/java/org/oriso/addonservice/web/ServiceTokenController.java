package org.oriso.addonservice.web;

import java.util.Map;
import org.oriso.addonservice.serviceaccess.ServiceAccessService;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /addons/service-token}: an add-on exchanges its service account token (or, outside
 * the cluster, its configured secret) for a token of its own for one Träger.
 */
@RestController
public class ServiceTokenController {

  private final ServiceAccessService serviceAccess;

  public ServiceTokenController(ServiceAccessService serviceAccess) {
    this.serviceAccess = serviceAccess;
  }

  @PostMapping("/addons/service-token")
  public Map<String, Object> token(
      @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @RequestBody Request request) {
    String credential =
        authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
            ? authorization.substring(7).trim()
            : null;
    return serviceAccess.issue(credential, request.tenantId());
  }

  public record Request(Long tenantId) {}
}
