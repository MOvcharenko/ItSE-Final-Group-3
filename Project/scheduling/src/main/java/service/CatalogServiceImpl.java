package service;

import java.util.List;
import java.util.Set;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import core.importing.Keys;
import domain.ResourceStatus;
import domain.RoomType;
import persistence.EquipmentEntity;
import persistence.EquipmentRepository;
import persistence.RoomEntity;
import persistence.RoomRepository;
import persistence.SubjectEntity;
import persistence.SubjectRepository;
import service.view.EquipmentView;
import service.view.RoomView;
import service.view.SubjectView;

/**
 * Subjects, Rooms and Equipment catalogs (FR2.1, FR2.2, FR3.1, FR3.2, FR2.5).
 * ImportService also adds rows through this class, one call (= one transaction) per row, so a bad row rolls back
 * only itself. That is why every rule lives here and not in the controller. Room names and course codes must differ by
 * more than case and spacing, because a schedule import finds them with {@link Keys}: "Hale204" must not be a second room.
 */
@Service
@Transactional
public class CatalogServiceImpl implements CatalogService {

	private final SubjectRepository subjects;
	private final RoomRepository rooms;
	private final EquipmentRepository equipment;
	private final Caller caller;

	public CatalogServiceImpl(SubjectRepository subjects, RoomRepository rooms, EquipmentRepository equipment,
			Caller caller) {
		this.subjects = subjects;
		this.rooms = rooms;
		this.equipment = equipment;
		this.caller = caller;
	}

	// ---------------- subjects (Scheduler only) ----------------

	@Override
	@Transactional(readOnly = true)
	public List<SubjectView> listSubjects() {
		caller.requireScheduler();
		Set<String> scheduled = subjects.scheduledSubjectIds();
		return subjects.findAllByOrderByCourseCodeAsc().stream()
				.map(s -> Views.subject(s, scheduled.contains(s.getId()))).toList();
	}

	@Override
	public SubjectView addSubject(String courseCode, String title, int creditHours, RoomType defaultRoomType,
			String department, List<String> typicalEquipment) {
		return saveSubject(null, courseCode, title, creditHours, defaultRoomType, department, typicalEquipment);
	}

	@Override
	public SubjectView updateSubject(String id, String courseCode, String title, int creditHours, RoomType defaultRoomType,
			String department, List<String> typicalEquipment) {
		return saveSubject(id, courseCode, title, creditHours, defaultRoomType, department, typicalEquipment);
	}

	private SubjectView saveSubject(String id, String courseCode, String title, int creditHours, RoomType defaultRoomType,
			String department, List<String> typicalEquipment) {
		caller.requireScheduler();
		SubjectEntity existing = id == null ? null : subjects.lockById(id)
				.orElseThrow(() -> new NotFoundException("Subject not found."));
		if (existing != null && existing.getDepartment() != null && !caller.mayEdit(existing.getDepartment())) {
			throw new AccessDeniedException("You are not authorized to edit subjects in the department '"
					+ existing.getDepartment() + "'.");
		}
		String code = Check.text(courseCode, "Course code", 30);
		String name = Check.text(title, "Title", 200);
		Check.atLeastOne(creditHours, "Credit hours");
		Check.required(defaultRoomType, "Default room type");
		Set<String> items = Check.items(typicalEquipment, "Equipment entry", 100);
		subjects.findAllByOrderByCourseCodeAsc().stream()
				.filter(subject -> !subject.getId().equals(id))
				.filter(subject -> Keys.of(subject.getCourseCode()).equals(Keys.of(code)))
				.findFirst()
				.ifPresent(subject -> {
					throw new BusinessRuleException("Duplicate subject code: '" + code + "' matches '"
							+ subject.getCourseCode() + "', which is already in the catalog.");
				});
		String targetDepartment = resolveDepartment(department, existing);
		if (existing == null) {
			SubjectEntity saved = subjects.save(SubjectEntity.create(code, name, creditHours, defaultRoomType,
					targetDepartment, items));
			return Views.subject(saved, false);
		}
		existing.updateDetails(code, name, creditHours, defaultRoomType, targetDepartment, items);
		return Views.subject(existing, subjects.scheduledSubjectIds().contains(id));
	}

	/**
	 * The User's Guide says a subject needs only a code, title, credit hours and room type, so department is optional.
	 * New subjects default to the scheduler's sole department when there is one. An edit may leave it blank.
	 * The scheduler must manage any department they specify (TR3.4).
	 */
	private String resolveDepartment(String department, SubjectEntity existing) {
		String d = Check.optional(department, "Department", 100);
		if (d == null) {
			if (existing != null) {
				return null;
			}
			Set<String> mine = caller.departments();
			return mine.size() == 1 ? mine.iterator().next() : null;
		}
		String canonical = caller.canonicalDepartment(d);
		if (!caller.mayEdit(canonical)) {
			throw new AccessDeniedException("You are not authorized to manage subjects in the department '" + d + "'.");
		}
		return canonical;
	}

