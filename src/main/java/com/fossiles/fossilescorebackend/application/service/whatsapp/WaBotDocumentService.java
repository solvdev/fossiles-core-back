package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Documentos que Marketing sube para el bot (preguntas y respuestas frecuentes, habilidades): se guarda solo el texto y
 * los activos van completos en las instrucciones de la IA. Por eso hay un tope de tamaño: cada mensaje los vuelve a leer.
 * Nunca se recorta un documento en silencio; si no cabe, se avisa.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaBotDocumentService {

    /** Letras que pueden sumar todos los documentos activos (unos 10 mil tokens por mensaje). */
    static final int MAX_TOTAL = 40_000;
    private static final String COLUMNS = "id, title, content, file_name, active, updated_at";

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;

    private volatile boolean tableReady;

    public boolean ready() {
        if (tableReady) {
            return true;
        }
        try {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_bot_document')", Boolean.class));
            return tableReady;
        } catch (Exception ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ pantalla

    public Map<String, Object> list() throws BusinessException {
        guard.assertCanView();
        boolean ready = ready();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ready", ready);
        out.put("maxTotal", MAX_TOTAL);
        out.put("documents", ready ? load(false) : List.of());
        return out;
    }

    /** Lee el archivo y devuelve su texto para revisarlo en pantalla; todavía no guarda nada. */
    public Map<String, Object> extract(MultipartFile file) throws BusinessException {
        guard.assertCanEdit();
        if (file == null || file.isEmpty()) {
            throw new BusinessException("El archivo está vacío.");
        }
        String name = file.getOriginalFilename() == null ? "documento" : file.getOriginalFilename().replaceAll("^.*[/\\\\]", "");
        String lower = name.toLowerCase(Locale.ROOT);
        String text;
        List<String> skippedSheets = new ArrayList<>();
        boolean excel = lower.endsWith(".xlsx") || lower.endsWith(".xls");
        try {
            byte[] bytes = file.getBytes();
            if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
                text = plainText(bytes);
            } else if (lower.endsWith(".docx")) {
                text = docxText(bytes);
            } else if (lower.endsWith(".pdf")) {
                text = pdfText(bytes);
            } else if (excel) {
                text = excelText(bytes, skippedSheets);
            } else {
                throw new BusinessException("Sube un archivo Excel, Word (.docx), .pdf, .md o .txt.");
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("WhatsApp: no se pudo leer el documento del bot: {}", ex.getMessage());
            throw new BusinessException("No se pudo leer «" + name + "». Revisa que no esté dañado ni tenga contraseña.");
        }
        text = tidy(text);
        if (text.isEmpty() && excel) {
            throw new BusinessException("«" + name + "» necesita una fila de encabezados con «Pregunta» y «Respuesta» (y «Categoría» "
                    + "si quieres agruparlas). Para habilidades: «Habilidad», «Cuándo» y «Pasos».");
        }
        if (text.isEmpty()) {
            throw new BusinessException("«" + name + "» no tiene texto que se pueda leer. Si es un PDF escaneado, pásalo a Word o a .md.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", cut(name.replaceAll("\\.[^.]+$", "").replaceAll("[_-]+", " ").trim(), 120));
        out.put("file_name", cut(name, 255));
        out.put("content", text);
        // Excel ya sale con el formato de la plantilla (una fila = una entrada): la pantalla no tiene que adivinar.
        out.put("structured", excel);
        out.put("skippedSheets", skippedSheets);
        return out;
    }

    public Map<String, Object> save(Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!ready()) {
            throw new BusinessException("Falta correr scripts/produccion-whatsapp-chatbot/08-documentos-del-bot.sql.");
        }
        String title = cut(text(in.get("title")), 120);
        if (title.isEmpty()) {
            throw new BusinessException("El documento necesita un título.");
        }
        String content = tidy(text(in.get("content")));
        if (content.isEmpty()) {
            throw new BusinessException("El documento no tiene texto.");
        }
        String name = cut(text(in.get("file_name")), 255);
        String fileName = name.isEmpty() ? null : name;
        boolean active = !Boolean.FALSE.equals(in.get("active"));
        Long id = in.get("id") instanceof Number n ? n.longValue() : null;
        if (content.length() > MAX_TOTAL) {
            throw new BusinessException("El documento tiene " + content.length() + " letras y el máximo es " + MAX_TOTAL + ". Resúmelo.");
        }
        if (active) {
            Integer others = jdbc.queryForObject("SELECT COALESCE(SUM(LENGTH(content)), 0)::int FROM wa_bot_document "
                    + "WHERE active AND id <> ?", Integer.class, id == null ? -1L : id);
            int total = (others == null ? 0 : others) + content.length();
            if (total > MAX_TOTAL) {
                throw new BusinessException("Los documentos activos sumarían " + total + " letras y el máximo es " + MAX_TOTAL
                        + ". Acorta este o apaga otro.");
            }
        }
        Long userId = guard.currentUserId();
        if (id == null) {
            KeyHolder keys = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO wa_bot_document (title, content, file_name, active, "
                        + "updated_by, updated_at) VALUES (?, ?, ?, ?, ?, NOW())", new String[]{"id"});
                ps.setString(1, title);
                ps.setString(2, content);
                ps.setString(3, fileName);
                ps.setBoolean(4, active);
                ps.setObject(5, userId, Types.BIGINT);
                return ps;
            }, keys);
            id = keys.getKey() == null ? null : keys.getKey().longValue();
        } else {
            int n = jdbc.update("UPDATE wa_bot_document SET title = ?, content = ?, file_name = ?, active = ?, updated_by = ?, "
                    + "updated_at = NOW() WHERE id = ?", title, content, fileName, active, userId, id);
            if (n == 0) {
                throw new BusinessException("Ese documento ya no existe.");
            }
        }
        return jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_bot_document WHERE id = ?", id).stream().findFirst().orElseThrow();
    }

    public void delete(long id) throws BusinessException {
        guard.assertCanEdit();
        if (ready()) {
            jdbc.update("DELETE FROM wa_bot_document WHERE id = ?", id);
        }
    }

    // ------------------------------------------------------------------ bot

    /** Documentos activos para el bot; sin tabla o con error, ninguno (el bot sigue funcionando). */
    List<Map<String, Object>> activeDocuments() {
        try {
            return ready() ? load(true) : List.of();
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudieron leer los documentos del bot: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<Map<String, Object>> load(boolean onlyActive) {
        return jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_bot_document" + (onlyActive ? " WHERE active" : "") + " ORDER BY id");
    }

    // ------------------------------------------------------------------ leer archivos

    /** UTF-8; si no lo es (Bloc de notas viejo), Windows-1252 para no perder tildes. */
    static String plainText(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    /** Word con su estructura: títulos como «#» según su nivel, viñetas como «-» y tablas como «a | b», en el orden del documento. */
    static String docxText(byte[] bytes) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph p) {
                    String line = p.getText().trim();
                    String style = p.getStyle() == null ? "" : p.getStyle().toLowerCase(Locale.ROOT);
                    boolean heading = style.startsWith("heading") || style.startsWith("ttulo") || style.startsWith("título")
                            || style.startsWith("titulo") || style.equals("title");
                    if (line.isEmpty()) {
                        sb.append('\n');
                    } else {
                        sb.append(heading ? "\n" + "#".repeat(headingLevel(style)) + " " : p.getNumID() != null ? "- " : "").append(line).append('\n');
                    }
                } else if (element instanceof XWPFTable table) {
                    for (XWPFTableRow row : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (XWPFTableCell cell : row.getTableCells()) {
                            cells.add(cell.getText().replaceAll("\\s+", " ").trim());
                        }
                        sb.append(String.join(" | ", cells)).append('\n');
                    }
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    /** «heading2» / «ttulo2» → 2; el título del documento → 1. */
    private static int headingLevel(String style) {
        String digits = style.replaceAll("\\D", "");
        return digits.isEmpty() ? 1 : Math.max(1, Math.min(6, digits.charAt(0) - '0'));
    }

    /**
     * Excel: en cada hoja busca la fila de encabezados («Pregunta» y «Respuesta», o «Habilidad»); cada fila siguiente es una
     * entrada. «Categoría» agrupa. Las hojas sin esos encabezados (resúmenes, gráficas) no se usan y se anotan.
     */
    static String excelText(byte[] bytes, List<String> skippedSheets) throws IOException {
        DataFormatter format = new DataFormatter(Locale.forLanguageTag("es-GT"));
        format.setUseCachedValuesForFormulaCells(true);
        StringBuilder sb = new StringBuilder();
        try (Workbook book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            for (Sheet sheet : book) {
                Map<Integer, String> headers = null;
                int title = -1;
                int answer = -1;
                int category = -1;
                String section = null;
                String lastCategory = "";
                for (Row row : sheet) {
                    if (headers == null) {
                        Map<Integer, String> cells = new LinkedHashMap<>();
                        for (Cell cell : row) {
                            String value = format.formatCellValue(cell).trim();
                            if (!value.isEmpty()) {
                                cells.put(cell.getColumnIndex(), value);
                            }
                        }
                        int question = column(cells, "pregunta");
                        int reply = column(cells, "respuesta");
                        int skill = column(cells, "habilidad");
                        if (question >= 0 && reply >= 0 && question != reply) {
                            title = question;
                            answer = reply;
                        } else if (skill >= 0 && cells.size() > 1) {
                            title = skill;
                        } else {
                            continue;
                        }
                        category = column(cells, "categoria");
                        headers = cells;
                        continue;
                    }
                    String name = format.formatCellValue(row.getCell(title)).replaceAll("\\s+", " ").trim();
                    String body;
                    if (answer >= 0) {
                        body = format.formatCellValue(row.getCell(answer)).trim();
                    } else {
                        List<String> parts = new ArrayList<>();
                        for (Map.Entry<Integer, String> h : headers.entrySet()) {
                            String key = WaPriceGuard.normalize(h.getValue());
                            String value = format.formatCellValue(row.getCell(h.getKey())).trim();
                            if (h.getKey() != title && h.getKey() != category && !value.isEmpty() && !key.isEmpty()
                                    && !key.equals("no") && !key.equals("n")) {
                                parts.add(h.getValue() + ": " + value);
                            }
                        }
                        body = String.join("\n", parts);
                    }
                    if (name.isEmpty() && body.isEmpty()) {
                        continue;
                    }
                    String group = category < 0 ? "" : format.formatCellValue(row.getCell(category)).replaceAll("\\s+", " ").trim();
                    lastCategory = group.isEmpty() ? lastCategory : group; // celdas combinadas: solo la primera trae el texto
                    String heading = answer < 0 ? "Habilidades" : lastCategory.isEmpty() ? "Preguntas frecuentes" : lastCategory;
                    if (!heading.equals(section)) {
                        sb.append("# ").append(heading).append("\n\n");
                        section = heading;
                    }
                    sb.append("## ").append(name).append('\n').append(body.replaceAll("(?m)^#{1,2}\\s+", "### ")).append("\n\n");
                }
                if (headers == null && sheet.getPhysicalNumberOfRows() > 0) {
                    skippedSheets.add(sheet.getSheetName());
                }
            }
        }
        return sb.toString();
    }

    /** Columna cuyo encabezado empieza con la palabra («Preguntas», «Respuesta sugerida»), o -1. */
    private static int column(Map<Integer, String> cells, String word) {
        return cells.entrySet().stream().filter(e -> WaPriceGuard.normalize(e.getValue()).startsWith(word))
                .map(Map.Entry::getKey).findFirst().orElse(-1);
    }

    private static String pdfText(byte[] bytes) throws IOException {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    /** Sin marca BOM ni nulos (Postgres no los acepta), saltos de línea parejos y sin líneas vacías de más. */
    static String tidy(String text) {
        return text.replace("\uFEFF", "").replace("\u0000", "").replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
