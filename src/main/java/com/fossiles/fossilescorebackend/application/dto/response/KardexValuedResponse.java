package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Kardex valorizado (materiales y producto terminado): una página de movimientos con su costo unitario, el valor
 * de cada entrada o salida y el saldo valorizado, más los totales de todo lo filtrado. Todo sale del SQL.
 */
public final class KardexValuedResponse {

    private KardexValuedResponse() {
    }

    /** De dónde sale el costo de una fila. */
    public static final String COST_VERSION = "VERSION";
    public static final String COST_MATERIAL = "MATERIAL";
    public static final String COST_PACKAGING = "PACKAGING";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Page {
        private List<Row> content;
        private long totalElements;
        private int totalPages;
        private int number;
        private int size;
        private Summary summary;
        /** Tipos presentes en la consulta (sin los filtros de tipo, dirección, fecha ni texto). */
        private List<TypeCount> types;
        /** Movimientos por dirección (IN, OUT, ADJUST), con la misma base que {@code types}. */
        private Map<String, Long> directionCounts;
        /** false: el usuario no tiene permiso para ver costos de producto; los valores vienen vacíos. */
        private boolean costsVisible;
        /** Cómo se calculó el costo, en una frase para mostrar. */
        private String costNote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Row {
        private Long id;
        private Long itemId;
        private String itemCode;
        private String itemName;
        private String uomCode;
        private String uomName;
        private Long locationId;
        private String locationCode;
        private String locationName;
        private Long colorId;
        private String colorName;
        private String sizeLabel;
        private String movementType;
        /** IN, OUT o ADJUST. */
        private String direction;
        private BigDecimal quantity;
        private BigDecimal quantityBefore;
        private BigDecimal quantityAfter;
        private String referenceType;
        private Long referenceId;
        private String referenceNumber;
        private String description;
        private LocalDateTime movementDate;
        /** Limpieza que archivó el movimiento (null = kardex activo). */
        private String archiveReference;
        /** Costo unitario con que se valora la fila; null = sin costo. */
        private BigDecimal unitCost;
        /** |cantidad| × costo unitario. */
        private BigDecimal movementValue;
        /** Saldo después × costo unitario. */
        private BigDecimal balanceValue;
        /** VERSION, MATERIAL, PACKAGING o null (sin costo). */
        private String costSource;
        /** Fecha de la versión de costos usada (producto). */
        private LocalDate costFrom;
        /** El saldo anterior no sigue al saldo del movimiento previo, o antes + cantidad ≠ después. */
        private boolean balanceBreak;
        /** Saldo con que terminó el movimiento previo de la misma serie (para explicar el descuadre). */
        private BigDecimal previousBalance;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Summary {
        private long count;
        private BigDecimal totalIn;
        private BigDecimal totalOut;
        private BigDecimal valueIn;
        private BigDecimal valueOut;
        private LocalDateTime from;
        private LocalDateTime to;
        /** Series (ítem + ubicación + color) con movimientos en el rango de fechas. */
        private long series;
        /** Suma del saldo anterior al primer movimiento del rango, por serie. */
        private BigDecimal opening;
        private BigDecimal openingValue;
        /** Suma del saldo que dejó el último movimiento del rango, por serie. */
        private BigDecimal closing;
        private BigDecimal closingValue;
        /** Series con saldo final distinto de 0 que no tienen costo. */
        private long closingWithoutCost;
        /** Movimientos filtrados (con cantidad) sin costo. */
        private long withoutCost;
        /** Movimientos del kardex activo cuyo saldo no cuadra. */
        private long balanceBreaks;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TypeCount {
        private String type;
        private String direction;
        private long count;
    }
}
