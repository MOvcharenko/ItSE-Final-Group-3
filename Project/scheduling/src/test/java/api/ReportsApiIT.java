package api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import com.jayway.jsonpath.JsonPath;

import app.SchedulingApplication;
import support.Td1;
import support.Td1Loader;

/** GET /reports?period= for the Core reporting integration. */
@SpringBootTest(classes = SchedulingApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class ReportsApiIT {

	private static final String SCHEDULER_ID = Td1.MAYA_BROOKS;
	private static final String INSTRUCTOR_ID = Td1.L_BIANCHI;
	private static final String STUDENT_ID = Td1.JORDAN_ELLIS;

	@Autowired
	MockMvc mvc;

	@Autowired
	DataSource dataSource;

	@BeforeEach
	void loadFixture() throws Exception {
		Connection c = DataSourceUtils.getConnection(dataSource);
		Td1Loader.resetAndLoad(c);
	}

	@Test
	@DisplayName("Reports section, placement, room and weekly-minute totals for one term")
	void reportsTermTotals() throws Exception {
		String term = create("/api/terms", "{\"name\":\"Report Term\",\"startDate\":\"2030-09-02\",\"endDate\":\"2030-12-20\"}");
		String hallA = create("/api/rooms", "{\"name\":\"Report Hall A\",\"building\":\"Report\",\"capacity\":60,\"roomType\":\"LECTURE_HALL\"}");
		String hallB = create("/api/rooms", "{\"name\":\"Report Hall B\",\"building\":\"Report\",\"capacity\":60,\"roomType\":\"LECTURE_HALL\"}");
		String s1 = subject("RPT 101");
		String s2 = subject("RPT 102");
		String s3 = subject("RPT 103");

		// 50 + 50 weekly minutes; the one-time review session is not counted.
		place(term, s1, hallA, """
				[{"pattern":"WEEKLY","day":"MONDAY","start":"09:00","end":"09:50"},
				 {"pattern":"WEEKLY","day":"WEDNESDAY","start":"09:00","end":"09:50"},
				 {"pattern":"ONE_TIME","date":"2030-10-01","start":"18:00","end":"20:00"}]""");
		// 75 weekly minutes in the second room.
		place(term, s2, hallB, "[{\"pattern\":\"WEEKLY\",\"day\":\"TUESDAY\",\"start\":\"10:00\",\"end\":\"11:15\"}]");
		// 30 weekly minutes back in the first room, so two distinct rooms are used.
		place(term, s3, hallA, "[{\"pattern\":\"WEEKLY\",\"day\":\"FRIDAY\",\"start\":\"13:00\",\"end\":\"13:30\"}]");

		send(get("/reports").param("period", term), SCHEDULER_ID, null)
				.andExpect(status().isOk())
				.andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
				.andExpect(jsonPath("$.rows.length()").value(4))
				.andExpect(jsonPath("$.rows[0].metric").value("section_count"))
				.andExpect(jsonPath("$.rows[0].value").value(3))
				.andExpect(jsonPath("$.rows[1].metric").value("placed_section_count"))
				.andExpect(jsonPath("$.rows[1].value").value(3))
				.andExpect(jsonPath("$.rows[2].metric").value("rooms_used"))
				.andExpect(jsonPath("$.rows[2].value").value(2))
				.andExpect(jsonPath("$.rows[3].metric").value("weekly_scheduled_room_minutes"))
				.andExpect(jsonPath("$.rows[3].value").value(205));
	}

	@Test
	@DisplayName("An empty term reports zero for every metric")
	void reportsZerosForEmptyTerm() throws Exception {
		String term = create("/api/terms", "{\"name\":\"Empty Report Term\",\"startDate\":\"2031-01-15\",\"endDate\":\"2031-05-15\"}");
		send(get("/reports").param("period", term), SCHEDULER_ID, null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.rows[*].value").value(org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is(0))));
	}

	@Test
	@DisplayName("Missing or blank period is 400, unknown term is 404")
	void rejectsBadPeriod() throws Exception {
		send(get("/reports"), SCHEDULER_ID, null).andExpect(status().isBadRequest());
		send(get("/reports").param("period", "  "), SCHEDULER_ID, null).andExpect(status().isBadRequest());
		send(get("/reports").param("period", "no-such-term"), SCHEDULER_ID, null).andExpect(status().isNotFound());
	}

	@Test
	@DisplayName("Only a Scheduler may read reports; no token is 401")
	void enforcesSchedulerRole() throws Exception {
		mvc.perform(get("/reports").param("period", Td1.TERM_FALL_2026)).andExpect(status().isUnauthorized());
		send(get("/reports").param("period", Td1.TERM_FALL_2026), INSTRUCTOR_ID, null).andExpect(status().isForbidden());
		send(get("/reports").param("period", Td1.TERM_FALL_2026), STUDENT_ID, null).andExpect(status().isForbidden());
		send(get("/reports").param("period", Td1.TERM_FALL_2026), SCHEDULER_ID, null).andExpect(status().isOk());
	}

	private String subject(String code) throws Exception {
		return create("/api/subjects", "{\"courseCode\":\"" + code + "\",\"title\":\"Report " + code
				+ "\",\"creditHours\":3,\"defaultRoomType\":\"LECTURE_HALL\",\"department\":\"CS\"}");
	}

	private void place(String term, String subject, String room, String meetings) throws Exception {
		send(post("/api/terms/" + term + "/sections"), SCHEDULER_ID, "{\"subjectId\":\"" + subject + "\",\"roomId\":\""
				+ room + "\",\"instructorIds\":[\"" + INSTRUCTOR_ID + "\"],\"meetings\":" + meetings + "}")
				.andExpect(status().isCreated());
	}

	private String create(String path, String body) throws Exception {
		String json = send(post(path), SCHEDULER_ID, body).andExpect(status().isCreated())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(json, "$.id");
	}

	private ResultActions send(MockHttpServletRequestBuilder request, String user, String body) throws Exception {
		request.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenFor(user));
		if (body != null) {
			request.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(request);
	}

	private String tokenFor(String userId) throws Exception {
		String body = mvc.perform(post("/dev/token").contentType(MediaType.APPLICATION_JSON)
				.content("{\"userId\":\"" + userId + "\"}"))
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.accessToken");
	}
}
