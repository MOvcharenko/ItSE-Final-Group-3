package core.solver;

import java.util.List;

import domain.EquipmentNeed;
import domain.MeetingSlot;

/**
 * Output from {@link TimetableSatSolver} (framework-free).
 * Status is one of OPTIMAL, FEASIBLE, PARTIAL, UNSAT, NO_MORE_OPTIONS.
 */
public record AutoScheduleResult(
		boolean solvable,
		String status,
		List<ProposedPlacement> placements,
		QualitySummary summary,
		List<String> diagnostics,
		List<UnplacedSection> unplaced,
		List<DistortionItem> distortions
) {

	public AutoScheduleResult(
			boolean solvable,
			String status,
			List<ProposedPlacement> placements,
			QualitySummary summary,
			List<String> diagnostics
	) {
		this(solvable, status, placements, summary, diagnostics, List.of(), List.of());
	}

	public AutoScheduleResult {
		placements = placements == null ? List.of() : List.copyOf(placements);
		diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
		unplaced = unplaced == null ? List.of() : List.copyOf(unplaced);
		distortions = distortions == null ? List.of() : List.copyOf(distortions);
	}

	public record ProposedPlacement(
			String subjectId,
			String courseCode,
			String subjectTitle,
			String sectionNumber,
			String roomId,
			String roomName,
			int roomCapacity,
			String instructorId,
			String instructorName,
			String patternId,
			String patternLabel,
			List<MeetingSlot> meetings,
			List<EquipmentNeed> equipment,
			boolean matchedPreference,
			int roomFillPercent
	) {
		public ProposedPlacement {
			meetings = meetings == null ? List.of() : List.copyOf(meetings);
			equipment = equipment == null ? List.of() : List.copyOf(equipment);
		}
	}

	public record UnplacedSection(
			String subjectId,
			String courseCode,
			String subjectTitle,
			String sectionNumber,
			String reason
	) {
	}

	public record DistortionItem(
			String subjectId,
			String courseCode,
			String sectionNumber,
			int distortionScore,
			List<String> reasons
	) {
		public DistortionItem {
			reasons = reasons == null ? List.of() : List.copyOf(reasons);
		}
	}

	public record QualitySummary(
			int totalPlaced,
			int preferredSlotsMatched,
			int edgeHourSections,
			int splitDayCount,
			int maxInstructorDailySpanHours,
			int convenienceScore,
			int solverPenalty,
			long solveTimeMs,
			int satVariables,
			int satClauses
	) {
		public static QualitySummary empty(long solveTimeMs, int vars, int clauses) {
			return new QualitySummary(0, 0, 0, 0, 0, 100, 0, solveTimeMs, vars, clauses);
		}
	}
}
