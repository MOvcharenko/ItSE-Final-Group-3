package api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import api.dto.EquipmentRequest;
import api.dto.ResourceStatusRequest;
import api.dto.RoomRequest;
import api.dto.SubjectRequest;
import jakarta.validation.Valid;
import service.CatalogService;
import service.view.EquipmentView;
import service.view.RoomView;
import service.view.SubjectView;

/**
 * Subjects, Rooms and Equipment catalogs. Thin by design: bind, validate, delegate (TR1.1).
 * Roles (TR3): Schedulers read and write everything; Instructors may only read rooms and equipment
 * (they need them to request bookings); Students get 403 on all of it (TR3.2).
 * The service layer re-checks the caller, so a missing annotation here is not the only line of defence.
 */
@RestController
@RequestMapping("/api")
public class CatalogController {

	private final CatalogService catalog;

	public CatalogController(CatalogService catalog) {
		this.catalog = catalog;
	}

	// ---- Subjects (Scheduler only) ----

	@GetMapping("/subjects")
	@PreAuthorize("hasRole('SCHEDULER')")
	public List<SubjectView> listSubjects() {
		return catalog.listSubjects();
	}

	@PostMapping("/subjects")
	@PreAuthorize("hasRole('SCHEDULER')")
	public ResponseEntity<SubjectView> saveSubject(@RequestParam(name = "id", required = false) String id,
			@Valid @RequestBody SubjectRequest r) {
		if (id != null) {
			return ResponseEntity.ok(catalog.updateSubject(id, r.courseCode(), r.title(), r.creditHours(),
					r.defaultRoomType(), r.department(), r.typicalEquipment()));
		}
		return ResponseEntity.status(HttpStatus.CREATED).body(catalog.addSubject(r.courseCode(), r.title(),
				r.creditHours(), r.defaultRoomType(), r.department(), r.typicalEquipment()));
	}

	// ---- Rooms ----

	@GetMapping("/rooms")
	@PreAuthorize("hasAnyRole('SCHEDULER','INSTRUCTOR')")
	public List<RoomView> listRooms() {
		return catalog.listRooms();
	}

	@PostMapping("/rooms")
	@PreAuthorize("hasRole('SCHEDULER')")
	public ResponseEntity<RoomView> saveRoom(@RequestParam(name = "id", required = false) String id,
			@Valid @RequestBody RoomRequest r) {
		if (id != null) {
			return ResponseEntity.ok(catalog.updateRoom(id, r.name(), r.building(), r.capacity(), r.roomType(),
					r.fixedEquipment()));
		}
		return ResponseEntity.status(HttpStatus.CREATED).body(catalog.addRoom(r.name(), r.building(),
				r.capacity(), r.roomType(), r.fixedEquipment()));
	}

	@PatchMapping("/rooms/{id}/status")
	@PreAuthorize("hasRole('SCHEDULER')")
	public RoomView setRoomStatus(@PathVariable("id") String id, @Valid @RequestBody ResourceStatusRequest r) {
		return catalog.setRoomStatus(id, r.status());
	}

	// ---- Equipment ----

	@GetMapping("/equipment")
	@PreAuthorize("hasAnyRole('SCHEDULER','INSTRUCTOR')")
	public List<EquipmentView> listEquipment() {
		return catalog.listEquipment();
	}

	@PostMapping("/equipment")
	@PreAuthorize("hasRole('SCHEDULER')")
	public ResponseEntity<EquipmentView> saveEquipment(@RequestParam(name = "id", required = false) String id,
			@Valid @RequestBody EquipmentRequest r) {
		if (id != null) {
			return ResponseEntity.ok(catalog.updateEquipment(id, r.name(), r.itemType(), r.unitCount(), r.homeLocation()));
		}
		return ResponseEntity.status(HttpStatus.CREATED).body(catalog.addEquipment(r.name(), r.itemType(),
				r.unitCount(), r.homeLocation()));
	}

	@PatchMapping("/equipment/{id}/status")
	@PreAuthorize("hasRole('SCHEDULER')")
	public EquipmentView setEquipmentStatus(@PathVariable("id") String id,
			@Valid @RequestBody ResourceStatusRequest r) {
		return catalog.setEquipmentStatus(id, r.status());
	}
}
