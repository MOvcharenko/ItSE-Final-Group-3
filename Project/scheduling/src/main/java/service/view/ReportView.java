package service.view;

import java.util.List;

public record ReportView(List<Row> rows) {

	public record Row(String metric, long value) {
	}
}
