package api;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import service.ReportsService;
import service.view.ReportView;

@RestController
public class ReportsController {

	private final ReportsService reports;

	public ReportsController(ReportsService reports) {
		this.reports = reports;
	}

	@GetMapping("/reports")
	@PreAuthorize("hasRole('SCHEDULER')")
	public ResponseEntity<ReportView> getReport(@RequestParam("period") String period) {
		if (period.isBlank()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Set period to the Scheduling term ID.");
		}
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reports.forTerm(period.strip()));
	}
}
