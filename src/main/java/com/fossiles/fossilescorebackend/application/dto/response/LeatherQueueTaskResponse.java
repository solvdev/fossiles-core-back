package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Tarea en la cola «Cuero por entregar» de Materiales, con los pies² que pide cada producto. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeatherQueueTaskResponse {
    private Long taskId;
    private String taskCode;
    private Long productionOrderId;
    private String productionOrderCode;
    private String orderType;
    private String customerName;
    private Integer desk;
    private LocalDate scheduledDate;
    private LocalDate deliveryDate;
    /** Fecha prevista de troquel más próxima de sus productos (lo que corre prisa). */
    private LocalDate dieCutPlannedDate;
    private String status;
    private List<Item> items;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Item {
        private Long taskItemId;
        private String productCode;
        private String productName;
        private String colorName;
        private Integer quantity;
        private Boolean dieCutReady;
        /** PENDIENTE, ENTREGADO, SIN_RECETA, NO_LLEVA o CUBIERTO_OP. */
        private String leatherStatus;
        private Long materialId;
        private String materialName;
        private BigDecimal ft2PerUnit;
        /** Pies² exactos de la receta para la cantidad del producto en esta tarea. */
        private BigDecimal ft2Total;
        /** Ya entregado: pies² que salieron y el vale. */
        private BigDecimal deliveredFt2;
        private String requisitionCode;
        private String note;
    }

    /** Stock del kardex de cuero, para el semáforo y para elegir cuero a mano en productos sin receta. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Stock {
        private Long materialId;
        private String materialName;
        private String materialSku;
        private BigDecimal availableFt2;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Queue {
        private boolean materialsOwnsLeather;
        private boolean canDeliver;
        private List<LeatherQueueTaskResponse> tasks;
        private List<Stock> stock;
    }
}