	// ---------------- rooms ----------------

	@Override
	@Transactional(readOnly = true)
	public List<RoomView> listRooms() {
		caller.requireSchedulerOrInstructor();
		return rooms.findAllByOrderByNameAsc().stream().map(Views::room).toList();
	}

	@Override
	public RoomView addRoom(String name, String building, int capacity, RoomType roomType,
			List<String> fixedEquipment) {
		return saveRoom(null, name, building, capacity, roomType, fixedEquipment);
	}

	@Override
	public RoomView updateRoom(String id, String name, String building, int capacity, RoomType roomType,
			List<String> fixedEquipment) {
		return saveRoom(id, name, building, capacity, roomType, fixedEquipment);
	}

	private RoomView saveRoom(String id, String name, String building, int capacity, RoomType roomType,
			List<String> fixedEquipment) {
		caller.requireScheduler();
		RoomEntity existing = id == null ? null : lockedRoom(id);
		String n = Check.text(name, "Room name", 100);
		String b = Check.text(building, "Building", 100);
		Check.atLeastOne(capacity, "Capacity");
		Check.required(roomType, "Room type");
		Set<String> items = Check.items(fixedEquipment, "Equipment entry", 100);
		rooms.findAllByOrderByNameAsc().stream()
				.filter(room -> !room.getId().equals(id))
				.filter(room -> Keys.of(room.getName()).equals(Keys.of(n)))
				.findFirst()
				.ifPresent(room -> {
					throw new BusinessRuleException("Duplicate room name: '" + n + "' matches the existing room '"
							+ room.getName() + "'.");
				});
		if (existing == null) {
			return Views.room(rooms.save(RoomEntity.create(n, b, capacity, roomType, items)));
		}
		existing.updateDetails(n, b, capacity, roomType, items);
		return Views.room(existing);
	}

	@Override
	public RoomView setRoomStatus(String roomId, ResourceStatus status) {
		caller.requireScheduler();
		Check.required(status, "Status");
		RoomEntity room = rooms.findById(roomId).orElseThrow(() -> new NotFoundException("Room not found."));
		room.setStatus(status); // history is kept: nothing is deleted (FR2.5)
		return Views.room(room);
	}

	private RoomEntity lockedRoom(String id) {
		return rooms.lockById(id).orElseThrow(() -> new NotFoundException("Room not found."));
	}

	// ---------------- equipment ----------------

	@Override
	@Transactional(readOnly = true)
	public List<EquipmentView> listEquipment() {
		caller.requireSchedulerOrInstructor();
		return equipment.findAllByOrderByNameAsc().stream().map(e -> Views.equipment(e, null)).toList();
	}

	@Override
	public EquipmentView addEquipment(String name, String itemType, int unitCount, String homeLocation) {
		return saveEquipment(null, name, itemType, unitCount, homeLocation);
	}

	@Override
	public EquipmentView updateEquipment(String id, String name, String itemType, int unitCount, String homeLocation) {
		return saveEquipment(id, name, itemType, unitCount, homeLocation);
	}

	private EquipmentView saveEquipment(String id, String name, String itemType, int unitCount, String homeLocation) {
		caller.requireScheduler();
		EquipmentEntity existing = id == null ? null : lockedEquipment(id);
		String n = Check.text(name, "Item name", 100);
		String type = Check.text(itemType, "Item type", 100);
		Check.atLeastOne(unitCount, "Unit count");
		String home = Check.optional(homeLocation, "Home location", 200);
		if ((existing == null || !existing.getName().equalsIgnoreCase(n)) && equipment.existsByNameIgnoreCase(n)) {
			throw new BusinessRuleException("Duplicate item name: '" + n + "' already exists.");
		}
		if (existing == null) {
			return Views.equipment(equipment.save(EquipmentEntity.create(n, type, unitCount, home)), null);
		}
		existing.updateDetails(n, type, unitCount, home);
		return Views.equipment(existing, null);
	}

	@Override
	public EquipmentView setEquipmentStatus(String equipmentId, ResourceStatus status) {
		caller.requireScheduler();
		Check.required(status, "Status");
		EquipmentEntity item = equipment.findById(equipmentId)
				.orElseThrow(() -> new NotFoundException("Equipment item not found."));
		item.setStatus(status);
		return Views.equipment(item, null);
	}

	private EquipmentEntity lockedEquipment(String id) {
		return equipment.lockById(id).orElseThrow(() -> new NotFoundException("Equipment item not found."));
	}
}
