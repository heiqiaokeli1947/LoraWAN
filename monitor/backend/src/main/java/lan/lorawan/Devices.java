package lan.lorawan;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/devices")
public class Devices {
    private static final String EXCEL = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final List<String> HEADERS = List.of("DevEUI", "设备名称", "备注");
    private static final int MAX_FILE_SIZE = 1024 * 1024;
    private final JdbcTemplate database;
    private final TransactionTemplate transaction;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final Object changes = new Object();

    public Devices(JdbcTemplate database, TransactionTemplate transaction, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.database = database;
        this.transaction = transaction;
        this.json = json;
    }

    List<Telemetry.Device> list() {
        return database.query("SELECT dev_eui, name, port FROM devices ORDER BY name, dev_eui",
                (row, index) -> new Telemetry.Device(row.getString(1), row.getString(2), row.getString(3)));
    }

    // An exact range keeps (device, recorded_at DESC) as the ordering index.
    // A plain equality lets PostgreSQL scan the global time index backwards
    // for each offline device, scanning the same recent samples repeatedly.
    static final String LAST_SEEN_SQL = """
            (SELECT t.recorded_at FROM readings t
             WHERE t.device BETWEEN d.dev_eui AND d.dev_eui
             ORDER BY t.device, t.recorded_at DESC LIMIT 1)
            """;

    @GetMapping
    public List<DeviceStatus> statuses() {
        return database.query("""
                SELECT d.dev_eui, d.name, d.port,
                    %s AS last_seen,
                    (SELECT r.metrics FROM readings r WHERE r.device = d.dev_eui AND r.fport IN (5,22)
                     ORDER BY COALESCE(r.sampled_at, r.recorded_at) DESC, r.id DESC LIMIT 1) AS environment_metrics, d.monitoring
                FROM devices d ORDER BY d.name, d.dev_eui
                """.formatted(LAST_SEEN_SQL), (row, index) -> new DeviceStatus(row.getString(1), row.getString(2),
                row.getString(3), row.getObject(4, OffsetDateTime.class), deviceType(row.getString(5)), row.getString(6)));
    }

    private Integer deviceType(String metrics) {
        if (metrics == null) return null;
        try {
            var type = json.readTree(metrics).path("deviceType");
            return type.isIntegralNumber() ? type.asInt() : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    boolean exists(String id) {
        return Boolean.TRUE.equals(database.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM devices WHERE dev_eui = ?)", Boolean.class, id));
    }

    static boolean validId(String id) {
        return id.matches("[0-9a-f]{16}") && !id.equals("0000000000000000");
    }

    void discover(String id) {
        if (exists(id)) return;
        synchronized (changes) {
            if (!exists(id)) write(new DeviceForm(id, "未命名 · " + id.toUpperCase(Locale.ROOT), ""));
        }
    }

    @PutMapping(consumes = "application/json")
    public void save(@RequestBody DeviceForm form) {
        DeviceForm device = validate(form);
        synchronized (changes) {
            write(device);
        }
    }

    @GetMapping(value = "/export", produces = EXCEL)
    public ResponseEntity<byte[]> exportWorkbook() throws IOException {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("设备");
            var header = sheet.createRow(0);
            for (int column = 0; column < HEADERS.size(); column++) {
                header.createCell(column).setCellValue(HEADERS.get(column));
            }
            sheet.setColumnWidth(0, 22 * 256);
            sheet.setColumnWidth(1, 30 * 256);
            sheet.setColumnWidth(2, 34 * 256);
            sheet.createFreezePane(0, 1);
            int index = 1;
            for (var device : list()) {
                var row = sheet.createRow(index++);
                row.createCell(0).setCellValue(device.id().toUpperCase(Locale.ROOT));
                row.createCell(1).setCellValue(device.name());
                row.createCell(2).setCellValue(device.port());
            }
            workbook.write(output);
            return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=devices.xlsx")
                    .body(output.toByteArray());
        }
    }

    @PostMapping(value = "/import", consumes = EXCEL)
    public ImportResult importWorkbook(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_FILE_SIZE + 1);
        if (bytes.length > MAX_FILE_SIZE) throw badRequest("Excel 文件不能超过 1 MB。");
        var imported = new LinkedHashMap<String, DeviceForm>();
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var sheet = workbook.getSheetAt(0);
            if (sheet.getLastRowNum() > 1000) throw badRequest("每次最多导入 1000 行。");
            if (!List.of(cell(sheet.getRow(0), 0), cell(sheet.getRow(0), 1),
                    cell(sheet.getRow(0), 2)).equals(HEADERS)) {
                throw badRequest("请使用导出的 Excel 表头。");
            }
            for (int index = 1; index <= sheet.getLastRowNum(); index++) {
                try {
                    var row = sheet.getRow(index);
                    var form = new DeviceForm(cell(row, 0), cell(row, 1), cell(row, 2));
                    if (form.id().isEmpty() && form.name().isEmpty() && form.port().isEmpty()) continue;
                    var device = validate(form);
                    if (imported.putIfAbsent(device.id(), device) != null) throw badRequest("DevEUI 重复。");
                } catch (ResponseStatusException error) {
                    throw badRequest("第 " + (index + 1) + " 行：" + error.getReason());
                }
            }
        } catch (ResponseStatusException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw badRequest("无法读取 .xlsx 工作簿。");
        }
        synchronized (changes) {
            transaction.executeWithoutResult(status -> imported.values().forEach(this::write));
        }
        return new ImportResult(imported.size());
    }

    private void write(DeviceForm device) {
        if (database.update("UPDATE devices SET name = ?, port = ? WHERE dev_eui = ?",
                device.name(), device.port(), device.id()) == 0) {
            database.update("INSERT INTO devices (dev_eui, name, port) VALUES (?, ?, ?)",
                    device.id(), device.name(), device.port());
        }
    }

    private static String cell(Row row, int index) {
        var cell = row == null ? null : row.getCell(index, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
        if (cell == null) return "";
        if (cell.getCellType() != CellType.STRING) throw badRequest("请将单元格设置为文本。");
        return cell.getStringCellValue().strip();
    }

    private static DeviceForm validate(DeviceForm form) {
        String id = text(form.id()).toLowerCase(Locale.ROOT);
        String name = text(form.name());
        String port = text(form.port());
        if (!validId(id)) throw badRequest("DevEUI 必须是有效的 16 位十六进制值。");
        if (name.isEmpty() || name.length() > 100) throw badRequest("设备名称须为 1–100 个字符。");
        if (port.length() > 100) throw badRequest("备注最多 100 个字符。");
        return new DeviceForm(id, name, port);
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ErrorMessage> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(new ErrorMessage(error.getReason()));
    }

    record DeviceForm(String id, String name, String port) {}
    record DeviceStatus(String id, String name, String port, OffsetDateTime lastSeen, Integer deviceType, String monitoring) {}
    record ImportResult(int count) {}
    record ErrorMessage(String message) {}
}
