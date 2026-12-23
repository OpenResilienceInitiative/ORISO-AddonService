package org.oriso.addonservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

class SafeErrorsTest {

  @Test
  void namesTheFailureWithoutPathOrBody() {
    var unreachable =
        new ResourceAccessException(
            "I/O error on GET request for \"http://userservice/users/consultants/sessions/4711\"", new ConnectException());
    var refused =
        HttpServerErrorException.create(
            HttpStatus.INTERNAL_SERVER_ERROR, "Error", null, "asker-7".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

    assertThat(SafeErrors.describe(unreachable)).isEqualTo("ConnectException");
    assertThat(SafeErrors.describe(refused)).isEqualTo("HTTP 500");
    assertThat(SafeErrors.describe(new IllegalStateException("not configured"))).contains("not configured");
  }
}
