package org.oriso.addonservice.config;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Describes a failed call for the log without the request path or response body Spring quotes in the message. */
public final class SafeErrors {

  private SafeErrors() {}

  public static String describe(Throwable error) {
    if (error instanceof RestClientResponseException response) {
      return "HTTP " + response.getStatusCode().value();
    }
    if (error instanceof RestClientException) {
      return NestedExceptionUtils.getMostSpecificCause(error).getClass().getSimpleName();
    }
    return error.toString();
  }
}
