package service;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import domain.MeetingPattern;
import persistence.SectionEntity;
import persistence.SectionRepository;
import persistence.TermRepository;
import service.view.ReportView;
import service.view.ReportView.Row;

/** Read-only term totals for the Core reporting integration. */
@Service
public class ReportsService {

	private final TermRepository terms;
	private final SectionRepository sections;
	private final Caller caller;

	ReportsService(TermRepository terms, SectionRepository sections, Caller caller) {
		this.terms = terms;
		this.sections = sections;
		this.caller = caller;
	}

	@Transactional(readOnly = true)
	public ReportView forTerm(String termId) {
		caller.requireScheduler();
		if (!terms.existsById(termId)) {
			throw NotFoundException.of("Term", termId);
		}
		List<SectionEntity> termSections = sections.findForTerm(termId);
		List<SectionEntity> placedSections = termSections.stream().filter(section -> section.getRoom() != null).toList();
		long roomsUsed = placedSections.stream().map(section -> section.getRoom().getId()).distinct().count();
		long weeklyRoomMinutes = placedSections.stream().flatMap(section -> section.getMeetings().stream())
				.filter(meeting -> meeting.pattern() == MeetingPattern.WEEKLY)
				.mapToLong(meeting -> Duration.between(meeting.start(), meeting.end()).toMinutes())
				.sum();

		return new ReportView(List.of(
				new Row("section_count", termSections.size()),
				new Row("placed_section_count", placedSections.size()),
				new Row("rooms_used", roomsUsed),
				new Row("weekly_scheduled_room_minutes", weeklyRoomMinutes)));
	}
}
