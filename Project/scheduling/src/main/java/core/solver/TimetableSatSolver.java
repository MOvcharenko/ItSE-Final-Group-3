package core.solver;

import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.sat4j.core.Vec;
import org.sat4j.core.VecInt;
import org.sat4j.pb.IPBSolver;
import org.sat4j.pb.ObjectiveFunction;
import org.sat4j.pb.PseudoOptDecorator;
import org.sat4j.pb.SolverFactory;
import org.sat4j.specs.ContradictionException;
import org.sat4j.specs.TimeoutException;

import core.MeetingTime;
import core.conflict.ConflictRules;
import core.conflict.EquipmentInfo;
import core.conflict.InstructorAvailabilityBlock;
import core.conflict.ScheduledBooking;
import core.conflict.ScheduledMeeting;
import core.solver.AutoScheduleInput.InstructorOption;
import core.solver.AutoScheduleInput.PlacementKey;
import core.solver.AutoScheduleInput.PreviousSolution;
import core.solver.AutoScheduleInput.RoomOption;
import core.solver.AutoScheduleInput.SectionRequest;
import core.solver.AutoScheduleInput.SolverOptions;
import core.solver.AutoScheduleResult.DistortionItem;
import core.solver.AutoScheduleResult.ProposedPlacement;
import core.solver.AutoScheduleResult.QualitySummary;
import core.solver.AutoScheduleResult.UnplacedSection;
import domain.EquipmentNeed;
import domain.MeetingSlot;
import domain.ResourceType;

/**
 * Scalable Weighted PB-MaxSAT timetable solver powered by Sat4j (Dev B).
 * Uses O(sections * slots) sweep-line occupancy variables and native cardinality bounds
 * so 27+ subject schedules solve fast without clause explosion. Automatically falls back
 * to max-placed partial scheduling when 100% placement is mathematically impossible,
 * returning both unplaced bottleneck culprits and high-distortion lecture rankings.
 */
public final class TimetableSatSolver {

	private static final DayOfWeek[] WEEKDAYS = {
			DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY
	};

	private static final int UNPLACED_PENALTY = 10_000;
	private static final int SPLIT_DAY_PENALTY = 40;
	private static final int OUT_OF_DEPT_INSTRUCTOR_PENALTY = 35;
	private static final int DEPT_SPLIT_PENALTY = 25;
	private static final int WORKLOAD_OVERLOAD_PENALTY = 18;
	private static final int WIDE_SPAN_PENALTY = 18;
	private static final int MARATHON_PENALTY = 15;
	private static final int ROOM_TYPE_FALLBACK_PENALTY = 15;
	private static final int MISSED_PREFER_PENALTY = 12;
	private static final int DEPT_SPAN_PENALTY = 10;
	private static final int EDGE_HOURS_PENALTY = 10;
	private static final int UNDERFILLED_ROOM_PENALTY = 8;
	private static final int MISSING_TYPICAL_EQUIP_PENALTY = 6;
	private static final int SECONDARY_PATTERN_PENALTY = 4;
	private static final int MODERATE_FILL_PENALTY = 3;
	private static final int SPLIT_SPAN_THRESHOLD_MINUTES = 360;

