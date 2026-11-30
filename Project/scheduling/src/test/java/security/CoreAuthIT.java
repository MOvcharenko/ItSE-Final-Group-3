package security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import app.SchedulingApplication;
import persistence.AppUserRepository;

@SpringBootTest(classes = SchedulingApplication.class, properties = {
		"spring.datasource.url=jdbc:h2:mem:core-auth;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
		"scheduling.auth.core.portal-url=http://localhost:5173", "scheduling.auth.core.module-key=integration-test-key" })
@AutoConfigureMockMvc
@ActiveProfiles("core")
class CoreAuthIT {

	private static final AtomicBoolean TICKET_USED = new AtomicBoolean();
	private static final AtomicBoolean REVOKED = new AtomicBoolean();
	private static final AtomicInteger STAFF_CALLS = new AtomicInteger();
	private static final HttpServer CORE = startCore();

	@Autowired MockMvc mvc;
	@Autowired AppUserRepository users;

	@DynamicPropertySource
	static void coreUrl(DynamicPropertyRegistry registry) {
		registry.add("scheduling.auth.core.api-url", () -> "http://127.0.0.1:" + CORE.getAddress().getPort());
	}

	@AfterAll
	static void stopCore() {
		CORE.stop(0);
	}

	@Test
	void exchangesTicketAndRejectsReplayAndRevocation() throws Exception {
		mvc.perform(get("/auth/config")).andExpect(status().isOk())
				.andExpect(jsonPath("$.mode").value("core"))
				.andExpect(jsonPath("$.portalUrl").value("http://localhost:5173"))
				.andExpect(jsonPath("$.moduleKey").doesNotExist());
		mvc.perform(post("/auth/core-exchange").contentType(MediaType.APPLICATION_JSON).content("""
				{"ticket":"once"}
				""")).andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
				.andExpect(jsonPath("$.access_token").value("opaque-launch-token"));
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer opaque-launch-token"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.id").value("42"))
				.andExpect(jsonPath("$.role").value("SCHEDULER"));
		mvc.perform(post("/auth/core-exchange").contentType(MediaType.APPLICATION_JSON).content("""
				{"ticket":"once"}
				""")).andExpect(status().isUnauthorized());
		mvc.perform(post("/auth/core-logout")).andExpect(status().isUnauthorized());
		mvc.perform(post("/auth/core-logout").header(HttpHeaders.AUTHORIZATION, "Bearer opaque-launch-token"))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer opaque-launch-token"))
				.andExpect(status().isUnauthorized());
	}

	@Test
	void distinguishesTicketFailuresFromCoreConfigurationAndAvailability() throws Exception {
		mvc.perform(post("/auth/core-exchange").contentType(MediaType.APPLICATION_JSON).content("{\"ticket\":\"ended\"}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail").value("Your Core session has ended. Sign in again."));
		mvc.perform(post("/auth/core-exchange").contentType(MediaType.APPLICATION_JSON).content("{\"ticket\":\"bad-key\"}"))
				.andExpect(status().isServiceUnavailable());
		mvc.perform(post("/auth/core-exchange").contentType(MediaType.APPLICATION_JSON).content("{\"ticket\":\"denied\"}"))
				.andExpect(status().isForbidden());
	}

	@Test
	void keepsAuthModesIsolatedAndEnforcesCoreRoles() throws Exception {
		mvc.perform(post("/dev/token")).andExpect(status().isUnauthorized());
		mvc.perform(get("/health")).andExpect(status().isOk());
		mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer student"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.role").value("STUDENT"));
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer instructor"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.role").value("INSTRUCTOR"))
				.andExpect(jsonPath("$.name").value("92"));
		mvc.perform(get("/api/subjects").header(HttpHeaders.AUTHORIZATION, "Bearer instructor"))
				.andExpect(status().isForbidden());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer other-module"))
				.andExpect(status().isUnauthorized());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer expired"))
				.andExpect(status().isUnauthorized());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer unavailable"))
				.andExpect(status().isServiceUnavailable());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer scheduler"))
				.andExpect(status().isOk());
		assertThat(users.findAuthorizedDepartments("42")).contains("Computer Science");
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer scheduler-proposed"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.role").value("SCHEDULER"));
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer operator"))
				.andExpect(status().isForbidden());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer viewer"))
				.andExpect(status().isForbidden());
		mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer unauthorized-student"))
				.andExpect(status().isForbidden());
		mvc.perform(post("/api/terms").header(HttpHeaders.AUTHORIZATION, "Bearer scheduler-no-departments")
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"name":"Spring 2027","startDate":"2027-01-15","endDate":"2027-05-15"}
						""")).andExpect(status().isForbidden());
	}

	@Test
	void skipsTheUnimplementedStaffDirectoryByDefault() throws Exception {
		mvc.perform(get("/api/instructors").header(HttpHeaders.AUTHORIZATION, "Bearer scheduler"))
				.andExpect(status().isOk());
		assertThat(STAFF_CALLS.get()).isZero();
	}

	private static HttpServer startCore() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/api/v1/", CoreAuthIT::handleCoreRequest);
			server.start();
			return server;
		} catch (IOException e) {
			throw new IllegalStateException("Could not start the Core test server", e);
		}
	}

	private static void handleCoreRequest(HttpExchange exchange) throws IOException {
		try (exchange) {
			if ("/api/v1/auth/logout".equals(exchange.getRequestURI().getPath())) {
				if ("POST".equals(exchange.getRequestMethod())
						&& "Bearer opaque-launch-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))
						&& exchange.getRequestHeaders().getFirst("X-Module-Key") == null) {
					REVOKED.set(true);
					exchange.sendResponseHeaders(204, -1);
				} else {
					reply(exchange, 400, "{}");
				}
				return;
			}
			if (!"integration-test-key".equals(exchange.getRequestHeaders().getFirst("X-Module-Key"))) {
				reply(exchange, 401, "{\"detail\":\"Invalid module credentials\"}");
				return;
			}
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			switch (exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()) {
				case "POST /api/v1/auth/module-exchange" -> exchangeTicket(exchange, JsonPath.read(body, "$.ticket"));
				case "POST /api/v1/auth/introspect" -> introspect(exchange, JsonPath.read(body, "$.token"));
				case "GET /api/v1/integrations/staff" -> {
					STAFF_CALLS.incrementAndGet();
					reply(exchange, 404, "{\"detail\":\"Not Found\"}");
				}
				default -> reply(exchange, 404, "{}");
			}
		}
	}

	private static void exchangeTicket(HttpExchange exchange, String ticket) throws IOException {
		if (exchange.getRequestHeaders().getFirst("Authorization") != null) {
			reply(exchange, 422, "{}");
			return;
		}
		if ("once".equals(ticket) && TICKET_USED.compareAndSet(false, true)) {
			reply(exchange, 200, """
					{"module":"scheduling","access_token":"opaque-launch-token","token_type":"bearer",
					 "expires_at":"2027-01-01T00:00:00Z"}
					""");
			return;
		}
		switch (ticket) {
			case "ended" -> reply(exchange, 401, "{\"detail\":\"Session is no longer active\"}");
			case "bad-key" -> reply(exchange, 401, "{\"detail\":\"Invalid module credentials\"}");
			case "denied" -> reply(exchange, 403, "{\"detail\":\"Module access denied\"}");
			default -> reply(exchange, 400, "{\"detail\":\"SSO ticket is invalid, expired or already used\"}");
		}
	}

	private static void introspect(HttpExchange exchange, String token) throws IOException {
		if ("unavailable".equals(token)) {
			reply(exchange, 503, "{}");
			return;
		}
		if ("opaque-launch-token".equals(token) && REVOKED.get()) {
			reply(exchange, 200, "{\"active\":false}");
			return;
		}
		String role = switch (token) {
			case "student", "unauthorized-student" -> "Student";
			case "instructor" -> "Faculty";
			case "viewer" -> "Viewer";
			default -> "Operator";
		};
		String module = "other-module".equals(token) ? "other" : "scheduling";
		String id = switch (role) {
			case "Student" -> "91";
			case "Faculty" -> "92";
			default -> "42";
		};
		long exp = Instant.now().plusSeconds("expired".equals(token) ? -60 : 60).getEpochSecond();
		String department = "scheduler".equals(token) ? ",\"department\":\"Computer Science\"" : "";
		String permissions = switch (token) {
			case "scheduler", "scheduler-no-departments", "opaque-launch-token" -> "\"modules.scheduling\",\"scheduling.manage\"";
			case "scheduler-proposed" -> "\"modules.scheduling\",\"scheduling.schedule\"";
			case "unauthorized-student" -> "";
			default -> "\"modules.scheduling\"";
		};
		reply(exchange, 200, """
				{"active":true,"sub":"%s","exp":%d,"module":"%s","role":"%s",
				 "permissions":[%s]%s}
				""".formatted(id, exp, module, role, permissions, department));
	}

	private static void reply(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}
}
