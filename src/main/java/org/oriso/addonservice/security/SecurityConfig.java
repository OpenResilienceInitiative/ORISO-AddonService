package org.oriso.addonservice.security;

import jakarta.servlet.DispatcherType;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

  /** Add-on backends call the host API with the AddonService's own tokens, not Keycloak's. */
  @Bean
  @Order(1)
  SecurityFilterChain hostApi(HttpSecurity http, AddonTokenIssuer tokens) throws Exception {
    http.securityMatcher("/addons/host/**")
        .csrf(csrf -> csrf.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
        .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.decoder(tokens.decoder())));
    return http.build();
  }

  /**
   * An add-on exchanges its own credential for a token (ServiceTokenController checks it), so
   * Spring Security neither expects nor reads a token here.
   */
  @Bean
  @Order(0)
  SecurityFilterChain serviceToken(HttpSecurity http) throws Exception {
    http.securityMatcher("/addons/service-token")
        .csrf(csrf -> csrf.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
    return http.build();
  }

  /**
   * The registration, for visitors without an account. No resource server here, so an
   * Authorization header the browser may send is ignored instead of rejected.
   */
  @Bean
  @Order(2)
  SecurityFilterChain publicRegistration(HttpSecurity http) throws Exception {
    http.securityMatcher("/addons/public/registration", "/addons/*/public/api/**")
        .csrf(csrf -> csrf.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
    return http.build();
  }

  @Bean
  @Order(3)
  SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    // Only bearer tokens in the Authorization header are accepted, never cookies,
    // so the double-submit CSRF check of the other services is not needed here.
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            authorize ->
                authorize
                    // Let the servlet container render the original error status. A direct
                    // request to /error is still subject to the authentication rule below.
                    .dispatcherTypeMatchers(DispatcherType.ERROR)
                    .permitAll()
                    .requestMatchers("/actuator/health/**", "/actuator/health")
                    .permitAll()
                    .requestMatchers("/addons/.well-known/jwks.json")
                    .permitAll()
                    // Add-on bundles and their assets carry no user data and are loaded
                    // with import(), which cannot send an Authorization header.
                    .requestMatchers("/addons/*/ui/**")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> {}));
    return http.build();
  }
}
