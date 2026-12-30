package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.util.NameSimilarity;
import com.fossiles.fossilescorebackend.application.util.ProductCinchoType;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Carga por Excel de lo vendido en un mes que el sistema no tiene (p. ej. enero 2026). Cada fila es un producto
 * (con color y talla si aplica) y su cantidad vendida en el mes. Un lote por mes: volver a subirlo lo reemplaza.
 * La lectura acepta la plantilla y también archivos con otros nombres de columna (ver los alias).
 */
@Service
@RequiredArgsConstructor
public class SalesHistoryImportService {

    static final String H_CODE = "Código";
    static final String H_PRODUCT = "Producto";
    static final String H_COLOR = "Color";
    static final String H_SIZE = "Talla";
    static final String H_QTY = "Cantidad vendida";

    private static final List<String> CODE_ALIASES = List.of("codigo", "code", "sku", "cod", "codigo producto",
            "codigo de producto");
    private static final List<String> PRODUCT_ALIASES = List.of("producto", "nombre", "descripcion", "estilo",
            "articulo", "nombre producto", "nombre del producto");
    private static final List<String> COLOR_ALIASES = List.of("color");
    private static final List<String> SIZE_ALIASES = List.of("talla", "size", "medida");
    private static final List<String> QTY_ALIASES = List.of("cantidad vendida", "cantidad", "vendido", "vendidos",
            "unidades", "unidades vendidas", "ventas", "venta", "total", "cant", "cant.");

    /** El encabezado puede venir debajo de un título: se busca en las primeras filas de cada hoja. */
    private static final int HEADER_SEARCH_ROWS = 15;
    private static final int MAX_ISSUES = 300;
    private static final int MAX_SUGGESTIONS = 3;
    private static final double MIN_SUGGESTION_SCORE = 0.25;
    private static final String KIND_PRODUCT = "PRODUCT";
    private static final String KIND_COLOR = "COLOR";
    /** Código que el cliente pone cuando el producto aún no tiene código. */
    private static final String NO_CODE = "PENDIENTE";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final SecurityUtil securityUtil;

    public record Issue(String sheet, int row, String text, String message) {
    }

    public record Line(Long productId, String productCode, String productName, Long colorId, String colorName,
                       String size, int quantity) {
    }

    public record Option(Long id, String code, String name) {
    }

    /** Producto del archivo que no existe en el sistema, con los más parecidos para que la persona elija. */
    public record UnmatchedProduct(String key, String code, String name, int rows, int units,
                                   List<Option> suggestions) {
    }

    public record UnmatchedColor(String key, String text, int rows, int units, List<Option> suggestions) {
    }

    /**
     * Lo que la persona eligió al revisar: clave del archivo → id del sistema (0 = omitir esas filas).
     * Al guardar, las equivalencias quedan para los próximos archivos.
     */
    public record Corrections(Map<String, Long> products, Map<String, Long> colors) {
        static Corrections empty() {
            return new Corrections(Map.of(), Map.of());
        }
    }

    public record ImportResult(int periodYear, int periodMonth, String fileName, boolean applied,
                               boolean replacesExisting, int rowsRead, int totalUnits, int skippedRows,
                               List<Line> lines, List<Issue> issues, List<UnmatchedProduct> unmatchedProducts,
                               List<UnmatchedColor> unmatchedColors, List<Option> products, List<Option> colors) {
    }

    public record Period(Long id, int periodYear, int periodMonth, String fileName, int lineCount, int totalUnits,
                         LocalDateTime createdAt) {
    }

    @Transactional(readOnly = true)
    public List<Period> listPeriods() {
        return jdbc.query("""
                SELECT id, period_year, period_month, file_name, line_count, total_units, created_at
                FROM sales_history_batch
                ORDER BY period_year DESC, period_month DESC
                """, new MapSqlParameterSource(), (rs, i) -> new Period(
                rs.getLong("id"), rs.getInt("period_year"), rs.getInt("period_month"), rs.getString("file_name"),
                rs.getInt("line_count"), rs.getInt("total_units"),
                rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime()));
    }

