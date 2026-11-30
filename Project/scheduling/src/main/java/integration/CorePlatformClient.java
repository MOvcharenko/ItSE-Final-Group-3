package integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonProperty;

import security.ProfileSync;

@Component
@ConditionalOnProperty(name = "scheduling.auth.mode", havingValue = "core")
public class CorePlatformClient {

	private final RestClient http;
	private final String portalUrl;
	private final String moduleKey;

	public CorePlatformClient(@Value("${scheduling.auth.core.api-url:}") String apiUrl,
			@Value("${scheduling.auth.core.module-key:}") String moduleKey,
			@Value("${scheduling.auth.core.portal-url:}") String portalUrl) {
		this.portalUrl = httpUrl(portalUrl, "scheduling.auth.core.portal-url");
		if (moduleKey.isBlank()) {
			throw new IllegalStateException("Set scheduling.auth.core.module-key for Core authentication.");
		}
		this.moduleKey = moduleKey;
		JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(3)).build());
		requests.setReadTimeout(Duration.ofSeconds(5));
		this.http = RestClient.builder().requestFactory(requests)
				.baseUrl(httpUrl(apiUrl, "scheduling.auth.core.api-url"))
				.build();
	}

	public String portalUrl() {
		return portalUrl;
	}

	public Exchange exchange(String ticket) {
		return http.post().uri("/api/v1/auth/module-exchange")
				.header("X-Module-Key", moduleKey)
				.contentType(MediaType.APPLICATION_JSON).body(new TicketRequest(ticket))
				.retrieve().body(Exchange.class);
	}

	public Introspection introspect(String token) {
		return http.post().uri("/api/v1/auth/introspect")
				.header("X-Module-Key", moduleKey)
				.contentType(MediaType.APPLICATION_JSON).body(new IntrospectionRequest(token))
				.retrieve().body(Introspection.class);
	}

	public List<ProfileSync.Staff> staff() {
		return http.get().uri("/api/v1/integrations/staff")
				.header("X-Module-Key", moduleKey)
				.retrieve().body(new ParameterizedTypeReference<>() { });
	}

	public void logout(String token) {
		var response = http.post().uri("/api/v1/auth/logout").headers(headers -> headers.setBearerAuth(token))
				.retrieve().toBodilessEntity();
		if (response.getStatusCode() != HttpStatus.NO_CONTENT) {
			throw new RestClientException("Core Platform did not confirm logout.");
		}
	}

	private static String httpUrl(String value, String property) {
		URI url;
		try {
			url = URI.create(value);
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException("Set " + property + " to a valid HTTP(S) URL.");
		}
		if (url.getHost() == null || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
				|| url.getRawQuery() != null || url.getRawFragment() != null || url.getRawUserInfo() != null) {
			throw new IllegalStateException("Set " + property + " to a valid HTTP(S) URL.");
		}
		return value.replaceAll("/+$", "");
	}

	private record TicketRequest(String ticket) {
		@Override
		public String toString() {
			return "TicketRequest[redacted]";
		}
	}

	private record IntrospectionRequest(String token) {
		@Override
		public String toString() {
			return "IntrospectionRequest[redacted]";
		}
	}

	public record Exchange(@JsonProperty("access_token") String accessToken, String module) {
		@Override
		public String toString() {
			return "Exchange[redacted]";
		}
	}

	public record Introspection(Boolean active, String sub, Long exp, String module, String role,
			List<String> permissions, String department) { }
}
