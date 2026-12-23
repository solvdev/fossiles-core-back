package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class LeatherControlServiceTest {

    @Test
    void rangoPorDefectoEsDelUnoDelMesAHoy() throws BusinessException {
        LocalDate[] r = LeatherControlService.range(null, LocalDate.of(2026, 12, 3));
        assertEquals(LocalDate.of(2026, 12, 1), r[0]);
        assertEquals(LocalDate.of(2026, 12, 3), r[1]);
    }

    @Test
    void rangoInvertidoOMuyLargoSeRechaza() {
        assertThrows(BusinessException.class,
                () -> LeatherControlService.range(LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 1)));
        assertThrows(BusinessException.class,
                () -> LeatherControlService.range(LocalDate.of(2020, 1, 1), LocalDate.of(2026, 12, 1)));
    }

    @Test
    void valorRedondeaAQuetzalesConDosDecimales() {
        assertEquals(new BigDecimal("1234.57"),
                LeatherControlService.money(new BigDecimal("100.125"), new BigDecimal("12.3303")));
        assertEquals(BigDecimal.ZERO, LeatherControlService.money(null, BigDecimal.TEN));
    }
}
