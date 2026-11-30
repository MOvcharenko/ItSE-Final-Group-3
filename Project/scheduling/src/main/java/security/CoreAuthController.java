package security;

import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.annotation.JsonProperty;

import integration.CorePlatformClient;
import integration.CorePlatformClient.Exchange;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

@RestController
@ConditionalOnProperty(name = "scheduling.auth.mode", havingValue = "core")
class CoreAuthController {

	private final CorePlatformClient core;
	private final CurrentUserProvider currentUser;

	CoreAuthController(CorePlatformClient core, CurrentUserProvider currentUser) {
		this.core = core;
		this.currentUser = currentUser;
	}

	@PostMapping(path = "/auth/core-exchange", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<TokenResponse> exchange(@Valid @RequestBody TicketRequest request) {
		Exchange result;
		try {
			result = core.exchange(request.ticket());
		} catch (RestClientResponseException e) {
			if (e.getStatusCode().value() == 400) {
				throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "This sign-in link is invalid or expired.");
			}
			if (e.getStatusCode().value() == 403) {
				throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This Core account does not have access to Scheduling.");
			}
			if (e.getStatusCode().value() == 401) {
				CoreError error = e.getResponseBodyAs(CoreError.class);
				if (error != null && "Session is no longer active".equals(error.detail())) {
					throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Your Core session has ended. Sign in again.");
				}
			}
			throw unavailable();
		} catch (RestClientException e) {
			throw unavailable();
		}
		if (result == null || result.accessToken() == null || result.accessToken().isBlank()
				|| !CoreJwtDecoder.MODULE.equals(result.module())) {
			throw unavailable();
		}
		return ResponseEntity.ok().cacheControl(CacheControl.noStore())
				.body(new TokenResponse(result.accessToken()));
	}

	@PostMapping("/auth/core-logout")
	ResponseEntity<Void> logout(@AuthenticationPrincipal Jwt jwt) {
		try {
			core.logout(jwt.getTokenValue());
		} catch (RestClientResponseException e) {
			if (e.getStatusCode().value() != 401) {
				throw logoutUnavailable();
			}
		} catch (RestClientException e) {
			throw logoutUnavailable();
		}
		return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
	}

	@GetMapping("/api/me")
	ResponseEntity<Map<String, String>> me() {
		CurrentUser user = currentUser.get();
		return ResponseEntity.ok().cacheControl(CacheControl.noStore())
				.body(Map.of("id", user.id(), "name", user.displayName(), "role", user.role().name()));
	}

	private static ResponseStatusException unavailable() {
		return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Core Platform sign-in is temporarily unavailable.");
	}

	private static ResponseStatusException logoutUnavailable() {
		return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Core Platform could not sign you out. Try again.");
	}

	private record CoreError(String detail) { }

	record TicketRequest(@NotBlank String ticket) {
		@Override
		public String toString() {
			return "TicketRequest[redacted]";
		}
	}

	record TokenResponse(@JsonProperty("access_token") String accessToken) {
		@Override
		public String toString() {
			return "TokenResponse[redacted]";
		}
	}
}
