package ledgerly.identity;

import jakarta.servlet.http.HttpServletResponse;
import ledgerly.platform.RequestIdFilter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.transaction.support.TransactionOperations;

@Configuration
@EnableMethodSecurity
class SecurityConfiguration {

	@Bean
	PasswordEncoder passwordEncoder() {
		return new BCryptPasswordEncoder(10);
	}

	/**
	 * Session storage runs without a surrounding transaction. Reading a session and refreshing its
	 * last access time are one statement each, so a transaction only added a COMMIT round trip to
	 * every request. The one multi-statement case is creating a session at login: if it fails
	 * half-way, what remains is a session row without attributes, which authenticates nobody and
	 * is removed by the expiry clean-up.
	 */
	@Bean
	@Qualifier("springSessionTransactionOperations")
	TransactionOperations springSessionTransactionOperations() {
		return TransactionOperations.withoutTransaction();
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, IdentityService identity) throws Exception {
		http
				// The session cookie is SameSite=Lax and the API accepts JSON bodies only, so a
				// cross-site form cannot reach a state-changing endpoint. No CSRF token is used.
				.csrf(csrf -> csrf.disable())
				.formLogin(form -> form.disable())
				.httpBasic(basic -> basic.disable())
				.logout(logout -> logout.disable())
				.requestCache(cache -> cache.disable())
				.securityContext(context -> context.requireExplicitSave(true))
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.NEVER))
				.authorizeHttpRequests(auth -> auth
						.requestMatchers("/health", "/api/auth/login", "/api/auth/logout", "/error").permitAll()
						// The bank has no session. Its notifications are authenticated by their signature instead.
						.requestMatchers("/webhooks/bank").permitAll()
						// Neither has the payment gateway. What it sends is only a hint; the facts are fetched from it.
						.requestMatchers("/webhooks/toss").permitAll()
						.requestMatchers("/api/**").authenticated()
						// What is left is the built Vue application: files and page paths that answer with
						// index.html (see WebAppConfiguration). It holds no data; every figure comes from /api.
						.requestMatchers(HttpMethod.GET, "/**").permitAll()
						.requestMatchers(HttpMethod.HEAD, "/**").permitAll()
						.anyRequest().authenticated())
				.exceptionHandling(errors -> errors
						.authenticationEntryPoint((request, response, e) ->
								write(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED", "Sign in first"))
						.accessDeniedHandler((request, response, e) ->
								write(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "Your role does not allow this action")))
				.addFilterBefore(new SessionAuthFilter(identity), AuthorizationFilter.class);
		return http.build();
	}

	private static void write(HttpServletResponse response, int status, String code, String message) throws java.io.IOException {
		response.setStatus(status);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding("UTF-8");
		String requestId = RequestIdFilter.current();
		response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\",\"requestId\":\""
				+ (requestId == null ? "" : requestId) + "\"}");
	}
}
