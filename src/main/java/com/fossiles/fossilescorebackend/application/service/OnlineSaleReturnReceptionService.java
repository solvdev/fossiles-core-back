package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleReturnReceptionRequest;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSalePendingReturnResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleReturnEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleReturnLineEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ReturnInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleReturnLineRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleReturnRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ReturnInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Recepción física de lo que devuelve el cliente en un CAMBIO de venta en línea. Es el único lugar que
 * ingresa ese producto a inventario: registrar el cambio, producirlo o despacharlo no lo mueve.
 */
@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class OnlineSaleReturnReceptionService {

    public static final String REF_EXCHANGE_RETURN = "ONLINE_SALE_EXCHANGE_RETURN";

    private final OnlineSaleReturnRepository returnRepository;
    private final OnlineSaleReturnLineRepository lineRepository;
    private final ReturnInventoryRepository returnInventoryRepository;
    private final OnlineSaleRepository saleRepository;
    private final OnlineSaleItemRepository itemRepository;
    private final ProductInventoryService productInventoryService;
    private final OnlineSaleReturnsWarehouseLocator returnsWarehouseLocator;
    private final SecurityUtil securityUtil;

    /** Cambios registrados cuyo producto no ha llegado, del más viejo al más nuevo. */
    @Transactional(readOnly = true)
    public List<OnlineSalePendingReturnResponse> listPending() {
        List<OnlineSaleReturnEntity> headers =
                returnRepository.findByReceptionStatusOrderByIdAsc(OnlineSaleReturnEntity.RECEPTION_PENDING);
        if (headers.isEmpty()) {
            return List.of();
        }
        Map<Long, List<OnlineSaleReturnLineEntity>> linesByReturn = lineRepository
                .findByReturnIdInOrderByIdAsc(headers.stream().map(OnlineSaleReturnEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(OnlineSaleReturnLineEntity::getReturnId));
        Map<Long, OnlineSaleEntity> sales = saleRepository
                .findAllById(headers.stream().map(OnlineSaleReturnEntity::getOnlineSaleId).distinct().toList()).stream()
                .collect(Collectors.toMap(OnlineSaleEntity::getId, Function.identity()));
        Map<String, String> exchangeStatus = new HashMap<>();
        saleRepository.findByShipmentNumberIn(headers.stream().map(OnlineSaleReturnEntity::getExchangeShipmentNumber)
                        .filter(Objects::nonNull).distinct().toList())
                .forEach(s -> exchangeStatus.put(s.getShipmentNumber(), s.getStatus()));

        return headers.stream().map(h -> {
            OnlineSaleEntity sale = sales.get(h.getOnlineSaleId());
            return OnlineSalePendingReturnResponse.builder()
                    .returnId(h.getId())
                    .onlineSaleId(h.getOnlineSaleId())
                    .saleNumber(sale != null ? sale.getSaleNumber() : null)
                    .relatedShipmentNumber(h.getRelatedShipmentNumber())
                    .exchangeShipmentNumber(h.getExchangeShipmentNumber())
                    .exchangeStatus(exchangeStatus.get(h.getExchangeShipmentNumber()))
                    .customerName(sale != null ? sale.getCustomerName() : null)
                    .phone(sale != null ? sale.getPhone() : null)
                    .returnReason(h.getReturnReason())
                    .createdAt(h.getCreatedAt())
                    .lines(linesByReturn.getOrDefault(h.getId(), List.of()).stream()
                            .map(l -> OnlineSalePendingReturnResponse.Line.builder()
                                    .lineId(l.getId())
                                    .productCode(l.getProductCode())
                                    .productName(l.getProductName())
                                    .colorName(l.getColorName())
                                    .size(l.getSize())
                                    .quantity(quantity(l.getQuantity()))
                                    .received(receivedUnits(l))
                                    .pending(pendingUnits(l))
                                    .build())
                            .toList())
                    .build();
        }).toList();
    }

    /**
     * Ingresa lo que llegó: lo bueno a Devoluciones, lo dañado a Devoluciones no aptas. Se puede recibir en
     * partes; el cambio sigue PENDIENTE hasta que llega todo o se cierra con {@link #closeNotReceived}.
     */
    public void receive(Long returnId, OnlineSaleReturnReceptionRequest req)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleReturnEntity header = lockPending(returnId);
        if (req == null || req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException("Indique qué unidades llegaron.");
        }
        Map<Long, OnlineSaleReturnLineEntity> lines = lineRepository.findByReturnIdOrderByIdAsc(returnId).stream()
                .collect(Collectors.toMap(OnlineSaleReturnLineEntity::getId, Function.identity()));

        Set<Long> seen = new HashSet<>();
        List<Arrival> arrivals = new ArrayList<>();
        for (OnlineSaleReturnReceptionRequest.Line l : req.getLines()) {
            OnlineSaleReturnLineEntity line = lines.get(l.getLineId());
            if (line == null || !seen.add(l.getLineId())) {
                throw new BusinessException("Una de las líneas no pertenece a este cambio o está repetida.");
            }
            int good = units(l.getGoodQuantity());
            int damaged = units(l.getDamagedQuantity());
            if (good < 0 || damaged < 0) {
                throw new BusinessException("Las cantidades recibidas no pueden ser negativas.");
            }
            if ((long) good + damaged > pendingUnits(line)) {
                throw new BusinessException("De " + label(line) + " solo falta recibir " + pendingUnits(line) + ".");
            }
            if (good + damaged > 0) {
                arrivals.add(new Arrival(line, good, damaged));
            }
        }
        if (arrivals.isEmpty()) {
            throw new BusinessException("Indique qué unidades llegaron.");
        }
        registerArrivals(header, arrivals, lines.values(), req.getNotes());
    }

    /** Todo el producto de un cambio recién registrado ya estaba en bodega. */
    public void receiveAll(Long returnId, String condition) throws ResourceNotFoundException, BusinessException {
        OnlineSaleReturnEntity header = lockPending(returnId);
        boolean sellable = condition == null || condition.isBlank() || "BUENO".equalsIgnoreCase(condition.trim());
        List<OnlineSaleReturnLineEntity> lines = lineRepository.findByReturnIdOrderByIdAsc(returnId);
        List<Arrival> arrivals = lines.stream()
                .filter(l -> pendingUnits(l) > 0)
                .map(l -> new Arrival(l, sellable ? pendingUnits(l) : 0, sellable ? 0 : pendingUnits(l)))
                .toList();
        registerArrivals(header, arrivals, lines, null);
    }

    /** Lo que falta ya no va a llegar: el cambio sale de pendientes sin mover inventario. */
    public void closeNotReceived(Long returnId, String reason) throws ResourceNotFoundException, BusinessException {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("Indique por qué no llegará el producto.");
        }
        OnlineSaleReturnEntity header = lockPending(returnId);
        header.setReceptionStatus(OnlineSaleReturnEntity.RECEPTION_NOT_RECEIVED);
        header.setReceivedAt(GuatemalaDateTime.now());
        header.setReceivedBy(securityUtil.getCurrentUserId());
        addNote(header, "No llegó: " + reason.trim());
        returnRepository.save(header);
    }

    /**
     * El producto no había llegado (o se contó mal): saca de inventario lo que se ingresó y deja el cambio
     * por recibir. Sirve también para los cambios anteriores, que entraron solos al registrarse.
     */
    public void undoReception(Long returnId, String reason) throws ResourceNotFoundException, BusinessException {
        OnlineSaleReturnEntity header = lock(returnId);
        if (!isExchange(header)) {
            throw new BusinessException("Solo se puede dejar por recibir un CAMBIO; este documento es una devolución.");
        }
        List<OnlineSaleReturnLineEntity> lines = lineRepository.findByReturnIdOrderByIdAsc(returnId);
        int credited = lines.stream().mapToInt(l -> creditedUnits(header, l)).sum();
        if (credited == 0 && OnlineSaleReturnEntity.RECEPTION_PENDING.equals(header.getReceptionStatus())) {
            throw new BusinessException("Este cambio ya está por recibir.");
        }
        assertStillWithCustomer(header, lines);

        OnlineSaleEntity sale = findSale(header);
        if (credited > 0) {
            takeOutOfInventory(header, sale, lines);
        }
        for (OnlineSaleReturnLineEntity line : lines) {
            int damaged = units(line.getReceivedDamagedQuantity());
            int good = creditedUnits(header, line) - damaged;
            // En negativo: el historial de líneas ingresadas conserva la entrada y muestra su corrección.
            saveHistory(header, line, -good, "BUENO", true);
            saveHistory(header, line, -damaged, "DAÑADO", true);
        }
        for (OnlineSaleReturnLineEntity line : lines) {
            line.setReceivedQuantity(0);
            line.setReceivedDamagedQuantity(0);
            lineRepository.save(line);
        }
        header.setReceptionStatus(OnlineSaleReturnEntity.RECEPTION_PENDING);
        header.setItemCondition(OnlineSaleReturnEntity.CONDITION_UNCHECKED);
        header.setReceivedAt(null);
        header.setReceivedBy(null);
        addNote(header, "Vuelve a pendiente" + (reason != null && !reason.isBlank() ? ": " + reason.trim() : ""));
        returnRepository.save(header);
    }

    /**
     * Unidades de la línea que ya no cuentan como «del cliente»: lo recibido y lo que está por recibir. Lo que
     * se cerró como no recibido sigue con el cliente y puede cambiarse o devolverse después.
     */
    static int committedUnits(OnlineSaleReturnEntity header, OnlineSaleReturnLineEntity line) {
        if (header != null && OnlineSaleReturnEntity.RECEPTION_NOT_RECEIVED.equals(header.getReceptionStatus())) {
            return receivedUnits(line);
        }
        return quantity(line.getQuantity());
    }

    // ─── Internos ───────────────────────────────────────────────────

    private record Arrival(OnlineSaleReturnLineEntity line, int good, int damaged) {}

    private void registerArrivals(
            OnlineSaleReturnEntity header,
            List<Arrival> arrivals,
            Iterable<OnlineSaleReturnLineEntity> allLines,
            String notes) throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = findSale(header);
        LocationEntity returns = returnsWarehouseLocator.find()
                .orElseThrow(() -> new BusinessException(
                        "No está configurada la ubicación de inventario de devoluciones "
                                + "(active un tipo DEVOLUCION / BODEGA_DEVOLUCIONES en inventory_location_type "
                                + "y cree la ubicación con el mismo código)."));
        for (Arrival a : arrivals) {
            OnlineSaleReturnLineEntity line = a.line();
            int good = units(line.getReceivedQuantity()) + a.good();
            int damaged = units(line.getReceivedDamagedQuantity()) + a.damaged();
            if (a.good() > 0) {
                credit(header, sale, line, returns.getId(), good, "recibido en bodega");
                saveHistory(header, line, a.good(), "BUENO", false);
            }
            if (a.damaged() > 0) {
                credit(header, sale, line, productInventoryService.getOrCreateNonSellableReturnsLocation().getId(),
                        damaged, "recibido dañado o usado");
                saveHistory(header, line, a.damaged(), "DAÑADO", false);
            }
            line.setReceivedQuantity(good);
            line.setReceivedDamagedQuantity(damaged);
            lineRepository.save(line);
        }
        boolean complete = true;
        boolean anyDamaged = false;
        for (OnlineSaleReturnLineEntity l : allLines) {
            complete &= pendingUnits(l) == 0;
            anyDamaged |= units(l.getReceivedDamagedQuantity()) > 0;
        }
        header.setReceptionStatus(complete
                ? OnlineSaleReturnEntity.RECEPTION_RECEIVED : OnlineSaleReturnEntity.RECEPTION_PENDING);
        header.setItemCondition(anyDamaged ? "DAÑADO" : "BUENO");
        header.setReceivedAt(GuatemalaDateTime.now());
        header.setReceivedBy(securityUtil.getCurrentUserId());
        addNote(header, notes);
        returnRepository.save(header);
    }

    /**
     * {@code total} es lo acumulado de la línea en esa bodega: la entrada solo suma la diferencia con lo que ya
     * entró. La línea del documento (y no la de la venta) identifica el movimiento, porque una misma línea
     * vendida puede cambiarse por dos artículos distintos.
     */
    private void credit(OnlineSaleReturnEntity header, OnlineSaleEntity sale, OnlineSaleReturnLineEntity line,
                        Long locationId, int total, String detail) throws BusinessException {
        if (line.getProductId() == null) {
            return;
        }
        productInventoryService.creditReturnsWithReturnMovement(
                line.getProductId(), locationId, line.getColorId(), BigDecimal.valueOf(total), line.getSize(),
                REF_EXCHANGE_RETURN, header.getId(), sale.getSaleNumber(),
                "Cambio venta online #" + saleRef(sale) + " · " + detail, line.getId());
    }

    private void takeOutOfInventory(
            OnlineSaleReturnEntity header, OnlineSaleEntity sale, List<OnlineSaleReturnLineEntity> lines)
            throws BusinessException {
        BigDecimal reversed;
        try {
            reversed = productInventoryService.reverseReturnEntries(REF_EXCHANGE_RETURN, header.getId(),
                    "Cambio venta online #" + saleRef(sale) + " · el producto no ha llegado, se saca de bodega");
        } catch (BusinessException e) {
            throw new BusinessException("La pieza ya no está en la bodega donde entró (salió en otro envío), "
                    + "así que no se puede dejar por recibir. Corrija con un conteo de bodega. Detalle: " + e.getMessage());
        }
        int expected = lines.stream().filter(l -> l.getProductId() != null)
                .mapToInt(l -> creditedUnits(header, l)).sum();
        if (reversed.compareTo(BigDecimal.valueOf(expected)) != 0) {
            throw new BusinessException("El inventario de este cambio no coincide con el documento (entraron "
                    + reversed.stripTrailingZeros().toPlainString() + " y el documento dice " + expected
                    + "). Corrija con un conteo de bodega.");
        }
    }

    private void saveHistory(
            OnlineSaleReturnEntity header, OnlineSaleReturnLineEntity line, int units, String condition, boolean undone) {
        if (units == 0) {
            return;
        }
        String reason = header.getReturnReason() != null ? header.getReturnReason() : "CAMBIO";
        // Empieza con CAMBIO en ambos casos: el historial filtra los cambios por ese prefijo.
        String text = undone ? "CAMBIO · RECEPCIÓN DESHECHA · " + reason : reason;
        returnInventoryRepository.save(ReturnInventoryEntity.builder()
                .onlineSaleId(header.getOnlineSaleId())
                .productId(line.getProductId())
                .productCode(line.getProductCode())
                .productName(line.getProductName())
                .colorId(line.getColorId())
                .colorName(line.getColorName())
                .size(line.getSize())
                .quantity(units)
                .unitPrice(line.getUnitPrice())
                .returnDate(GuatemalaDateTime.today())
                .returnReason(text.length() <= 500 ? text : text.substring(0, 500))
                .itemCondition(condition)
                .createdBy(securityUtil.getCurrentUserId())
                .build());
    }

    /** Reabrir un cambio cerrado sin recibir no debe contar dos veces lo que luego se cambió o devolvió. */
    private void assertStillWithCustomer(OnlineSaleReturnEntity header, List<OnlineSaleReturnLineEntity> lines)
            throws ResourceNotFoundException, BusinessException {
        if (!OnlineSaleReturnEntity.RECEPTION_NOT_RECEIVED.equals(header.getReceptionStatus())) {
            return;
        }
        Long saleId = header.getOnlineSaleId();
        Map<String, Integer> sold = new HashMap<>();
        for (OnlineSaleItemEntity it : itemRepository.findByOnlineSaleIdOrderByIdAsc(saleId)) {
            sold.merge(key(it.getProductId(), it.getColorId(), it.getSize()), quantity(it.getQuantity()), Integer::sum);
        }
        if (sold.isEmpty()) {
            OnlineSaleEntity sale = findSale(header);
            sold.put(key(sale.getProductId(), sale.getColorId(), sale.getSize()), quantity(sale.getQuantity()));
        }
        Map<Long, OnlineSaleReturnEntity> headers = returnRepository
                .findByOnlineSaleIdInOrderByIdAsc(List.of(saleId)).stream()
                .collect(Collectors.toMap(OnlineSaleReturnEntity::getId, Function.identity()));
        Map<String, Integer> used = new HashMap<>();
        for (OnlineSaleReturnLineEntity l : lineRepository.findByOnlineSaleId(saleId)) {
            int units = Objects.equals(l.getReturnId(), header.getId())
                    ? quantity(l.getQuantity()) : committedUnits(headers.get(l.getReturnId()), l);
            used.merge(key(l.getProductId(), l.getColorId(), l.getSize()), units, Integer::sum);
        }
        for (OnlineSaleReturnLineEntity l : lines) {
            String k = key(l.getProductId(), l.getColorId(), l.getSize());
            if (used.getOrDefault(k, 0) > sold.getOrDefault(k, 0)) {
                throw new BusinessException("No se puede reabrir: " + label(l)
                        + " ya se registró en otro cambio o devolución de esta venta.");
            }
        }
    }

    private OnlineSaleEntity findSale(OnlineSaleReturnEntity header) throws ResourceNotFoundException {
        return saleRepository.findById(header.getOnlineSaleId())
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", header.getOnlineSaleId()));
    }

    private OnlineSaleReturnEntity lock(Long returnId) throws ResourceNotFoundException {
        return returnRepository.findByIdForUpdate(returnId)
                .orElseThrow(() -> new ResourceNotFoundException("Return", returnId));
    }

    private OnlineSaleReturnEntity lockPending(Long returnId) throws ResourceNotFoundException, BusinessException {
        OnlineSaleReturnEntity header = lock(returnId);
        if (!OnlineSaleReturnEntity.RECEPTION_PENDING.equals(header.getReceptionStatus())) {
            throw new BusinessException("Este cambio ya no está por recibir. Actualice la pantalla.");
        }
        return header;
    }

    private static boolean isExchange(OnlineSaleReturnEntity header) {
        return header.getExchangeShipmentNumber() != null
                || (header.getReturnReason() != null
                        && header.getReturnReason().trim().toUpperCase(Locale.ROOT).startsWith("CAMBIO"));
    }

    /** Unidades que el documento ingresó a inventario; los anteriores a la recepción física entraron completos. */
    private static int creditedUnits(OnlineSaleReturnEntity header, OnlineSaleReturnLineEntity line) {
        if (line.getReceivedQuantity() == null && line.getReceivedDamagedQuantity() == null
                && OnlineSaleReturnEntity.RECEPTION_RECEIVED.equals(header.getReceptionStatus())) {
            return quantity(line.getQuantity());
        }
        return receivedUnits(line);
    }

    private static int receivedUnits(OnlineSaleReturnLineEntity line) {
        return units(line.getReceivedQuantity()) + units(line.getReceivedDamagedQuantity());
    }

    private static int pendingUnits(OnlineSaleReturnLineEntity line) {
        return Math.max(0, quantity(line.getQuantity()) - receivedUnits(line));
    }

    /** Cantidad de una línea vendida o devuelta: vacía vale 1, como en la venta. */
    private static int quantity(Integer q) {
        return q == null ? 1 : Math.max(q, 0);
    }

    private static int units(Integer q) {
        return q == null ? 0 : q;
    }

    private static String key(Long productId, Long colorId, String size) {
        return productId + ":" + colorId + ":" + (size == null ? "" : size.trim().toUpperCase(Locale.ROOT));
    }

    private static String label(OnlineSaleReturnLineEntity line) {
        return line.getProductCode() != null ? line.getProductCode() : "la línea " + line.getId();
    }

    private static String saleRef(OnlineSaleEntity sale) {
        return sale.getSaleNumber() != null ? sale.getSaleNumber() : String.valueOf(sale.getId());
    }

    /** Conserva las notas anteriores; si no caben, se recortan las más viejas. */
    private static void addNote(OnlineSaleReturnEntity header, String note) {
        if (note == null || note.isBlank()) {
            return;
        }
        String previous = header.getReceptionNotes();
        String all = previous == null || previous.isBlank() ? note.trim() : previous + " | " + note.trim();
        header.setReceptionNotes(all.length() <= 500 ? all : all.substring(all.length() - 500));
    }
}
