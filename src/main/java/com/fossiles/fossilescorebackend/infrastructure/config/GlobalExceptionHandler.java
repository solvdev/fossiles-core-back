package com.fossiles.fossilescorebackend.infrastructure.config;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.OtherRentConflictException;
import com.fossiles.fossilescorebackend.application.exception.LfPackingConflictException;
import com.fossiles.fossilescorebackend.application.exception.LfPackingForbiddenException;
import com.fossiles.fossilescorebackend.application.exception.LfPackingUnauthenticatedException;
import com.fossiles.fossilescorebackend.application.exception.ProductionOrderItemConflictException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationExceptions(MethodArgumentNotValidException ex) {
        Map<String, Object> errors = new HashMap<>();
        Map<String, String> fieldErrors = new HashMap<>();
        
        ex.getBindingResult().getAllErrors().forEach((error) -> {
            String fieldName = ((FieldError) error).getField();
            String errorMessage = error.getDefaultMessage();
            fieldErrors.put(fieldName, errorMessage);
        });
        
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.BAD_REQUEST.value());
        errors.put("errors", fieldErrors);
        errors.put("message", "Validation failed");
        
        return new ResponseEntity<>(errors, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleResourceNotFoundException(ResourceNotFoundException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.NOT_FOUND.value());
        errors.put("message", ex.getMessage());
        
        return new ResponseEntity<>(errors, HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Map<String, Object>> handleBusinessException(BusinessException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.BAD_REQUEST.value());
        errors.put("message", ex.getMessage());
        rememberRejection(ex.getMessage());

        return new ResponseEntity<>(errors, HttpStatus.BAD_REQUEST);
    }

    /** Deja el motivo en la petición para que la bitácora de actividad lo guarde junto al intento. */
    private static void rememberRejection(String message) {
        try {
            if (message != null && RequestContextHolder.getRequestAttributes() != null) {
                RequestContextHolder.getRequestAttributes().setAttribute(
                        UserActivityFilter.REJECTION_MESSAGE_ATTRIBUTE, message, RequestAttributes.SCOPE_REQUEST);
            }
        } catch (RuntimeException ignored) {
            // La bitácora es accesoria: nunca debe cambiar la respuesta de error.
        }
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(AccessDeniedException ex) {
        return body(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        return body(status != null ? status : HttpStatus.BAD_REQUEST, ex.getReason());
    }

    // Parámetros con formato inválido son errores del cliente; el mensaje no expone tipos internos.
    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class,
            HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequestFormat(Exception ex) {
        String parameter = ex instanceof MethodArgumentTypeMismatchException mismatch ? mismatch.getName()
                : ex instanceof MissingServletRequestParameterException missing ? missing.getParameterName() : null;
        return body(HttpStatus.BAD_REQUEST, parameter != null
                ? "El parámetro '" + parameter + "' falta o tiene un formato inválido."
                : "El cuerpo de la petición tiene un formato inválido.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        return body(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", status.value());
        errors.put("message", message);
        rememberRejection(message);
        return new ResponseEntity<>(errors, status);
    }

    @ExceptionHandler(OtherRentConflictException.class)
    public ResponseEntity<Map<String, Object>> handleOtherRentConflict(OtherRentConflictException ex) {
        return body(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(ProductionOrderItemConflictException.class)
    public ResponseEntity<Map<String, Object>> handleProductionOrderItemConflict(
            ProductionOrderItemConflictException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.CONFLICT.value());
        errors.put("message", ex.getMessage());
        return new ResponseEntity<>(errors, HttpStatus.CONFLICT);
    }

    /** Cajas de Luis Felipe: 409 con código y detalle (qué pieza falta, cuánto hay disponible...). */
    @ExceptionHandler(LfPackingConflictException.class)
    public ResponseEntity<Map<String, Object>> handleLfPackingConflict(LfPackingConflictException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.CONFLICT.value());
        errors.put("code", ex.getCode());
        errors.put("message", ex.getMessage());
        errors.put("details", ex.getDetails());
        return new ResponseEntity<>(errors, HttpStatus.CONFLICT);
    }

    @ExceptionHandler(LfPackingUnauthenticatedException.class)
    public ResponseEntity<Map<String, Object>> handleLfPackingUnauthenticated(LfPackingUnauthenticatedException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.UNAUTHORIZED.value());
        errors.put("code", "LF_PACKING_UNAUTHENTICATED");
        errors.put("message", ex.getMessage());
        return new ResponseEntity<>(errors, HttpStatus.UNAUTHORIZED);
    }

    @ExceptionHandler(LfPackingForbiddenException.class)
    public ResponseEntity<Map<String, Object>> handleLfPackingForbidden(LfPackingForbiddenException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.FORBIDDEN.value());
        errors.put("code", "LF_PACKING_FORBIDDEN");
        errors.put("message", ex.getMessage());
        return new ResponseEntity<>(errors, HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleDataIntegrityViolationException(DataIntegrityViolationException ex) {
        Map<String, Object> errors = new HashMap<>();
        errors.put("timestamp", LocalDateTime.now());
        errors.put("status", HttpStatus.BAD_REQUEST.value());
        
        String message = ex.getMessage();
        if (message != null && message.contains("foreign key constraint")) {
            if (message.contains("bom_product_id_fkey")) {
                errors.put("message", "No se puede eliminar el producto porque tiene BOM(s) asociada(s). Elimine primero las BOMs asociadas antes de eliminar el producto.");
            } else if (message.contains("bom_item_bom_id_fkey")) {
                errors.put("message", "No se puede eliminar la BOM porque tiene items asociados. Elimine primero los items de la BOM.");
            } else if (message.contains("payroll_run_line_employee_id_fkey") || message.contains("employee_charge_employee_id_fkey")) {
                errors.put("message", "El colaborador tiene planillas o cargos registrados; márquelo inactivo con su fecha de baja en lugar de eliminarlo.");
            } else {
                errors.put("message", "No se puede realizar esta operación porque existen registros relacionados. Elimine primero los registros asociados.");
            }
        } else if (message != null && message.contains("idx_internal_shipment_request_slip_number")) {
            // El INSERT de la solicitud también nombra product_shipment_id; por eso va antes de los casos de envío.
            errors.put("message", "Esa boleta de solicitud ya se registró en otra solicitud. Use el número de la boleta física.");
        } else if (message != null && message.contains("uq_payroll_run_active_date")) {
            errors.put("message", "Ya existe una planilla activa para ese grupo y fecha. Recargue la lista.");
        } else if (message != null && message.contains("location_id") && message.contains("product_shipment")) {
            errors.put("message",
                    "La base de datos exige kiosko en envíos, pero esta orden va solo con dirección. "
                            + "Ejecute en PostgreSQL: ALTER TABLE product_shipment ALTER COLUMN location_id DROP NOT NULL; "
                            + "(script: scripts/migration-product-shipment-opi-null-location.sql)");
        } else if (message != null && message.contains("shipment_number")) {
            errors.put("message",
                    "Ya existe un envío con ese número en el sistema. "
                            + "Recargue la página y vuelva a generar; el envío físico usará un correlativo distinto al ENVP del documento.");
        } else if (message != null && message.contains("product_shipment_detail")) {
            errors.put("message",
                    "Hay líneas duplicadas en el envío (mismo producto/color/talla). Revise los ítems de la orden de producción.");
        } else if (message != null && message.contains("product_shipment")) {
            errors.put("message", "No se pudo guardar el envío por un conflicto en la base de datos. Recargue e intente de nuevo.");
        } else if (isCustomerNitUniqueViolation(message)) {
            errors.put("message",
                    "La base de datos todavía exige NIT único, pero varios clientes pueden facturar al mismo NIT. "
                            + "Ejecute en PostgreSQL: scripts/migration-customer-nit-non-unique.sql");
        } else {
            errors.put("message", "No se puede realizar esta operación debido a restricciones de integridad de datos.");
        }
        
        return new ResponseEntity<>(errors, HttpStatus.BAD_REQUEST);
    }

    private static boolean isCustomerNitUniqueViolation(String message) {
        String lower = message.toLowerCase();
        return lower.contains("customer_nit")
                || lower.contains("uq_customer_nit")
                || (lower.contains("customer") && lower.contains("key (nit)="));
    }

    /**
     * El cliente (móvil / pestaña cerrada) cortó la conexión. No hay respuesta que escribir.
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleDisconnectedAsync(AsyncRequestNotUsableException ex) {
        log.debug("Cliente desconectado (SSE/async): {}", ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGenericException(Exception ex) {
        if (isDisconnectedClient(ex)) {
            log.debug("Cliente desconectado: {}", ex.getMessage());
            return null;
        }
        // El detalle técnico queda en el log; la respuesta solo lleva la referencia para buscarlo.
        String reference = UUID.randomUUID().toString().substring(0, 8);
        log.error("Error no controlado en API [ref {}]", reference, ex);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "Ocurrió un error interno. Referencia: " + reference);
    }

    private static boolean isDisconnectedClient(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            String name = current.getClass().getSimpleName();
            String message = current.getMessage() != null ? current.getMessage().toLowerCase() : "";
            if (current instanceof AsyncRequestNotUsableException
                    || "ClientAbortException".equals(name)
                    || (current instanceof IOException
                    && (message.contains("broken pipe")
                    || message.contains("connection reset")
                    || message.contains("aborted")))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}