    @Transactional
    public void deletePeriod(Long id) throws BusinessException {
        int deleted = jdbc.update("DELETE FROM sales_history_batch WHERE id = :id", new MapSqlParameterSource("id", id));
        if (deleted == 0) {
            throw new BusinessException("Ese historial ya no existe.");
        }
    }

    public byte[] buildTemplate() throws BusinessException {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Font bold = wb.createFont();
            bold.setBold(true);
            CellStyle head = wb.createCellStyle();
            head.setFont(bold);
            head.setFillForegroundColor(IndexedColors.LIGHT_YELLOW.getIndex());
            head.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            head.setBorderBottom(BorderStyle.THIN);
            Sheet sheet = wb.createSheet("Ventas del mes");
            String[] headers = {H_CODE, H_PRODUCT, H_COLOR, H_SIZE, H_QTY};
            int[] widths = {16, 40, 18, 10, 18};
            Row row = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                Cell c = row.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(head);
                sheet.setColumnWidth(i, widths[i] * 256);
            }
            sheet.createFreezePane(0, 1);
            Sheet help = wb.createSheet("Cómo llenarla");
            String[] notes = {
                    "Una fila por producto vendido en el mes (todas las ventas de kioscos juntas).",
                    "Código: el código del producto en el sistema. Si no lo tienen, basta el nombre exacto en «Producto».",
                    "Color: como aparece en el sistema (NEGRO, CAFE…). Déjenlo vacío si el producto no maneja color.",
                    "Talla: solo para cinchos. Si no tienen la venta por talla, déjenla vacía.",
                    "Cantidad vendida: unidades vendidas en todo el mes, sin decimales.",
                    "Si un producto se repite en varias filas, las cantidades se suman.",
            };
            for (int i = 0; i < notes.length; i++) {
                help.createRow(i).createCell(0).setCellValue(notes[i]);
            }
            help.setColumnWidth(0, 110 * 256);
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new BusinessException("No se pudo generar la plantilla.", e);
        }
    }

    /** {@code apply=false} solo revisa el archivo; {@code apply=true} guarda lo reconocido y reemplaza el mes. */
    @Transactional
    public ImportResult importFile(int year, int month, String fileName, byte[] content, boolean apply)
            throws BusinessException {
        return importFile(year, month, fileName, content, apply, null);
    }

    /** {@code correctionsJson}: {"products": {clave: id}, "colors": {clave: id}} con lo elegido en la revisión. */
    @Transactional
    public ImportResult importFile(int year, int month, String fileName, byte[] content, boolean apply,
                                   String correctionsJson) throws BusinessException {
        Corrections corrections = parseCorrections(correctionsJson);
        if (month < 1 || month > 12 || year < 2000 || year > 2100) {
            throw new BusinessException("Elige el mes y el año del historial.");
        }
        if (content == null || content.length == 0) {
            throw new BusinessException("El archivo está vacío.");
        }
        Catalog catalog = loadCatalog(corrections);
        Map<String, Line> lines = new LinkedHashMap<>();
        Unmatched unmatched = new Unmatched();
        List<Issue> issues = new ArrayList<>();
        int[] counters = new int[2]; // 0 = filas leídas, 1 = filas omitidas
        boolean headerFound = false;

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            for (Sheet sheet : wb) {
                Header header = findHeader(sheet);
                if (header == null) {
                    continue;
                }
                headerFound = true;
                for (int r = header.rowIndex + 1; r <= sheet.getLastRowNum(); r++) {
                    Row row = sheet.getRow(r);
                    if (row == null) {
                        continue;
                    }
                    readRow(sheet.getSheetName(), row, header, catalog, lines, issues, counters, unmatched);
                }
            }
        } catch (Exception e) {
            throw new BusinessException("No se pudo leer el archivo. Debe ser un Excel (.xlsx o .xls).", e);
        }
        if (!headerFound) {
            throw new BusinessException("No se encontraron las columnas del archivo. Debe traer al menos «"
                    + H_PRODUCT + "» o «" + H_CODE + "» y «" + H_QTY + "». Descarga la plantilla para ver el formato.");
        }

        List<Line> sorted = new ArrayList<>(lines.values());
        sorted.sort(Comparator.comparingInt(Line::quantity).reversed()
                .thenComparing(l -> Objects.toString(l.productCode(), "")));
        int totalUnits = sorted.stream().mapToInt(Line::quantity).sum();
        boolean exists = existingBatchId(year, month) != null;

        if (apply) {
            if (sorted.isEmpty()) {
                throw new BusinessException("No se reconoció ningún producto del archivo; no se guardó nada.");
            }
            save(year, month, fileName, sorted, totalUnits);
            saveAliases(corrections, catalog);
        }
        boolean pending = !unmatched.products.isEmpty() || !unmatched.colors.isEmpty();
        List<Issue> shownIssues = issues.size() > MAX_ISSUES ? issues.subList(0, MAX_ISSUES) : issues;
        return new ImportResult(year, month, fileName, apply, exists, counters[0], totalUnits, counters[1],
                sorted, shownIssues, unmatched.productList(catalog), unmatched.colorList(catalog),
                pending ? catalog.productOptions() : List.of(), pending ? catalog.colorOptions() : List.of());
    }

    private void save(int year, int month, String fileName, List<Line> lines, int totalUnits) {
        jdbc.update("DELETE FROM sales_history_batch WHERE period_year = :y AND period_month = :m",
                new MapSqlParameterSource("y", year).addValue("m", month));
        Long batchId = jdbc.queryForObject("""
                INSERT INTO sales_history_batch (period_year, period_month, file_name, line_count, total_units,
                                                 created_at, created_by)
                VALUES (:y, :m, :file, :lines, :units, NOW(), :by)
                RETURNING id
                """, new MapSqlParameterSource("y", year).addValue("m", month)
                .addValue("file", fileName == null ? null : fileName.substring(0, Math.min(255, fileName.length())))
                .addValue("lines", lines.size()).addValue("units", totalUnits)
                .addValue("by", securityUtil.getCurrentUserId()), Long.class);
        SqlParameterSource[] batch = lines.stream()
                .map(l -> new MapSqlParameterSource("batch", batchId)
                        .addValue("product", l.productId())
                        .addValue("color", l.colorId())
                        .addValue("size", l.size())
                        .addValue("qty", l.quantity()))
                .toArray(SqlParameterSource[]::new);
        jdbc.batchUpdate("""
                INSERT INTO sales_history_line (batch_id, product_id, color_id, size_key, quantity)
                VALUES (:batch, :product, :color, :size, :qty)
                """, batch);
    }

    private Long existingBatchId(int year, int month) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM sales_history_batch WHERE period_year = :y AND period_month = :m",
                new MapSqlParameterSource("y", year).addValue("m", month), Long.class);
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ------------------------------------------------------------------------------------------------
    // Lectura
    // ------------------------------------------------------------------------------------------------

    private record Header(int rowIndex, Integer code, Integer product, Integer color, Integer size, Integer qty) {
    }

    /** {@code productAlias}/{@code colorAlias}: clave del archivo → id del sistema; 0 = omitir. */
    private record Catalog(Map<String, ProductEntity> byCode, Map<String, ProductEntity> byName,
                           Map<String, ColorEntity> colorByName, Map<Long, ProductEntity> productById,
                           Map<Long, ColorEntity> colorById, Map<String, Long> productAlias,
                           Map<String, Long> colorAlias) {

        List<Option> productOptions() {
            return productById.values().stream()
                    .filter(p -> !ProductCinchoType.isPackagingProductCode(p.getCode()) && !isInactive(p))
                    .sorted(Comparator.comparing(p -> Objects.toString(p.getCode(), "")))
                    .map(p -> new Option(p.getId(), p.getCode(), p.getName()))
                    .toList();
        }

        List<Option> colorOptions() {
            return colorById.values().stream()
                    .sorted(Comparator.comparing(c -> Objects.toString(c.getName(), "")))
                    .map(c -> new Option(c.getId(), null, c.getName()))
                    .toList();
        }
    }

    /** Filas que no cuadraron, agrupadas por cómo vienen escritas en el archivo. */
    private static final class Unmatched {
        final Map<String, int[]> products = new LinkedHashMap<>(); // clave → {filas, unidades}
        final Map<String, String[]> productText = new HashMap<>(); // clave → {código, nombre}
        final Map<String, int[]> colors = new LinkedHashMap<>();
        final Map<String, String> colorText = new HashMap<>();

        void product(String key, String code, String name, int quantity) {
            int[] count = products.computeIfAbsent(key, k -> new int[2]);
            count[0]++;
            count[1] += quantity;
            productText.putIfAbsent(key, new String[]{code, name});
        }

        void color(String key, String text, int quantity) {
            int[] count = colors.computeIfAbsent(key, k -> new int[2]);
            count[0]++;
            count[1] += quantity;
            colorText.putIfAbsent(key, text);
        }

        List<UnmatchedProduct> productList(Catalog catalog) {
            List<UnmatchedProduct> out = new ArrayList<>();
            products.forEach((key, count) -> {
                String[] text = productText.get(key);
                out.add(new UnmatchedProduct(key, text[0], text[1], count[0], count[1],
                        suggestProducts(text[0], text[1], catalog)));
            });
            return out;
        }

        List<UnmatchedColor> colorList(Catalog catalog) {
            List<UnmatchedColor> out = new ArrayList<>();
            colors.forEach((key, count) -> out.add(new UnmatchedColor(key, colorText.get(key), count[0], count[1],
                    suggestColors(colorText.get(key), catalog))));
            return out;
        }
    }

    private record Scored(Option option, double score) {
    }

    /** Los productos más parecidos por nombre; pesa más si el código del archivo aparece en el código o el nombre. */
    static List<Option> suggestProducts(String code, String name, Catalog catalog) {
        String docCode = NameSimilarity.normalize(code);
        boolean hasCode = !docCode.isEmpty() && !docCode.equals(NO_CODE);
        List<Scored> scored = new ArrayList<>();
        for (ProductEntity p : catalog.productById().values()) {
            if (ProductCinchoType.isPackagingProductCode(p.getCode()) || isInactive(p)) {
                continue;
            }
            double score = NameSimilarity.score(name, p.getName());
            if (hasCode) {
                String productCode = NameSimilarity.normalize(p.getCode());
                String productName = " " + NameSimilarity.normalize(p.getName()) + " ";
                if (productName.contains(" " + docCode + " ")) {
                    score = Math.max(score, 0.9);
                } else if (productCode.startsWith(docCode)) {
                    score = Math.max(score, 0.85);
                }
            }
            if (score >= MIN_SUGGESTION_SCORE) {
                scored.add(new Scored(new Option(p.getId(), p.getCode(), p.getName()), score));
            }
        }
        return top(scored);
    }

    static List<Option> suggestColors(String text, Catalog catalog) {
        String doc = NameSimilarity.normalize(text);
        List<Scored> scored = new ArrayList<>();
        for (ColorEntity c : catalog.colorById().values()) {
            String name = NameSimilarity.normalize(c.getName());
            double score = NameSimilarity.score(text, c.getName());
            // «Ne» → NEGRO: un texto cortado sugiere los colores que empiezan igual, primero el más corto.
            if (doc.length() >= 2 && name.startsWith(doc)) {
                score = Math.max(score, 0.8 - name.length() / 1000.0);
            }
            if (score >= MIN_SUGGESTION_SCORE) {
                scored.add(new Scored(new Option(c.getId(), null, c.getName()), score));
            }
        }
        return top(scored);
    }

    private static List<Option> top(List<Scored> scored) {
        scored.sort(Comparator.comparingDouble(Scored::score).reversed()
                .thenComparing(s -> Objects.toString(s.option().name(), "")));
        return scored.stream().limit(MAX_SUGGESTIONS).map(Scored::option).toList();
    }

    private static Corrections parseCorrections(String json) throws BusinessException {
        if (json == null || json.isBlank()) {
            return Corrections.empty();
        }
        try {
            Map<String, Map<String, Long>> raw = MAPPER.readValue(json, new TypeReference<>() {});
            return new Corrections(raw.getOrDefault("products", Map.of()), raw.getOrDefault("colors", Map.of()));
        } catch (Exception e) {
            throw new BusinessException("Las correcciones no se pudieron leer. Vuelve a subir el archivo.");
        }
    }

    /** Guarda lo elegido en esta revisión (no los «omitir») para reconocerlo solo en los próximos archivos. */
    private void saveAliases(Corrections corrections, Catalog catalog) {
        List<SqlParameterSource> rows = new ArrayList<>();
        corrections.products().forEach((key, id) -> {
            if (id != null && id > 0 && catalog.productById().containsKey(id)) {
                rows.add(aliasRow(KIND_PRODUCT, key, id));
            }
        });
        corrections.colors().forEach((key, id) -> {
            if (id != null && id > 0 && catalog.colorById().containsKey(id)) {
                rows.add(aliasRow(KIND_COLOR, key, id));
            }
        });
        if (rows.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO sales_history_alias (kind, source_key, target_id, created_at, created_by)
                VALUES (:kind, :key, :target, NOW(), :by)
                ON CONFLICT (kind, source_key) DO UPDATE SET target_id = EXCLUDED.target_id,
                                                             created_at = NOW(), created_by = EXCLUDED.created_by
                """, rows.toArray(SqlParameterSource[]::new));
    }

    private SqlParameterSource aliasRow(String kind, String key, Long target) {
        return new MapSqlParameterSource("kind", kind)
                .addValue("key", key.substring(0, Math.min(300, key.length())))
                .addValue("target", target)
                .addValue("by", securityUtil.getCurrentUserId());
    }

    private Catalog loadCatalog(Corrections corrections) {
        Map<String, ProductEntity> byCode = new HashMap<>();
        Map<String, ProductEntity> byName = new HashMap<>();
        Map<Long, ProductEntity> productById = new LinkedHashMap<>();
        Map<Long, ColorEntity> colorById = new LinkedHashMap<>();
        for (ProductEntity p : productRepository.findAll()) {
            productById.put(p.getId(), p);
            if (p.getCode() != null) {
                byCode.putIfAbsent(key(p.getCode()), p);
            }
            if (p.getName() != null) {
                // Con nombres repetidos gana el producto activo.
                byName.merge(key(p.getName()), p, (a, b) -> isInactive(a) && !isInactive(b) ? b : a);
            }
        }
        Map<String, ColorEntity> colors = new HashMap<>();
        for (ColorEntity c : colorRepository.findAll()) {
            colorById.put(c.getId(), c);
            if (c.getName() != null) {
                colors.putIfAbsent(key(c.getName()), c);
            }
        }
        // Equivalencias guardadas, y encima lo que la persona eligió en esta revisión.
        Map<String, Long> productAlias = new HashMap<>();
        Map<String, Long> colorAlias = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT kind, source_key, target_id FROM sales_history_alias", new MapSqlParameterSource())) {
            Long target = ((Number) row.get("target_id")).longValue();
            if (KIND_PRODUCT.equals(row.get("kind"))) {
                productAlias.put((String) row.get("source_key"), target);
            } else {
                colorAlias.put((String) row.get("source_key"), target);
            }
        }
        corrections.products().forEach((k, v) -> {
            if (v != null) {
                productAlias.put(k, v);
            }
        });
        corrections.colors().forEach((k, v) -> {
            if (v != null) {
                colorAlias.put(k, v);
            }
        });
        return new Catalog(byCode, byName, colors, productById, colorById, productAlias, colorAlias);
    }

    private static boolean isInactive(ProductEntity p) {
        String status = p.getStatus() == null ? "" : p.getStatus().trim().toUpperCase();
        return status.equals("INACTIVE") || status.equals("INACTIVO");
    }

    private static Header findHeader(Sheet sheet) {
        int last = Math.min(sheet.getLastRowNum(), sheet.getFirstRowNum() + HEADER_SEARCH_ROWS);
        for (int r = sheet.getFirstRowNum(); r <= last; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            Map<String, Integer> cols = ExcelCells.headerColumns(row);
            Integer qty = first(cols, QTY_ALIASES);
            Integer code = first(cols, CODE_ALIASES);
            Integer product = first(cols, PRODUCT_ALIASES);
            if (qty != null && (code != null || product != null)) {
                return new Header(r, code, product, first(cols, COLOR_ALIASES), first(cols, SIZE_ALIASES), qty);
            }
        }
        return null;
    }

    private static Integer first(Map<String, Integer> cols, List<String> aliases) {
        for (String alias : aliases) {
            Integer index = cols.get(alias);
            if (index != null) {
                return index;
            }
        }
        return null;
    }

    private void readRow(String sheetName, Row row, Header header, Catalog catalog, Map<String, Line> lines,
                         List<Issue> issues, int[] counters, Unmatched unmatched) {
        String code = text(row, header.code());
        String name = text(row, header.product());
        String colorText = text(row, header.color());
        String sizeText = text(row, header.size());
        Cell qtyCell = header.qty() == null ? null : row.getCell(header.qty());
        if (code.isEmpty() && name.isEmpty()) {
            return;
        }
        String label = (code + " " + name + " " + colorText + " " + sizeText).trim().replaceAll("\\s+", " ");
        String firstText = key(code.isEmpty() ? name : code);
        if (firstText.startsWith("TOTAL") || firstText.startsWith("SUBTOTAL")) {
            return;
        }
        counters[0]++;
        int rowNumber = row.getRowNum() + 1;
        if (ExcelCells.isBlank(qtyCell)) {
            counters[1]++;
            return; // sin cantidad: no se vendió, no es un error
        }
        int quantity;
        try {
            BigDecimal value = ExcelCells.parseAmount(qtyCell);
            quantity = value.setScale(0, RoundingMode.HALF_UP).intValueExact();
        } catch (RuntimeException e) {
            counters[1]++;
            issues.add(new Issue(sheetName, rowNumber, label, "La cantidad no es un número."));
            return;
        }
        if (quantity <= 0) {
            counters[1]++;
            return;
        }
        ProductEntity product = code.isEmpty() ? null : catalog.byCode().get(key(code));
        if (product == null && !name.isEmpty()) {
            product = catalog.byName().get(key(name));
        }
        String productKey = productKey(code, name);
        boolean skip = false;
        if (product == null) {
            Long alias = catalog.productAlias().get(productKey);
            if (alias != null && alias == 0L) {
                skip = true; // la persona eligió omitir este producto
            } else if (alias != null) {
                product = catalog.productById().get(alias);
            }
            if (product == null && !skip) {
                unmatched.product(productKey, code, name, quantity);
            }
        }
        if (product != null && ProductCinchoType.isPackagingProductCode(product.getCode())) {
            counters[1]++;
            return; // empaques: no se producen
        }
        ColorEntity color = null;
        boolean colorMissing = false;
        if (!colorText.isEmpty()) {
            color = catalog.colorByName().get(key(colorText));
            if (color == null) {
                Long alias = catalog.colorAlias().get(key(colorText));
                if (alias != null && alias == 0L) {
                    skip = true;
                } else if (alias != null) {
                    color = catalog.colorById().get(alias);
                }
                if (color == null && !skip) {
                    colorMissing = true;
                    unmatched.color(key(colorText), colorText, quantity);
                }
            }
        }
        if (skip || product == null || colorMissing) {
            counters[1]++;
            return;
        }
        String size = sizeText.toUpperCase();
        if (size.length() > 20) {
            counters[1]++;
            issues.add(new Issue(sheetName, rowNumber, label, "La talla es demasiado larga."));
            return;
        }
        Long colorId = color == null ? null : color.getId();
        String lineKey = product.getId() + "|" + (colorId == null ? "" : colorId) + "|" + size;
        Line previous = lines.get(lineKey);
        lines.put(lineKey, new Line(product.getId(), product.getCode(), product.getName(), colorId,
                color == null ? null : color.getName(), size, quantity + (previous == null ? 0 : previous.quantity())));
    }

    private static String text(Row row, Integer column) {
        return column == null ? "" : ExcelCells.text(row.getCell(column));
    }

    /** Cómo viene escrito un producto en el archivo: código (si trae uno de verdad) y nombre. */
    static String productKey(String code, String name) {
        String normalizedCode = key(code);
        return (NO_CODE.equals(normalizedCode) ? "" : normalizedCode) + "|" + key(name);
    }

    private static String key(String value) {
        return ExcelCells.normalize(value).replaceAll("\\s+", " ").toUpperCase();
    }
}
