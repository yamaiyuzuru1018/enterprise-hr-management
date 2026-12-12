package demo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class HrApplication {
    private static final Map<String, List<String>> COLUMNS = Map.of(
        "departments", List.of("code", "name", "manager"),
        "salaries", List.of("department_id", "employee", "pay_month", "base_pay", "bonus", "deduction"),
        "expenses", List.of("department_id", "spent_on", "category", "amount", "notes"),
        "assets", List.of("code", "name", "total"),
        "leave_requests", List.of("department_id", "employee", "start_on", "end_on", "reason"),
        "asset_requests", List.of("department_id", "employee", "asset_id", "quantity", "reason")
    );
    private final JdbcTemplate db;

    public HrApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(HrApplication.class, args); }

    @GetMapping("/{table}")
    public List<Map<String, Object>> list(@PathVariable String table) {
        columns(table);
        String fields = switch (table) {
            case "salaries" -> "*, base_pay+bonus-deduction AS net_pay";
            case "assets" -> "*, total-allocated AS available";
            default -> "*";
        };
        return db.queryForList("SELECT " + fields + " FROM " + table + " ORDER BY id DESC");
    }

    @PostMapping("/{table}")
    @ResponseStatus(HttpStatus.CREATED)
    public void create(@PathVariable String table, @RequestBody Map<String, Object> form) {
        var columns = columns(table);
        var values = values(table, form);
        String placeholders = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + table + " (" + String.join(",", columns) + ") VALUES (" + placeholders + ")", values.toArray());
    }

    @PutMapping("/{table}/{id}")
    public void edit(@PathVariable String table, @PathVariable long id, @RequestBody Map<String, Object> form) {
        var columns = columns(table);
        var values = values(table, form);
        String assignments = String.join(",", columns.stream().map(column -> column + "=?").toList());
        String guard = requestTable(table) ? " AND status='PENDING'" : "";
        values.add(id);
        if (table.equals("assets")) {
            guard = " AND allocated<=?";
            values.add(values.get(2));
        }
        int updated = db.update("UPDATE " + table + " SET " + assignments + " WHERE id=?" + guard, values.toArray());
        if (updated == 0) {
            exists(table, id);
            throw error(HttpStatus.CONFLICT, table.equals("assets") ? "总量不能少于已领用数量" : "已审批的申请不能修改");
        }
    }

    @DeleteMapping("/{table}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String table, @PathVariable long id) {
        columns(table);
        String guard = requestTable(table) ? " AND status='PENDING'" : "";
        if (db.update("DELETE FROM " + table + " WHERE id=?" + guard, id) == 0) {
            exists(table, id);
            throw error(HttpStatus.CONFLICT, "已审批的申请不能删除");
        }
    }

    record Decision(Boolean approved, String opinion) {}

    @PostMapping("/{table}/{id}/decision")
    @Transactional
    public void decide(@PathVariable String table, @PathVariable long id, @RequestBody Decision decision) {
        if (!requestTable(table)) throw error(HttpStatus.NOT_FOUND, "审批模块不存在");
        if (decision.approved() == null) throw error(HttpStatus.BAD_REQUEST, "请选择审批结果");
        String opinion = required(decision.opinion(), "审批意见", 500);
        var rows = db.queryForList("SELECT * FROM " + table + " WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw error(HttpStatus.NOT_FOUND, "申请不存在");
        var row = rows.get(0);
        if (!"PENDING".equals(row.get("status"))) throw error(HttpStatus.CONFLICT, "该申请已处理");
        if (decision.approved() && table.equals("asset_requests")) {
            int quantity = ((Number) row.get("quantity")).intValue();
            int changed = db.update("UPDATE assets SET allocated=allocated+? WHERE id=? AND total-allocated>=?",
                quantity, row.get("asset_id"), quantity);
            if (changed == 0) throw error(HttpStatus.CONFLICT, "可用资产数量不足，申请仍待审批");
        }
        db.update("UPDATE " + table + " SET status=?, opinion=?, decided_at=CURRENT_TIMESTAMP WHERE id=?",
            decision.approved() ? "APPROVED" : "REJECTED", opinion, id);
    }

    private ArrayList<Object> values(String table, Map<String, Object> form) {
        var result = new ArrayList<Object>();
        for (String column : columns(table)) {
            Object input = form.get(column);
            Object value = switch (column) {
                case "department_id", "asset_id" -> integer(input, column, 1, Long.MAX_VALUE);
                case "total" -> integer(input, "库存总量", 0, Integer.MAX_VALUE);
                case "quantity" -> integer(input, "申请数量", 1, Integer.MAX_VALUE);
                case "base_pay", "bonus", "deduction", "amount" -> money(input, column);
                case "start_on", "end_on", "spent_on" -> date(input, column);
                case "pay_month" -> month(input);
                default -> required(input, column, switch (column) {
                    case "code" -> 40;
                    case "notes", "reason" -> 500;
                    default -> 120;
                });
            };
            result.add(value);
        }
        if (table.equals("salaries")) {
            BigDecimal gross = ((BigDecimal) result.get(3)).add((BigDecimal) result.get(4));
            if (gross.compareTo((BigDecimal) result.get(5)) < 0) throw error(HttpStatus.BAD_REQUEST, "扣款不能超过应发金额");
        }
        if (table.equals("leave_requests") && ((LocalDate) result.get(3)).isBefore((LocalDate) result.get(2))) {
            throw error(HttpStatus.BAD_REQUEST, "结束日期不能早于开始日期");
        }
        return result;
    }

    private String required(Object value, String field, int max) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= max) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, field + " 长度应在 1 到 " + max + " 之间");
    }

    private long integer(Object value, String field, long min, long max) {
        try {
            long number = Long.parseLong(String.valueOf(value));
            if (number >= min && number <= max) return number;
        } catch (NumberFormatException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, field + " 须为有效整数");
    }

    private BigDecimal money(Object value, String field) {
        String text = String.valueOf(value);
        if (text.matches("[0-9]{1,10}(\\.[0-9]{1,2})?")) {
            BigDecimal amount = new BigDecimal(text);
            if (!field.equals("amount") || amount.signum() > 0) return amount;
        }
        throw error(HttpStatus.BAD_REQUEST, field + " 金额无效，最多保留两位小数");
    }

    private LocalDate date(Object value, String field) {
        try {
            LocalDate date = LocalDate.parse(String.valueOf(value));
            if (date.getYear() >= 1000 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, field + " 日期无效");
    }

    private String month(Object value) {
        try {
            YearMonth month = YearMonth.parse(String.valueOf(value));
            if (month.getYear() >= 1000 && month.getYear() <= 9999) return month.toString();
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "薪资月份无效");
    }

    private boolean requestTable(String table) { return table.equals("asset_requests") || table.equals("leave_requests"); }

    private List<String> columns(String table) {
        var columns = COLUMNS.get(table);
        if (columns == null) throw error(HttpStatus.NOT_FOUND, "模块不存在");
        return columns;
    }

    private void exists(String table, long id) {
        if (db.queryForList("SELECT id FROM " + table + " WHERE id=?", id).isEmpty()) {
            throw error(HttpStatus.NOT_FOUND, "记录不存在");
        }
    }

    private ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> knownError(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatus()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> dataConflict() {
        return Map.of("error", "编号或工资登记重复，关联记录不存在，或当前记录仍被引用");
    }
}