	public AutoScheduleResult solve(AutoScheduleInput input) {
		long startedAt = System.nanoTime();
		if (input == null || input.requests().isEmpty()) {
			long elapsedMs = elapsedMillis(startedAt);
			return new AutoScheduleResult(true, "OPTIMAL", List.of(),
					QualitySummary.empty(elapsedMs, 0, 0),
					List.of("All eligible subjects are already scheduled."),
					List.of(), List.of());
		}

		PreparedProblem prep = prepare(input);

		// When exploring alternatives via excludedSolutions ("Try Another Option"), keep strict full solve.
		if (!input.excludedSolutions().isEmpty()) {
			if (!prep.diagnostics.isEmpty()) {
				return new AutoScheduleResult(false, "UNSAT", List.of(),
						QualitySummary.empty(elapsedMillis(startedAt), 0, 0),
						prep.diagnostics, prep.preUnplaced, List.of());
			}
			AutoScheduleResult patternBlocked = solveFull(input, prep, true, startedAt);
			if (patternBlocked.solvable()) {
				return patternBlocked;
			}
			AutoScheduleResult tupleBlocked = solveFull(input, prep, false, startedAt);
			if (tupleBlocked.solvable()) {
				return tupleBlocked;
			}
			return new AutoScheduleResult(false, "NO_MORE_OPTIONS", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt),
							tupleBlocked.summary().satVariables(), tupleBlocked.summary().satClauses()),
					List.of("No other conflict-free schedule options exist under the current constraints."),
					List.of(), List.of());
		}

		// Try 100% full placement if every section is individually viable.
		if (prep.diagnostics.isEmpty()) {
			AutoScheduleResult full = solveFull(input, prep, false, startedAt);
			if (full.solvable()) {
				return full;
			}
		}

		// Automatic best-effort PARTIAL mode: place as many conflict-free sections as possible and pinpoint bottlenecks.
		return solvePartial(input, prep, startedAt);
	}

	// ---- Pre-validation & Domain Pruning ----

	private PreparedProblem prepare(AutoScheduleInput input) {
		List<SectionRequest> requests = input.requests();
		Map<String, InstructorOption> instructorById = new LinkedHashMap<>();
		for (InstructorOption inst : input.instructors()) {
			instructorById.put(inst.instructorId(), inst);
		}

		Map<String, List<ScheduledMeeting>> fixedByRoom = new HashMap<>();
		Map<String, List<ScheduledMeeting>> fixedByInstructor = new HashMap<>();
		for (ScheduledMeeting fm : input.fixedSections()) {
			if (fm.roomId() != null) {
				fixedByRoom.computeIfAbsent(fm.roomId(), k -> new ArrayList<>()).add(fm);
			}
			for (String instId : fm.instructorIds()) {
				fixedByInstructor.computeIfAbsent(instId, k -> new ArrayList<>()).add(fm);
			}
		}

		Map<String, List<MeetingTime>> roomBookings = new HashMap<>();
		Map<String, List<MeetingTime>> equipBookings = new HashMap<>();
		for (ScheduledBooking b : input.approvedBookings()) {
			if (!b.isApproved()) {
				continue;
			}
			MeetingTime window = MeetingTime.oneTime(b.startTime().toLocalDate(),
					b.startTime().toLocalTime(), b.endTime().toLocalTime());
			if (b.resourceType() == ResourceType.ROOM) {
				roomBookings.computeIfAbsent(b.resourceId(), k -> new ArrayList<>()).add(window);
			} else if (b.resourceType() == ResourceType.EQUIPMENT) {
				equipBookings.computeIfAbsent(b.resourceId(), k -> new ArrayList<>()).add(window);
			}
		}

		Map<String, List<InstructorAvailabilityBlock>> unavailableByInst = new HashMap<>();
		Map<String, List<InstructorAvailabilityBlock>> preferByInst = new HashMap<>();
		for (InstructorAvailabilityBlock block : input.availabilities()) {
			if (block.isUnavailable()) {
				unavailableByInst.computeIfAbsent(block.instructorId(), k -> new ArrayList<>()).add(block);
			} else if (block.isPrefer()) {
				preferByInst.computeIfAbsent(block.instructorId(), k -> new ArrayList<>()).add(block);
			}
		}

		List<SectionDomain> viableDomains = new ArrayList<>();
		List<UnplacedSection> preUnplaced = new ArrayList<>();
		List<String> diagnostics = new ArrayList<>();

		for (SectionRequest req : requests) {
			List<SlotPattern> patterns = SlotPattern.standardPatterns(req.creditHours(), req.patternStyle());
			boolean catalogHasRequiredType = req.requiredRoomType() != null && input.rooms().stream()
					.anyMatch(r -> r.roomType() == req.requiredRoomType());
			List<RoomOption> eligibleRooms = input.rooms().stream()
					.filter(r -> isRoomEligible(req, r, catalogHasRequiredType))
					.toList();

			List<InstructorOption> eligibleInstructors = new ArrayList<>();
			for (String candId : req.candidateInstructorIds()) {
				InstructorOption opt = instructorById.get(candId);
				if (opt != null) {
					eligibleInstructors.add(opt);
				}
			}

			String sectionIssue = null;
			if (eligibleRooms.isEmpty()) {
				sectionIssue = buildNoRoomDiagnostic(req);
			} else if (eligibleInstructors.isEmpty()) {
				sectionIssue = "No eligible instructor found for " + req.courseCode() + ".";
			}

			boolean[][] forbiddenPatternRoom = new boolean[patterns.size()][eligibleRooms.size()];
			for (int k = 0; k < patterns.size(); k++) {
				SlotPattern pat = patterns.get(k);
				for (int j = 0; j < eligibleRooms.size(); j++) {
					forbiddenPatternRoom[k][j] = clashesWithRoom(pat, eligibleRooms.get(j).roomId(), fixedByRoom, roomBookings);
				}
			}

			boolean[][] forbiddenPatternInst = new boolean[patterns.size()][eligibleInstructors.size()];
			boolean[][] preferredPatternInst = new boolean[patterns.size()][eligibleInstructors.size()];
			for (int k = 0; k < patterns.size(); k++) {
				SlotPattern pat = patterns.get(k);
				for (int m = 0; m < eligibleInstructors.size(); m++) {
					String instId = eligibleInstructors.get(m).instructorId();
					forbiddenPatternInst[k][m] = clashesWithInstructor(pat, instId, fixedByInstructor, unavailableByInst);
					preferredPatternInst[k][m] = matchesPrefer(pat, preferByInst.getOrDefault(instId, List.of()));
				}
			}

			if (sectionIssue == null) {
				boolean hasViable = false;
				for (int k = 0; k < patterns.size() && !hasViable; k++) {
					boolean okRoom = false;
					for (int j = 0; j < eligibleRooms.size(); j++) {
						if (!forbiddenPatternRoom[k][j]) {
							okRoom = true;
							break;
						}
					}
					boolean okInst = false;
					for (int m = 0; m < eligibleInstructors.size(); m++) {
						if (!forbiddenPatternInst[k][m]) {
							okInst = true;
							break;
						}
					}
					if (okRoom && okInst) {
						hasViable = true;
					}
				}
				if (!hasViable) {
					sectionIssue = "No valid time slot satisfies both room availability and instructor availability for "
							+ req.courseCode() + " sec " + req.sectionNumber() + ".";
				}
			}

			if (sectionIssue != null) {
				diagnostics.add(sectionIssue);
				preUnplaced.add(new UnplacedSection(req.subjectId(), req.courseCode(), req.subjectTitle(),
						req.sectionNumber(), sectionIssue));
			} else {
				viableDomains.add(new SectionDomain(req, patterns, eligibleRooms, eligibleInstructors,
						forbiddenPatternRoom, forbiddenPatternInst, preferredPatternInst, !catalogHasRequiredType));
			}
		}

		List<TimePoint> timePoints = collectTimePoints(viableDomains);
		return new PreparedProblem(requests.size(), viableDomains, preUnplaced, timePoints,
				equipBookings, fixedByInstructor, unavailableByInst, preferByInst, diagnostics);
	}

	private static List<TimePoint> collectTimePoints(List<SectionDomain> domains) {
		Set<TimePoint> set = new LinkedHashSet<>();
		for (SectionDomain d : domains) {
			for (SlotPattern pat : d.patterns) {
				for (MeetingSlot slot : pat.meetings()) {
					if (slot.day() != null) {
						set.add(new TimePoint(slot.day(), slot.start()));
					}
				}
			}
		}
		List<TimePoint> list = new ArrayList<>(set);
		list.sort(Comparator.comparing(TimePoint::day).thenComparing(TimePoint::time));
		return list;
	}

	private static boolean isRoomEligible(SectionRequest req, RoomOption room, boolean strictRoomType) {
		if (strictRoomType && req.requiredRoomType() != null && room.roomType() != req.requiredRoomType()) {
			return false;
		}
		if (req.enrolledStudents() > 0 && room.capacity() < req.enrolledStudents()) {
			return false;
		}
		if (!req.requiredFixedEquipment().isEmpty()) {
			Set<String> roomEquipLower = lowerSet(room.fixedEquipment());
			for (String needed : req.requiredFixedEquipment()) {
				if (!roomEquipLower.contains(needed.trim().toLowerCase(Locale.ROOT))) {
					return false;
				}
			}
		}
		return true;
	}

	private static Set<String> lowerSet(Set<String> items) {
		Set<String> out = new HashSet<>(items.size());
		for (String item : items) {
			out.add(item.trim().toLowerCase(Locale.ROOT));
		}
		return out;
	}

	private static String buildNoRoomDiagnostic(SectionRequest req) {
		StringBuilder sb = new StringBuilder("No available ");
		sb.append(req.requiredRoomType() != null ? req.requiredRoomType() : "matching").append(" room fits ")
				.append(req.courseCode());
		if (req.enrolledStudents() > 0) {
			sb.append(" (enrollment ").append(req.enrolledStudents()).append(")");
		}
		if (!req.requiredFixedEquipment().isEmpty()) {
			sb.append(" with required equipment ").append(req.requiredFixedEquipment());
		}
		return sb.append(".").toString();
	}

	private static boolean clashesWithRoom(SlotPattern pat, String roomId,
			Map<String, List<ScheduledMeeting>> fixedByRoom, Map<String, List<MeetingTime>> roomBookings) {
		for (ScheduledMeeting fm : fixedByRoom.getOrDefault(roomId, List.of())) {
			for (MeetingTime mt : fm.meetings()) {
				if (pat.overlaps(mt)) {
					return true;
				}
			}
		}
		for (MeetingTime bk : roomBookings.getOrDefault(roomId, List.of())) {
			if (pat.overlaps(bk)) {
				return true;
			}
		}
		return false;
	}

	private static boolean clashesWithInstructor(SlotPattern pat, String instId,
			Map<String, List<ScheduledMeeting>> fixedByInstructor,
			Map<String, List<InstructorAvailabilityBlock>> unavailableByInst) {
		for (ScheduledMeeting fm : fixedByInstructor.getOrDefault(instId, List.of())) {
			for (MeetingTime mt : fm.meetings()) {
				if (pat.overlaps(mt)) {
					return true;
				}
			}
		}
		for (InstructorAvailabilityBlock block : unavailableByInst.getOrDefault(instId, List.of())) {
			if (pat.overlaps(MeetingTime.weekly(block.dayOfWeek(), block.startTime(), block.endTime()))) {
				return true;
			}
		}
		return false;
	}

	private static boolean matchesPrefer(SlotPattern pat, List<InstructorAvailabilityBlock> preferBlocks) {
		if (preferBlocks.isEmpty()) {
			return false;
		}
		for (MeetingSlot slot : pat.meetings()) {
			boolean covered = false;
			for (InstructorAvailabilityBlock pref : preferBlocks) {
				if (pref.dayOfWeek() == slot.day()
						&& !slot.start().isBefore(pref.startTime())
						&& !slot.end().isAfter(pref.endTime())) {
					covered = true;
					break;
				}
			}
			if (!covered) {
				return false;
			}
		}
		return true;
	}

	// ---- Full Linear PB-MaxSAT Solve (Two-Phase: Fast Feasibility + Bounded Optimization) ----

	private AutoScheduleResult solveFull(AutoScheduleInput input, PreparedProblem prep,
			boolean patternOnlyBlocking, long startedAt) {
		long totalTimeout = Math.max(500L, input.options().timeoutMillis());

		// Phase 1 (when no excludedSolutions): fast pure feasibility without soft objective vars
		int[] feasibleModel = null;
		int hardVars = 0;
		int hardClauses = 0;
		if (input.excludedSolutions().isEmpty()) {
			ModelBuild hardBuild = buildModel(input, prep, false, patternOnlyBlocking, false, Math.min(1500L, totalTimeout / 2));
			if (hardBuild.contradiction) {
				return new AutoScheduleResult(false, "UNSAT", List.of(),
						QualitySummary.empty(elapsedMillis(startedAt), hardBuild.varsCount, hardBuild.clausesCount),
						List.of("No conflict-free schedule satisfies all hard constraints simultaneously."));
			}
			hardVars = hardBuild.varsCount;
			hardClauses = hardBuild.clausesCount;
			try {
				if (hardBuild.solver.isSatisfiable()) {
					feasibleModel = hardBuild.solver.model().clone();
				} else {
					return new AutoScheduleResult(false, "UNSAT", List.of(),
							QualitySummary.empty(elapsedMillis(startedAt), hardVars, hardClauses),
							List.of("No conflict-free schedule satisfies all hard constraints together."));
				}
			} catch (TimeoutException e) {
				return new AutoScheduleResult(false, "UNSAT", List.of(),
						QualitySummary.empty(elapsedMillis(startedAt), hardVars, hardClauses),
						List.of("Solver timed out checking full feasibility."));
			}
		}

		// Phase 2: Build optimization model with soft convenience & fallback penalties
		long optTimeout = Math.min(1500L, Math.max(500L, totalTimeout - elapsedMillis(startedAt)));
		ModelBuild optBuild = buildModel(input, prep, false, patternOnlyBlocking, true, optTimeout);
		if (optBuild.contradiction) {
			if (feasibleModel != null) {
				return buildOutcome(input, prep, hardVars, hardClauses, feasibleModel, false, false, startedAt);
			}
			return new AutoScheduleResult(false, "UNSAT", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt), optBuild.varsCount, optBuild.clausesCount),
					List.of("No conflict-free schedule satisfies all constraints together."));
		}

		int[] bestModel = null;
		boolean optimal = true;
		if (!optBuild.objWeights.isEmpty()) {
			VecInt objVars = new VecInt(optBuild.objWeights.size());
			Vec<BigInteger> objCoeffs = new Vec<>(optBuild.objWeights.size());
			for (Map.Entry<Integer, Integer> entry : optBuild.objWeights.entrySet()) {
				objVars.push(entry.getKey());
				objCoeffs.push(BigInteger.valueOf(entry.getValue()));
			}
			optBuild.solver.setObjectiveFunction(new ObjectiveFunction(objVars, objCoeffs));
			PseudoOptDecorator opt = new PseudoOptDecorator(optBuild.solver);
			try {
				while (opt.admitABetterSolution()) {
					bestModel = opt.model().clone();
					Number objVal = opt.calculateObjective();
					if (objVal != null && objVal.intValue() == 0) {
						break;
					}
					opt.discardCurrentSolution();
				}
			} catch (TimeoutException e) {
				optimal = false;
			} catch (ContradictionException e) {
				// Expected when discarding the final optimal solution yields UNSAT.
			}
		} else {
			try {
				if (optBuild.solver.isSatisfiable()) {
					bestModel = optBuild.solver.model().clone();
				}
			} catch (TimeoutException e) {
				optimal = false;
			}
		}

		if (bestModel == null && feasibleModel != null) {
			return buildOutcome(input, prep, optBuild.varsCount, optBuild.clausesCount,
					feasibleModel, false, false, startedAt);
		}
		if (bestModel == null) {
			String msg = optimal
					? "No conflict-free schedule satisfies all constraints together."
					: "Solver timed out before finding a feasible schedule.";
			return new AutoScheduleResult(false, "UNSAT", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt), optBuild.varsCount, optBuild.clausesCount),
					List.of(msg));
		}

		return buildOutcome(input, prep, optBuild.varsCount, optBuild.clausesCount, bestModel, optimal, false, startedAt);
	}

	// ---- Automatic Partial Best-Effort Solve ----

	private AutoScheduleResult solvePartial(AutoScheduleInput input, PreparedProblem prep, long startedAt) {
		if (prep.domains.isEmpty()) {
			return new AutoScheduleResult(false, "UNSAT", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt), 0, 0),
					prep.diagnostics, prep.preUnplaced, List.of());
		}

		long remaining = Math.min(2500L, Math.max(1000L, input.options().timeoutMillis() - elapsedMillis(startedAt)));
		ModelBuild build = buildModel(input, prep, true, false, true, remaining);
		if (build.contradiction) {
			return new AutoScheduleResult(false, "UNSAT", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt), build.varsCount, build.clausesCount),
					prep.diagnostics, prep.preUnplaced, List.of());
		}

		VecInt objVars = new VecInt(build.objWeights.size());
		Vec<BigInteger> objCoeffs = new Vec<>(build.objWeights.size());
		for (Map.Entry<Integer, Integer> entry : build.objWeights.entrySet()) {
			objVars.push(entry.getKey());
			objCoeffs.push(BigInteger.valueOf(entry.getValue()));
		}
		build.solver.setObjectiveFunction(new ObjectiveFunction(objVars, objCoeffs));
		PseudoOptDecorator opt = new PseudoOptDecorator(build.solver);

		int[] bestModel = null;
		boolean optimal = true;
		try {
			while (opt.admitABetterSolution()) {
				bestModel = opt.model().clone();
				Number objVal = opt.calculateObjective();
				if (objVal != null && objVal.intValue() == 0) {
					break;
				}
				opt.discardCurrentSolution();
			}
		} catch (TimeoutException e) {
			optimal = false;
		} catch (ContradictionException e) {
			// Optimal solution reached.
		}

		if (bestModel == null) {
			return new AutoScheduleResult(false, "UNSAT", List.of(),
					QualitySummary.empty(elapsedMillis(startedAt), build.varsCount, build.clausesCount),
					List.of("Could not find even a partial conflict-free placement."),
					prep.preUnplaced, List.of());
		}

		return buildOutcome(input, prep, build.varsCount, build.clausesCount, bestModel, optimal, true, startedAt);
	}

	// ---- Model Construction (O(sections * slots) Linear Encoding) ----

	private ModelBuild buildModel(AutoScheduleInput input, PreparedProblem prep, boolean allowUnplaced,
			boolean patternOnlyBlocking, boolean includeSoftWeights, long timeoutMs) {
		IPBSolver pbSolver = SolverFactory.newDefault();
		pbSolver.setTimeoutMs(Math.max(250L, timeoutMs));

		int n = prep.domains.size();
		int[][] pVar = new int[n][];
		int[][] rVar = new int[n][];
		int[][] iVar = new int[n][];
		int[] unplacedVar = allowUnplaced ? new int[n] : null;
		Map<Integer, Integer> objWeights = new LinkedHashMap<>();

		for (int s = 0; s < n; s++) {
			SectionDomain d = prep.domains.get(s);
			pVar[s] = allocateVars(pbSolver, d.patterns.size());
			rVar[s] = allocateVars(pbSolver, d.rooms.size());
			iVar[s] = allocateVars(pbSolver, d.instructors.size());
			if (allowUnplaced) {
				unplacedVar[s] = pbSolver.nextFreeVarId(true);
				objWeights.put(unplacedVar[s], UNPLACED_PENALTY);
			}
		}

		try {
			addExactlyOneAndForbidden(pbSolver, prep.domains, pVar, rVar, iVar, unplacedVar);
			int[][] secAtTime = buildSectionTimeOccupancy(pbSolver, prep, pVar);
			addLinearResourceBounds(pbSolver, prep, rVar, iVar, secAtTime);
			addLinearEquipmentConstraints(pbSolver, input, prep, pVar, secAtTime);
			addStudentGroupConstraints(pbSolver, input, prep, pVar);
			addBlockingClauses(pbSolver, input.excludedSolutions(), prep.domains, pVar, rVar, iVar, patternOnlyBlocking);
			if (includeSoftWeights) {
				addSoftObjectives(pbSolver, input, prep, pVar, rVar, iVar, objWeights);
			}
		} catch (ContradictionException e) {
			return new ModelBuild(pbSolver, pVar, rVar, iVar, unplacedVar, objWeights,
					pbSolver.nVars(), pbSolver.nConstraints(), true);
		}

		return new ModelBuild(pbSolver, pVar, rVar, iVar, unplacedVar, objWeights,
				pbSolver.nVars(), pbSolver.nConstraints(), false);
	}

	private static int[] allocateVars(IPBSolver solver, int count) {
		int[] vars = new int[count];
		for (int i = 0; i < count; i++) {
			vars[i] = solver.nextFreeVarId(true);
		}
		return vars;
	}

	private static void addExactlyOneAndForbidden(IPBSolver solver, List<SectionDomain> domains,
			int[][] pVar, int[][] rVar, int[][] iVar, int[] unplacedVar) throws ContradictionException {
		for (int s = 0; s < domains.size(); s++) {
			SectionDomain d = domains.get(s);
			if (unplacedVar == null) {
				solver.addExactly(new VecInt(pVar[s]), 1);
				solver.addExactly(new VecInt(rVar[s]), 1);
				solver.addExactly(new VecInt(iVar[s]), 1);
			} else {
				int u = unplacedVar[s];
				solver.addExactly(withExtra(pVar[s], u), 1);
				solver.addExactly(withExtra(rVar[s], u), 1);
				solver.addExactly(withExtra(iVar[s], u), 1);
			}
			for (int k = 0; k < d.patterns.size(); k++) {
				for (int j = 0; j < d.rooms.size(); j++) {
					if (d.forbiddenPatternRoom[k][j]) {
						solver.addClause(new VecInt(new int[] { -pVar[s][k], -rVar[s][j] }));
					}
				}
				for (int m = 0; m < d.instructors.size(); m++) {
					if (d.forbiddenPatternInst[k][m]) {
						solver.addClause(new VecInt(new int[] { -pVar[s][k], -iVar[s][m] }));
					}
				}
			}
		}
	}

	private static VecInt withExtra(int[] arr, int extra) {
		VecInt v = new VecInt(arr.length + 1);
		for (int x : arr) {
			v.push(x);
		}
		v.push(extra);
		return v;
	}

	/**
	 * Links section pattern choice -> time-point occupancy variable {@code secAtTime[s][t]} once per (section, timePoint).
	 */
	private static int[][] buildSectionTimeOccupancy(IPBSolver solver, PreparedProblem prep, int[][] pVar)
			throws ContradictionException {
		int n = prep.domains.size();
		int tCount = prep.timePoints.size();
		int[][] secAtTime = new int[n][tCount];

		for (int s = 0; s < n; s++) {
			SectionDomain d = prep.domains.get(s);
			for (int t = 0; t < tCount; t++) {
				TimePoint tp = prep.timePoints.get(t);
				List<Integer> covering = null;
				for (int k = 0; k < d.patterns.size(); k++) {
					if (d.patterns.get(k).covers(tp.day(), tp.time())) {
						if (covering == null) {
							covering = new ArrayList<>();
						}
						covering.add(pVar[s][k]);
					}
				}
				if (covering != null) {
					int occ = solver.nextFreeVarId(true);
					secAtTime[s][t] = occ;
					for (int pv : covering) {
						solver.addClause(new VecInt(new int[] { -pv, occ }));
					}
				}
			}
		}
		return secAtTime;
	}

	/**
	 * O(slots * resources) exclusivity bounds via native Sat4j AtMost(1):
	 * eliminates the quadratic N^2 * |P|^2 clause explosion cleanly.
	 */
	private static void addLinearResourceBounds(IPBSolver solver, PreparedProblem prep,
			int[][] rVar, int[][] iVar, int[][] secAtTime) throws ContradictionException {
		int n = prep.domains.size();
		int tCount = prep.timePoints.size();

		// Index sections by eligible roomId and eligible instructorId
		Map<String, List<SectionRoomRef>> byRoom = new LinkedHashMap<>();
		Map<String, List<SectionInstRef>> byInst = new LinkedHashMap<>();
		for (int s = 0; s < n; s++) {
			SectionDomain d = prep.domains.get(s);
			for (int j = 0; j < d.rooms.size(); j++) {
				byRoom.computeIfAbsent(d.rooms.get(j).roomId(), k -> new ArrayList<>())
						.add(new SectionRoomRef(s, j));
			}
			for (int m = 0; m < d.instructors.size(); m++) {
				byInst.computeIfAbsent(d.instructors.get(m).instructorId(), k -> new ArrayList<>())
						.add(new SectionInstRef(s, m));
			}
		}

		for (List<SectionRoomRef> roomRefs : byRoom.values()) {
			if (roomRefs.size() < 2) {
				continue;
			}
			for (int t = 0; t < tCount; t++) {
				VecInt occVars = null;
				for (SectionRoomRef ref : roomRefs) {
					int sat = secAtTime[ref.sectionIdx][t];
					if (sat == 0) {
						continue;
					}
					if (occVars == null) {
						occVars = new VecInt();
					}
					int occ = solver.nextFreeVarId(true);
					solver.addClause(new VecInt(new int[] { -sat, -rVar[ref.sectionIdx][ref.roomIdx], occ }));
					occVars.push(occ);
				}
				if (occVars != null && occVars.size() > 1) {
					solver.addAtMost(occVars, 1);
				}
			}
		}

		for (List<SectionInstRef> instRefs : byInst.values()) {
			if (instRefs.size() < 2) {
				continue;
			}
			for (int t = 0; t < tCount; t++) {
				VecInt occVars = null;
				for (SectionInstRef ref : instRefs) {
					int sat = secAtTime[ref.sectionIdx][t];
					if (sat == 0) {
						continue;
					}
					if (occVars == null) {
						occVars = new VecInt();
					}
					int occ = solver.nextFreeVarId(true);
					solver.addClause(new VecInt(new int[] { -sat, -iVar[ref.sectionIdx][ref.instIdx], occ }));
					occVars.push(occ);
				}
				if (occVars != null && occVars.size() > 1) {
					solver.addAtMost(occVars, 1);
				}
			}
		}
	}

	private static void addLinearEquipmentConstraints(IPBSolver solver, AutoScheduleInput input,
			PreparedProblem prep, int[][] pVar, int[][] secAtTime) throws ContradictionException {
		Set<String> neededIds = new LinkedHashSet<>();
		for (SectionDomain d : prep.domains) {
			for (EquipmentNeed need : d.request.portableEquipment()) {
				if (need.units() > 0) {
					neededIds.add(need.equipmentId());
				}
			}
		}
		if (neededIds.isEmpty()) {
			return;
		}

		for (String eqId : neededIds) {
			EquipmentInfo info = input.equipmentCatalog().get(eqId);
			int totalUnits = info != null ? info.unitCount() : 0;
			List<MeetingTime> bookingsForEq = prep.equipBookings.getOrDefault(eqId, List.of());

			for (int t = 0; t < prep.timePoints.size(); t++) {
				TimePoint tp = prep.timePoints.get(t);
				MeetingTime pointInterval = MeetingTime.weekly(tp.day(), tp.time(), tp.time().plusMinutes(1));
				int fixedUsed = 0;
				for (ScheduledMeeting fm : input.fixedSections()) {
					int units = fm.equipmentNeeds().getOrDefault(eqId, 0);
					if (units <= 0 && info != null) {
						units = fm.equipmentNeeds().getOrDefault(info.name(), 0);
					}
					if (units > 0 && fm.meetings().stream().anyMatch(pointInterval::overlaps)) {
						fixedUsed += units;
					}
				}
				for (MeetingTime bk : bookingsForEq) {
					if (pointInterval.overlaps(bk)) {
						fixedUsed++;
					}
				}

				int available = totalUnits - fixedUsed;
				List<Integer> vars = new ArrayList<>();
				List<Integer> coeffs = new ArrayList<>();
				int maxPossible = 0;

				for (int s = 0; s < prep.domains.size(); s++) {
					int sat = secAtTime[s][t];
					if (sat == 0) {
						continue;
					}
					SectionDomain d = prep.domains.get(s);
					int reqUnits = requestedUnits(d.request, eqId, info);
					if (reqUnits <= 0) {
						continue;
					}
					vars.add(sat);
					coeffs.add(reqUnits);
					maxPossible += reqUnits;
				}

				if (vars.isEmpty()) {
					continue;
				}
				if (available <= 0) {
					for (int v : vars) {
						solver.addClause(new VecInt(new int[] { -v }));
					}
				} else if (maxPossible > available) {
					VecInt vecV = new VecInt(vars.size());
					VecInt vecC = new VecInt(coeffs.size());
					for (int idx = 0; idx < vars.size(); idx++) {
						vecV.push(vars.get(idx));
						vecC.push(coeffs.get(idx));
					}
					solver.addAtMost(vecV, vecC, available);
				}
			}
		}
	}

	private static int requestedUnits(SectionRequest req, String eqId, EquipmentInfo info) {
		for (EquipmentNeed need : req.portableEquipment()) {
			if (need.equipmentId().equals(eqId) || (info != null && need.equipmentId().equals(info.name()))) {
				return need.units();
			}
		}
		return 0;
	}

	private static void addStudentGroupConstraints(IPBSolver solver, AutoScheduleInput input,
			PreparedProblem prep, int[][] pVar) throws ContradictionException {
		ConflictRules.SharedStudentsLookup lookup = input.sharedStudentsLookup();
		if (lookup == null) {
			return;
		}
		int n = prep.domains.size();
		for (int s1 = 0; s1 < n; s1++) {
			SectionDomain d1 = prep.domains.get(s1);
			for (int s2 = s1 + 1; s2 < n; s2++) {
				SectionDomain d2 = prep.domains.get(s2);
				int shared = Math.max(
						lookup.getSharedStudents(d1.request.courseCode(), d2.request.courseCode()),
						lookup.getSharedStudents(d1.request.subjectId(), d2.request.subjectId()));
				if (shared >= ConflictRules.DEFAULT_STUDENT_GROUP_THRESHOLD) {
					for (int k1 = 0; k1 < d1.patterns.size(); k1++) {
						for (int k2 = 0; k2 < d2.patterns.size(); k2++) {
							if (d1.patterns.get(k1).overlaps(d2.patterns.get(k2))) {
								solver.addClause(new VecInt(new int[] { -pVar[s1][k1], -pVar[s2][k2] }));
							}
						}
					}
				}
			}
			for (ScheduledMeeting fm : input.fixedSections()) {
				int shared = Math.max(
						lookup.getSharedStudents(d1.request.courseCode(), fm.courseCode()),
						lookup.getSharedStudents(d1.request.subjectId(), fm.sectionId()));
				if (shared >= ConflictRules.DEFAULT_STUDENT_GROUP_THRESHOLD) {
					for (int k = 0; k < d1.patterns.size(); k++) {
						SlotPattern pat = d1.patterns.get(k);
						if (fm.meetings().stream().anyMatch(pat::overlaps)) {
							solver.addClause(new VecInt(new int[] { -pVar[s1][k] }));
						}
					}
				}
			}
		}
	}

	private static void addBlockingClauses(IPBSolver solver, List<PreviousSolution> excluded,
			List<SectionDomain> domains, int[][] pVar, int[][] rVar, int[][] iVar,
			boolean patternOnly) throws ContradictionException {
		for (PreviousSolution prev : excluded) {
			VecInt clause = new VecInt();
			for (PlacementKey pk : prev.placements()) {
				for (int s = 0; s < domains.size(); s++) {
					SectionDomain d = domains.get(s);
					if (!d.request.subjectId().equals(pk.subjectId())
							|| !d.request.sectionNumber().equals(pk.sectionNumber())) {
						continue;
					}
					int pIdx = indexOfPattern(d.patterns, pk.patternId());
					if (pIdx >= 0) {
						clause.push(-pVar[s][pIdx]);
					}
					if (!patternOnly) {
						int rIdx = indexOfRoom(d.rooms, pk.roomId());
						if (rIdx >= 0) {
							clause.push(-rVar[s][rIdx]);
						}
						int iIdx = indexOfInstructor(d.instructors, pk.instructorId());
						if (iIdx >= 0) {
							clause.push(-iVar[s][iIdx]);
						}
					}
				}
			}
			if (!clause.isEmpty()) {
				solver.addClause(clause);
			}
		}
	}

	private static void addSoftObjectives(IPBSolver solver, AutoScheduleInput input, PreparedProblem prep,
			int[][] pVar, int[][] rVar, int[][] iVar, Map<Integer, Integer> objWeights)
			throws ContradictionException {
		SolverOptions opts = input.options();
		List<SectionDomain> domains = prep.domains;

		// Soft structural preferences (always active so fallbacks never override real matches):
		// 1. Out-of-department instructor fallback
		for (int s = 0; s < domains.size(); s++) {
			SectionDomain d = domains.get(s);
			Set<String> preferred = d.request.preferredInstructorIds();
			if (!preferred.isEmpty()) {
				for (int m = 0; m < d.instructors.size(); m++) {
					if (!preferred.contains(d.instructors.get(m).instructorId())) {
						addWeight(objWeights, iVar[s][m], OUT_OF_DEPT_INSTRUCTOR_PENALTY);
					}
				}
			}
			// 2. Room type fallback or missing preferred (typical) equipment
			for (int j = 0; j < d.rooms.size(); j++) {
				RoomOption room = d.rooms.get(j);
				if (d.roomTypeFallback && d.request.requiredRoomType() != null
						&& room.roomType() != d.request.requiredRoomType()) {
					addWeight(objWeights, rVar[s][j], ROOM_TYPE_FALLBACK_PENALTY);
				}
				if (!d.request.preferredEquipment().isEmpty() && !roomHasAll(room.fixedEquipment(), d.request.preferredEquipment())) {
					addWeight(objWeights, rVar[s][j], MISSING_TYPICAL_EQUIP_PENALTY);
				}
			}
			// 3. Secondary pattern fallback (WF / MF) vs primary (MWF / TTh / MW)
			for (int k = 0; k < d.patterns.size(); k++) {
				if (d.patterns.get(k).secondaryPattern()) {
					addWeight(objWeights, pVar[s][k], SECONDARY_PATTERN_PENALTY);
				}
			}
		}

		// 4. Universal soft instructor workload balancing (prevents overloading one lecturer when others are open)
		addInstructorWorkloadBalancePenalties(solver, prep, iVar, objWeights);

		// User-configurable MaxSAT convenience preferences
		if (opts.preferPrimeHours()) {
			for (int s = 0; s < domains.size(); s++) {
				SectionDomain d = domains.get(s);
				for (int k = 0; k < d.patterns.size(); k++) {
					if (d.patterns.get(k).edgeHours()) {
						addWeight(objWeights, pVar[s][k], EDGE_HOURS_PENALTY);
					}
				}
			}
		}

		if (opts.respectPreferences()) {
			for (int s = 0; s < domains.size(); s++) {
				SectionDomain d = domains.get(s);
				boolean anyHasPrefer = d.instructors.stream()
						.anyMatch(inst -> !prep.preferByInst.getOrDefault(inst.instructorId(), List.of()).isEmpty());
				if (!anyHasPrefer) {
					continue;
				}
				int nonPrefVar = solver.nextFreeVarId(true);
				addWeight(objWeights, nonPrefVar, MISSED_PREFER_PENALTY);
				for (int k = 0; k < d.patterns.size(); k++) {
					for (int m = 0; m < d.instructors.size(); m++) {
						if (!d.preferredPatternInst[k][m]) {
							solver.addClause(new VecInt(new int[] { -pVar[s][k], -iVar[s][m], nonPrefVar }));
						}
					}
				}
			}
		}

		if (opts.optimizeRoomFit()) {
			for (int s = 0; s < domains.size(); s++) {
				SectionDomain d = domains.get(s);
				int enrolled = d.request.enrolledStudents();
				if (enrolled <= 0) {
					continue;
				}
				for (int j = 0; j < d.rooms.size(); j++) {
					double fill = (double) enrolled / Math.max(1, d.rooms.get(j).capacity());
					if (fill < 0.40) {
						addWeight(objWeights, rVar[s][j], UNDERFILLED_ROOM_PENALTY);
					} else if (fill < 0.60) {
						addWeight(objWeights, rVar[s][j], MODERATE_FILL_PENALTY);
					}
				}
			}
		}

		if (opts.avoidSplitDays()) {
			int[][][] secBand = buildSectionBandOccupancy(solver, domains, pVar);
			addInstructorSplitDayPenalties(solver, prep, secBand, iVar, objWeights);
			addDepartmentSplitDayPenalties(solver, domains, secBand, objWeights);
		}
	}

	private static int[][][] buildSectionBandOccupancy(IPBSolver solver, List<SectionDomain> domains, int[][] pVar)
			throws ContradictionException {
		int[][][] secBand = new int[domains.size()][WEEKDAYS.length][SlotPattern.BAND_COUNT];
		for (int s = 0; s < domains.size(); s++) {
			SectionDomain d = domains.get(s);
			for (int k = 0; k < d.patterns.size(); k++) {
				for (SlotPattern.DayBand db : d.patterns.get(k).occupiedBands()) {
					int dIdx = db.day().getValue() - 1;
					if (dIdx < 0 || dIdx >= WEEKDAYS.length) {
						continue;
					}
					int var = secBand[s][dIdx][db.band()];
					if (var == 0) {
						var = solver.nextFreeVarId(true);
						secBand[s][dIdx][db.band()] = var;
					}
					solver.addClause(new VecInt(new int[] { -pVar[s][k], var }));
				}
			}
		}
		return secBand;
	}

	private static boolean roomHasAll(Set<String> roomFixed, Set<String> wanted) {
		Set<String> lower = lowerSet(roomFixed);
		for (String w : wanted) {
			if (!lower.contains(w.trim().toLowerCase(Locale.ROOT))) {
				return false;
			}
		}
		return true;
	}

	private static void addInstructorSplitDayPenalties(IPBSolver solver, PreparedProblem prep,
			int[][][] secBand, int[][] iVar, Map<Integer, Integer> objWeights) throws ContradictionException {
		Set<String> allInstIds = new LinkedHashSet<>();
		for (SectionDomain d : prep.domains) {
			for (InstructorOption opt : d.instructors) {
				allInstIds.add(opt.instructorId());
			}
		}
		for (String instId : allInstIds) {
			int[][] busyByDay = new int[WEEKDAYS.length][];
			for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
				busyByDay[dIdx] = allocateVars(solver, SlotPattern.BAND_COUNT);
			}
			for (ScheduledMeeting fm : prep.fixedByInstructor.getOrDefault(instId, List.of())) {
				for (SlotPattern.DayBand db : SlotPattern.occupiedBandsFor(fm.meetings())) {
					int dIdx = db.day().getValue() - 1;
					if (dIdx >= 0 && dIdx < WEEKDAYS.length) {
						solver.addClause(new VecInt(new int[] { busyByDay[dIdx][db.band()] }));
					}
				}
			}
			for (int s = 0; s < prep.domains.size(); s++) {
				SectionDomain d = prep.domains.get(s);
				int m = indexOfInstructor(d.instructors, instId);
				if (m < 0) {
					continue;
				}
				for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
					for (int b = 0; b < SlotPattern.BAND_COUNT; b++) {
						int sb = secBand[s][dIdx][b];
						if (sb != 0) {
							solver.addClause(new VecInt(new int[] { -sb, -iVar[s][m], busyByDay[dIdx][b] }));
						}
					}
				}
			}
			for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
				addBandSpanPenalties(solver, busyByDay[dIdx], SPLIT_DAY_PENALTY, WIDE_SPAN_PENALTY, MARATHON_PENALTY, objWeights);
			}
		}
	}

	private static void addDepartmentSplitDayPenalties(IPBSolver solver, List<SectionDomain> domains,
			int[][][] secBand, Map<Integer, Integer> objWeights) throws ContradictionException {
		Map<String, List<Integer>> byDept = new LinkedHashMap<>();
		for (int s = 0; s < domains.size(); s++) {
			String dept = domains.get(s).request.department();
			if (dept != null && !dept.isBlank()) {
				byDept.computeIfAbsent(dept.trim().toUpperCase(Locale.ROOT), k -> new ArrayList<>()).add(s);
			}
		}
		for (Map.Entry<String, List<Integer>> entry : byDept.entrySet()) {
			if (entry.getValue().size() < 2) {
				continue;
			}
			int[][] busyByDay = new int[WEEKDAYS.length][];
			for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
				busyByDay[dIdx] = allocateVars(solver, SlotPattern.BAND_COUNT);
			}
			for (int s : entry.getValue()) {
				for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
					for (int b = 0; b < SlotPattern.BAND_COUNT; b++) {
						int sb = secBand[s][dIdx][b];
						if (sb != 0) {
							solver.addClause(new VecInt(new int[] { -sb, busyByDay[dIdx][b] }));
						}
					}
				}
			}
			for (int dIdx = 0; dIdx < WEEKDAYS.length; dIdx++) {
				addBandSpanPenalties(solver, busyByDay[dIdx], DEPT_SPLIT_PENALTY, DEPT_SPAN_PENALTY, 0, objWeights);
			}
		}
	}

	private static void addBandSpanPenalties(IPBSolver solver, int[] bands, int farSplitWeight,
			int mediumSpanWeight, int marathonWeight, Map<Integer, Integer> objWeights) throws ContradictionException {
		for (int b1 = 0; b1 < SlotPattern.BAND_COUNT; b1++) {
			for (int b2 = b1 + 1; b2 < SlotPattern.BAND_COUNT; b2++) {
				int diff = b2 - b1;
				int weight = diff >= 4 ? farSplitWeight : (diff == 3 ? mediumSpanWeight : 0);
				if (weight > 0) {
					int penVar = solver.nextFreeVarId(true);
					solver.addClause(new VecInt(new int[] { -bands[b1], -bands[b2], penVar }));
					addWeight(objWeights, penVar, weight);
				}
			}
		}
		if (marathonWeight > 0) {
			for (int b = 0; b <= SlotPattern.BAND_COUNT - 4; b++) {
				int fatVar = solver.nextFreeVarId(true);
				solver.addClause(new VecInt(new int[] { -bands[b], -bands[b + 1], -bands[b + 2], -bands[b + 3], fatVar }));
				addWeight(objWeights, fatVar, marathonWeight);
			}
		}
	}

	/**
	 * Universal soft workload balancing: computes each instructor's fair-share section load
	 * across their eligible pools (including already-fixed sections) and softly penalizes
	 * assigning extra sections beyond that target using compact unary excess variables.
	 */
	private static void addInstructorWorkloadBalancePenalties(IPBSolver solver, PreparedProblem prep,
			int[][] iVar, Map<Integer, Integer> objWeights) throws ContradictionException {
		Map<String, List<Integer>> instSectionVars = new LinkedHashMap<>();
		Map<String, Double> expectedNew = new HashMap<>();
		Map<String, Set<String>> peers = new HashMap<>();

		for (int s = 0; s < prep.domains.size(); s++) {
			SectionDomain d = prep.domains.get(s);
			Set<String> pref = d.request.preferredInstructorIds();
			List<InstructorOption> effectivePool = new ArrayList<>();
			for (int m = 0; m < d.instructors.size(); m++) {
				InstructorOption opt = d.instructors.get(m);
				instSectionVars.computeIfAbsent(opt.instructorId(), k -> new ArrayList<>()).add(iVar[s][m]);
				if (pref.isEmpty() || pref.contains(opt.instructorId())) {
					effectivePool.add(opt);
				}
			}
			if (effectivePool.isEmpty()) {
				effectivePool.addAll(d.instructors);
			}
			double share = 1.0 / effectivePool.size();
			for (InstructorOption opt : effectivePool) {
				expectedNew.merge(opt.instructorId(), share, Double::sum);
				Set<String> peerSet = peers.computeIfAbsent(opt.instructorId(), k -> new HashSet<>());
				for (InstructorOption p : effectivePool) {
					peerSet.add(p.instructorId());
				}
			}
		}

		for (Map.Entry<String, List<Integer>> entry : instSectionVars.entrySet()) {
			String instId = entry.getKey();
			List<Integer> assignedVars = entry.getValue();
			int maxNew = assignedVars.size();
			int fixedCount = prep.fixedByInstructor.getOrDefault(instId, List.of()).size();
			if (maxNew == 0 || (maxNew == 1 && fixedCount == 0)) {
				continue;
			}
			Set<String> peerSet = peers.getOrDefault(instId, Set.of());
			double avgPeerFixed = 0.0;
			if (!peerSet.isEmpty()) {
				int sumFixed = 0;
				for (String pid : peerSet) {
					sumFixed += prep.fixedByInstructor.getOrDefault(pid, List.of()).size();
				}
				avgPeerFixed = (double) sumFixed / peerSet.size();
			}

			int targetTotal = Math.max(1, (int) Math.ceil(expectedNew.getOrDefault(instId, 0.0) + avgPeerFixed - 1e-9));
			int targetNew = Math.max(0, targetTotal - fixedCount);
			if (targetNew >= maxNew) {
				continue;
			}

			int maxExcess = maxNew - targetNew;
			int[] over = allocateVars(solver, maxExcess);
			VecInt lits = new VecInt(assignedVars.size() + maxExcess);
			for (int v : assignedVars) {
				lits.push(v);
			}
			for (int e = 0; e < maxExcess; e++) {
				addWeight(objWeights, over[e], WORKLOAD_OVERLOAD_PENALTY);
				lits.push(-over[e]);
				if (e > 0) {
					solver.addClause(new VecInt(new int[] { -over[e], over[e - 1] }));
				}
			}
			solver.addAtMost(lits, targetNew + maxExcess);
		}
	}

	private static void addWeight(Map<Integer, Integer> objWeights, int var, int weight) {
		objWeights.merge(var, weight, Integer::sum);
	}

	// ---- Result Extraction & Distortion / Culprit Reports ----

	private static AutoScheduleResult buildOutcome(AutoScheduleInput input, PreparedProblem prep,
			int varsCount, int clausesCount, int[] model, boolean optimal, boolean partialMode, long startedAt) {
		Set<Integer> trueVars = new HashSet<>(model.length);
		for (int lit : model) {
			if (lit > 0) {
				trueVars.add(lit);
			}
		}

		// Variable IDs are allocated sequentially in the exact deterministic order of buildModel(...)
		int nextId = 1;
		int n = prep.domains.size();
		int[][] pVar = new int[n][];
		int[][] rVar = new int[n][];
		int[][] iVar = new int[n][];
		int[] uVar = partialMode ? new int[n] : null;
		for (int s = 0; s < n; s++) {
			SectionDomain d = prep.domains.get(s);
			pVar[s] = range(nextId, d.patterns.size());
			nextId += d.patterns.size();
			rVar[s] = range(nextId, d.rooms.size());
			nextId += d.rooms.size();
			iVar[s] = range(nextId, d.instructors.size());
			nextId += d.instructors.size();
			if (partialMode) {
				uVar[s] = nextId++;
			}
		}

		List<ProposedPlacement> placements = new ArrayList<>();
		List<UnplacedSection> unplaced = new ArrayList<>(prep.preUnplaced);
		Map<String, Map<DayOfWeek, List<MeetingTime>>> instDailyMeetings = new HashMap<>();
		for (ScheduledMeeting fm : input.fixedSections()) {
			for (String instId : fm.instructorIds()) {
				for (MeetingTime mt : fm.meetings()) {
					if (mt.dayOfWeek() != null) {
						instDailyMeetings.computeIfAbsent(instId, k -> new HashMap<>())
								.computeIfAbsent(mt.dayOfWeek(), k -> new ArrayList<>()).add(mt);
					}
				}
			}
		}

		int preferredMatched = 0;
		int edgeHourSections = 0;
		List<PlacedContext> placedContexts = new ArrayList<>();

		for (int s = 0; s < n; s++) {
			SectionDomain d = prep.domains.get(s);
			if (partialMode && trueVars.contains(uVar[s])) {
				unplaced.add(diagnoseUnplaced(d, prep));
				continue;
			}
			int k = firstTrueIndex(pVar[s], trueVars);
			int j = firstTrueIndex(rVar[s], trueVars);
			int m = firstTrueIndex(iVar[s], trueVars);

			SlotPattern pat = d.patterns.get(k);
			RoomOption room = d.rooms.get(j);
			InstructorOption inst = d.instructors.get(m);

			boolean matchedPref = d.preferredPatternInst[k][m];
			if (matchedPref) {
				preferredMatched++;
			}
			if (pat.edgeHours()) {
				edgeHourSections++;
			}

			for (MeetingSlot slot : pat.meetings()) {
				if (slot.day() != null) {
					instDailyMeetings.computeIfAbsent(inst.instructorId(), x -> new HashMap<>())
							.computeIfAbsent(slot.day(), x -> new ArrayList<>())
							.add(MeetingTime.fromSlot(slot));
				}
			}

			int fillPercent = d.request.enrolledStudents() > 0 && room.capacity() > 0
					? (int) Math.round((d.request.enrolledStudents() * 100.0) / room.capacity())
					: 0;

			ProposedPlacement placement = new ProposedPlacement(
					d.request.subjectId(),
					d.request.courseCode(),
					d.request.subjectTitle(),
					d.request.sectionNumber(),
					room.roomId(),
					room.name(),
					room.capacity(),
					inst.instructorId(),
					inst.name(),
					pat.id(),
					pat.label(),
					pat.meetings(),
					d.request.portableEquipment(),
					matchedPref,
					fillPercent
			);
			placements.add(placement);
			placedContexts.add(new PlacedContext(d, pat, room, inst, matchedPref, fillPercent));
		}

		int splitDayCount = 0;
		int maxSpanMinutes = 0;
		Map<String, Set<DayOfWeek>> splitDaysByInst = new HashMap<>();
		for (Map.Entry<String, Map<DayOfWeek, List<MeetingTime>>> instEntry : instDailyMeetings.entrySet()) {
			for (Map.Entry<DayOfWeek, List<MeetingTime>> dayEntry : instEntry.getValue().entrySet()) {
				List<MeetingTime> dayList = dayEntry.getValue();
				LocalTime minStart = dayList.stream().map(MeetingTime::start).min(LocalTime::compareTo).orElseThrow();
				LocalTime maxEnd = dayList.stream().map(MeetingTime::end).max(LocalTime::compareTo).orElseThrow();
				int spanMinutes = (int) Duration.between(minStart, maxEnd).toMinutes();
				maxSpanMinutes = Math.max(maxSpanMinutes, spanMinutes);
				if (dayList.size() >= 2 && spanMinutes > SPLIT_SPAN_THRESHOLD_MINUTES) {
					splitDayCount++;
					splitDaysByInst.computeIfAbsent(instEntry.getKey(), x -> new HashSet<>()).add(dayEntry.getKey());
				}
			}
		}

		List<DistortionItem> distortions = computeDistortions(placedContexts, prep, splitDaysByInst);
		int computedPenalty = distortions.stream().mapToInt(DistortionItem::distortionScore).sum();
		int basePenalty = splitDayCount * 20 + edgeHourSections * 8
				+ Math.max(0, placements.size() - preferredMatched) * 2
				+ unplaced.size() * 15;
		int convenienceScore = placements.isEmpty()
				? 0
				: Math.max(0, Math.min(100, 100 - Math.min(85, basePenalty + computedPenalty / 4)));

		long elapsedMs = elapsedMillis(startedAt);
		QualitySummary summary = new QualitySummary(
				placements.size(),
				preferredMatched,
				edgeHourSections,
				splitDayCount,
				(int) Math.round(maxSpanMinutes / 60.0),
				convenienceScore,
				computedPenalty,
				elapsedMs,
				varsCount,
				clausesCount
		);

		if (partialMode && placements.isEmpty()) {
			return new AutoScheduleResult(false, "UNSAT", List.of(), summary,
					prep.diagnostics.isEmpty() ? List.of("No conflict-free placement could be found.") : prep.diagnostics,
					unplaced, List.of());
		}

		if (!unplaced.isEmpty()) {
			String diag = "Placed " + placements.size() + " of " + prep.totalRequested
					+ " sections with 0 conflicts. " + unplaced.size()
					+ (unplaced.size() == 1 ? " section could not fit." : " sections could not fit without conflicts.");
			return new AutoScheduleResult(true, "PARTIAL", placements, summary, List.of(diag), unplaced, distortions);
		}

		String status = optimal ? "OPTIMAL" : "FEASIBLE";
		return new AutoScheduleResult(true, status, placements, summary, List.of(), List.of(), distortions);
	}

	private static UnplacedSection diagnoseUnplaced(SectionDomain d, PreparedProblem prep) {
		SectionRequest req = d.request;
		String reason;
		if (d.rooms.size() <= 1 && d.instructors.size() > 1) {
			RoomOption onlyRoom = d.rooms.get(0);
			reason = "Only " + onlyRoom.name() + " fits " + req.courseCode()
					+ " (" + (req.requiredRoomType() != null ? req.requiredRoomType() : "room")
					+ (req.enrolledStudents() > 0 ? ", cap " + onlyRoom.capacity() + " vs " + req.enrolledStudents() + " enrolled" : "")
					+ "), and all its compatible slots were filled by other sections.";
		} else if (d.instructors.size() == 1) {
			InstructorOption inst = d.instructors.get(0);
			int unavailCount = prep.unavailableByInst.getOrDefault(inst.instructorId(), List.of()).size();
			reason = "Instructor " + inst.name() + " is already booked across all viable slots"
					+ (unavailCount > 0 ? " outside their UNAVAILABLE blocks." : ".");
		} else if (!req.portableEquipment().isEmpty()) {
			reason = "All matching rooms, instructors, or portable equipment units were exhausted across open slots.";
		} else {
			reason = "All matching " + (req.requiredRoomType() != null ? req.requiredRoomType() : "room")
					+ " and instructor slots were saturated by other sections.";
		}
		return new UnplacedSection(req.subjectId(), req.courseCode(), req.subjectTitle(), req.sectionNumber(), reason);
	}

	private static List<DistortionItem> computeDistortions(List<PlacedContext> contexts, PreparedProblem prep,
			Map<String, Set<DayOfWeek>> splitDaysByInst) {
		List<DistortionItem> items = new ArrayList<>();
		for (PlacedContext ctx : contexts) {
			int score = 0;
			List<String> reasons = new ArrayList<>();
			SectionRequest req = ctx.domain.request;

			Set<DayOfWeek> instSplits = splitDaysByInst.getOrDefault(ctx.inst.instructorId(), Set.of());
			Set<DayOfWeek> overlappingSplitDays = new LinkedHashSet<>();
			for (MeetingSlot m : ctx.pattern.meetings()) {
				if (m.day() != null && instSplits.contains(m.day())) {
					overlappingSplitDays.add(m.day());
				}
			}
			if (!overlappingSplitDays.isEmpty()) {
				score += SPLIT_DAY_PENALTY;
				reasons.add("Contributes to >6h split day for " + ctx.inst.name() + " on " + overlappingSplitDays);
			}
			if (!req.preferredInstructorIds().isEmpty() && !req.preferredInstructorIds().contains(ctx.inst.instructorId())) {
				score += OUT_OF_DEPT_INSTRUCTOR_PENALTY;
				reasons.add("Assigned " + ctx.inst.name() + " outside " + req.department()
						+ " (department instructors saturated)");
			}
			boolean hasPrefer = !prep.preferByInst.getOrDefault(ctx.inst.instructorId(), List.of()).isEmpty();
			if (hasPrefer && !ctx.matchedPref) {
				score += MISSED_PREFER_PENALTY;
				reasons.add("Scheduled outside " + ctx.inst.name() + "'s preferred availability");
			}
			if (ctx.pattern.edgeHours()) {
				score += EDGE_HOURS_PENALTY;
				reasons.add("Pushed into early/evening edge hours (" + ctx.pattern.label() + ")");
			}
			if (req.enrolledStudents() > 0 && ctx.fillPercent < 40) {
				score += UNDERFILLED_ROOM_PENALTY;
				reasons.add("Low room fill (" + ctx.fillPercent + "%) in " + ctx.room.name());
			}
			if (!req.preferredEquipment().isEmpty() && !roomHasAll(ctx.room.fixedEquipment(), req.preferredEquipment())) {
				score += MISSING_TYPICAL_EQUIP_PENALTY;
				reasons.add("Room " + ctx.room.name() + " lacks typical equipment " + req.preferredEquipment());
			}
			if (score > 0) {
				items.add(new DistortionItem(req.subjectId(), req.courseCode(), req.sectionNumber(), score, reasons));
			}
		}
		items.sort(Comparator.comparingInt(DistortionItem::distortionScore).reversed()
				.thenComparing(DistortionItem::courseCode));
		return items.size() > 8 ? List.copyOf(items.subList(0, 8)) : List.copyOf(items);
	}

	private static int[] range(int start, int count) {
		int[] arr = new int[count];
		for (int i = 0; i < count; i++) {
			arr[i] = start + i;
		}
		return arr;
	}

	private static int firstTrueIndex(int[] vars, Set<Integer> trueVars) {
		for (int i = 0; i < vars.length; i++) {
			if (trueVars.contains(vars[i])) {
				return i;
			}
		}
		throw new IllegalStateException("SAT model violated Exactly-One constraint.");
	}

	private static int indexOfPattern(List<SlotPattern> patterns, String patternId) {
		if (patternId == null) {
			return -1;
		}
		for (int i = 0; i < patterns.size(); i++) {
			if (patterns.get(i).id().equals(patternId)) {
				return i;
			}
		}
		return -1;
	}

	private static int indexOfRoom(List<RoomOption> rooms, String roomId) {
		if (roomId == null) {
			return -1;
		}
		for (int i = 0; i < rooms.size(); i++) {
			if (rooms.get(i).roomId().equals(roomId)) {
				return i;
			}
		}
		return -1;
	}

	private static int indexOfInstructor(List<InstructorOption> instructors, String instId) {
		if (instId == null) {
			return -1;
		}
		for (int i = 0; i < instructors.size(); i++) {
			if (instructors.get(i).instructorId().equals(instId)) {
				return i;
			}
		}
		return -1;
	}

	private static long elapsedMillis(long startedAtNanos) {
		return (System.nanoTime() - startedAtNanos) / 1_000_000L;
	}

	private record TimePoint(DayOfWeek day, LocalTime time) {
	}

	private record SectionRoomRef(int sectionIdx, int roomIdx) {
	}

	private record SectionInstRef(int sectionIdx, int instIdx) {
	}

	private record PlacedContext(
			SectionDomain domain,
			SlotPattern pattern,
			RoomOption room,
			InstructorOption inst,
			boolean matchedPref,
			int fillPercent
	) {
	}

	private record SectionDomain(
			SectionRequest request,
			List<SlotPattern> patterns,
			List<RoomOption> rooms,
			List<InstructorOption> instructors,
			boolean[][] forbiddenPatternRoom,
			boolean[][] forbiddenPatternInst,
			boolean[][] preferredPatternInst,
			boolean roomTypeFallback
	) {
	}

	private record PreparedProblem(
			int totalRequested,
			List<SectionDomain> domains,
			List<UnplacedSection> preUnplaced,
			List<TimePoint> timePoints,
			Map<String, List<MeetingTime>> equipBookings,
			Map<String, List<ScheduledMeeting>> fixedByInstructor,
			Map<String, List<InstructorAvailabilityBlock>> unavailableByInst,
			Map<String, List<InstructorAvailabilityBlock>> preferByInst,
			List<String> diagnostics
	) {
	}

	private record ModelBuild(
			IPBSolver solver,
			int[][] pVar,
			int[][] rVar,
			int[][] iVar,
			int[] unplacedVar,
			Map<Integer, Integer> objWeights,
			int varsCount,
			int clausesCount,
			boolean contradiction
	) {
	}
}
