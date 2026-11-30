package security;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import domain.Role;
import integration.CorePlatformClient;
import integration.CorePlatformClient.Introspection;

/** Adapts Core's verified claims to the principal used by Scheduling's authorization and profile sync. */
@Component
@ConditionalOnProperty(name = "scheduling.auth.mode", havingValue = "core")
class CoreJwtDecoder implements JwtDecoder {

	static final String MODULE = "scheduling";

	/**
	 * Core permissions that grant the Scheduler role to an Administrator, Staff, Operator or Viewer account.
	 * "scheduling.manage" is the current integration contract; "scheduling.schedule" is the name in Core's
	 * proposal. Both are accepted until Core confirms which one it ships; drop the unused one afterwards.
	 */
	static final Set<String> SCHEDULER_PERMISSIONS = Set.of("scheduling.manage", "scheduling.schedule");

	private final CorePlatformClient core;
	private final Clock clock;

	CoreJwtDecoder(CorePlatformClient core, Clock clock) {
		this.core = core;
		this.clock = clock;
	}

	@Override
	public Jwt decode(String token) {
		Introspection result;
		try {
			result = core.introspect(token);
		} catch (RestClientException e) {
			throw new JwtException("Core Platform could not verify the session.", e);
		}
		if (result == null || result.active() == null) {
			throw new JwtException("Core Platform returned an invalid introspection response.");
		}
		if (!result.active() || !MODULE.equals(result.module()) || result.sub() == null || result.sub().isBlank()
				|| result.exp() == null || result.exp() <= clock.instant().getEpochSecond()
				|| result.exp() > Instant.MAX.getEpochSecond()) {
			throw new BadJwtException("This Scheduling session is invalid or has expired.");
		}
		Role role = schedulingRole(result);
		String department = result.department() == null ? "" : result.department().strip();
		List<String> departments = role == Role.SCHEDULER && !department.isEmpty() ? List.of(department) : List.of();
		Jwt.Builder jwt = Jwt.withTokenValue(token).header("typ", "JWT").subject(result.sub())
				.expiresAt(Instant.ofEpochSecond(result.exp()))
				.claim(SecurityConfig.DEPARTMENTS_CLAIM, departments);
		if (role != null) {
			jwt.claim(SecurityConfig.ROLE_CLAIM, role.name());
		}
		if (result.department() != null) {
			jwt.claim(SecurityConfig.DEPARTMENT_CLAIM, department);
		}
		return jwt.build();
	}

	private static Role schedulingRole(Introspection result) {
		if (result.role() == null || result.permissions() == null || !result.permissions().contains("modules.scheduling")) {
			return null;
		}
		return switch (result.role()) {
			case "Faculty" -> Role.INSTRUCTOR;
			case "Student" -> Role.STUDENT;
			case "Administrator", "Staff", "Operator", "Viewer" ->
				result.permissions().stream().anyMatch(SCHEDULER_PERMISSIONS::contains) ? Role.SCHEDULER : null;
			default -> null;
		};
	}
}
