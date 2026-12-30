package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.SalesHistoryImportService.ImportResult;
import com.fossiles.fossilescorebackend.application.service.SalesHistoryImportService.Line;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Lectura del Excel de ventas del mes con el formato que manda el cliente (título arriba, encabezado en la fila 5). */
class SalesHistoryImportServiceTest {

    private NamedParameterJdbcTemplate jdbc;
    private SalesHistoryImportService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        ProductRepository products = mock(ProductRepository.class);
        ColorRepository colors = mock(ColorRepository.class);
        when(products.findAll()).thenReturn(List.of(
                ProductEntity.builder().id(1L).code("AC-1").name("CANGURERA UNISEX").status("ACTIVE").build(),
                ProductEntity.builder().id(2L).code("BD-14").name("BOLSO TIFFANY").status("ACTIVE").build(),
                ProductEntity.builder().id(3L).code("SUM-1").name("BOLSA DE EMPAQUE").status("ACTIVE").build(),
                ProductEntity.builder().id(4L).code("MR-5").name("MARICONERA OLBAN").status("ACTIVE").build(),
                ProductEntity.builder().id(5L).code("B-99H").name("BILLETERA SLIDE CABALLERO").status("ACTIVE").build()));
        when(colors.findAll()).thenReturn(List.of(
                ColorEntity.builder().id(10L).name("CAFE").build(),
                ColorEntity.builder().id(11L).name("NEGRO").build(),
                ColorEntity.builder().id(12L).name("WHISKY/CAFE").build()));
        when(jdbc.queryForList(anyString(), any(SqlParameterSource.class), eq(Long.class))).thenReturn(List.of());
        service = new SalesHistoryImportService(jdbc, products, colors, mock(SecurityUtil.class));
    }

    private static byte[] clientFile() throws Exception {
        return workbook(new Object[][]{
                {"AC-1", "Cangurera Unisex", "Café", 1},
                {"AC-1", "Cangurera Unisex", "Café", 2},          // se suma con la anterior
                {"ac-1", "Cangurera Unisex", "Whisky/Café", 4},
                {"Pendiente", "Bolso Tiffany", "Negro", 3},       // sin código: se busca por nombre
                {"Pendiente", "Mochila Jade", "Negro", 2},        // no existe en el sistema
                {"B-99", "Billetera B-99", "Negro", 5},           // código desconocido
                {"AC-1", "Cangurera Unisex", "Ne", 2},            // color mal escrito
                {"AC-1", "Cangurera Unisex", "Negro", "muchas"},  // cantidad que no es número
                {"AC-1", "Cangurera Unisex", "Negro", 0},         // sin venta: se omite sin avisar
                {"SUM-1", "Bolsa de empaque", "", 40},            // empaque: no se produce
                {"Pendiente", "Mariconera Olvan", "Negro", 6},    // mal escrito: se sugiere MR-5
                {"Total", "", "", 59},
        });
    }

    @Test
    void readsTheClientLayoutAndSuggestsWhatItCannotMatch() throws Exception {
        ImportResult result = service.importFile(2026, 1, "Ventas_Enero_2026.xlsx", clientFile(), false);

        assertFalse(result.applied());
        assertEquals(10, result.totalUnits());
        assertEquals(List.of(
                new Line(1L, "AC-1", "CANGURERA UNISEX", 12L, "WHISKY/CAFE", "", 4),
                new Line(1L, "AC-1", "CANGURERA UNISEX", 10L, "CAFE", "", 3),
                new Line(2L, "BD-14", "BOLSO TIFFANY", 11L, "NEGRO", "", 3)), result.lines());
        assertEquals(List.of(13), result.issues().stream().map(i -> i.row()).toList());

        assertEquals(List.of("|MOCHILA JADE", "B-99|BILLETERA B-99", "|MARICONERA OLVAN"),
                result.unmatchedProducts().stream().map(u -> u.key()).toList());
        assertEquals(List.of("B-99H"),
                result.unmatchedProducts().get(1).suggestions().stream().map(o -> o.code()).toList());
        assertEquals("MR-5", result.unmatchedProducts().get(2).suggestions().get(0).code());
        assertEquals(6, result.unmatchedProducts().get(2).units());

        assertEquals(List.of("NE"), result.unmatchedColors().stream().map(u -> u.key()).toList());
        assertEquals("NEGRO", result.unmatchedColors().get(0).suggestions().get(0).name());
        assertFalse(result.products().isEmpty());
        verify(jdbc, never()).batchUpdate(anyString(), any(SqlParameterSource[].class));
    }

    @Test
    void appliesTheCorrectionsChosenInTheReview() throws Exception {
        String corrections = "{\"products\":{\"|MARICONERA OLVAN\":4,\"B-99|BILLETERA B-99\":5,\"|MOCHILA JADE\":0},"
                + "\"colors\":{\"NE\":11}}";

        ImportResult result = service.importFile(2026, 1, "Ventas_Enero_2026.xlsx", clientFile(), false, corrections);

        assertTrue(result.unmatchedProducts().isEmpty());
        assertTrue(result.unmatchedColors().isEmpty());
        assertEquals(23, result.totalUnits());
        assertTrue(result.lines().contains(new Line(4L, "MR-5", "MARICONERA OLBAN", 11L, "NEGRO", "", 6)));
        assertTrue(result.lines().contains(new Line(5L, "B-99H", "BILLETERA SLIDE CABALLERO", 11L, "NEGRO", "", 5)));
        assertTrue(result.lines().contains(new Line(1L, "AC-1", "CANGURERA UNISEX", 11L, "NEGRO", "", 2)));
    }

    @Test
    void rejectsAFileWithoutTheExpectedColumns() throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Row row = wb.createSheet("Hoja1").createRow(0);
            row.createCell(0).setCellValue("Kiosco");
            row.createCell(1).setCellValue("Monto");
            wb.write(out);
            assertThrows(BusinessException.class,
                    () -> service.importFile(2026, 1, "otro.xlsx", out.toByteArray(), false));
        }
    }

    /** Mismo acomodo que el archivo real: columna A vacía, título y fuente arriba, encabezado en la fila 5. */
    private static byte[] workbook(Object[][] rows) throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Consolidado");
            sheet.createRow(1).createCell(1).setCellValue("Ventas por código y color de enero de 2026");
            Row source = sheet.createRow(2);
            source.createCell(1).setCellValue("Consolidado");
            source.createCell(2).setCellValue("Fuente: DATO y existencias de kioscos");
            source.createCell(3).setCellValue("Total vendido");
            source.createCell(4).setCellValue(2377);
            Row header = sheet.createRow(4);
            String[] names = {"Código", "Producto", "Color", "Unidades"};
            for (int i = 0; i < names.length; i++) {
                header.createCell(i + 1).setCellValue(names[i]);
            }
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(5 + r);
                for (int c = 0; c < rows[r].length; c++) {
                    Object value = rows[r][c];
                    if (value instanceof Number n) {
                        row.createCell(c + 1).setCellValue(n.doubleValue());
                    } else {
                        row.createCell(c + 1).setCellValue(String.valueOf(value));
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }
}
