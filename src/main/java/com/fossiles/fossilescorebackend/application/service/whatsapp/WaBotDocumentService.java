package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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

    public boolean ready() {
        try {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_bot_document')", Boolean.class));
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
        try {
            byte[] bytes = file.getBytes();
            if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
                text = plainText(bytes);
            } else if (lower.endsWith(".docx")) {
                text = docxText(bytes);
            } else if (lower.endsWith(".pdf")) {
                text = pdfText(bytes);
            } else {
                throw new BusinessException("Sube un archivo .md, .txt, .docx o .pdf.");
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("WhatsApp: no se pudo leer el documento del bot: {}", ex.getMessage());
            throw new BusinessException("No se pudo leer «" + name + "». Revisa que no esté dañado ni tenga contraseña.");
        }
        text = tidy(text);
        if (text.isEmpty()) {
            throw new BusinessException("«" + name + "» no tiene texto que se pueda leer. Si es un PDF escaneado, pásalo a Word o a .md.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", cut(name.replaceAll("\\.[^.]+$", "").replaceAll("[_-]+", " ").trim(), 120));
        out.put("file_name", cut(name, 255));
        out.put("content", text);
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
