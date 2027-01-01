package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;

/** Cada fila autoriza a una cuenta a trabajar una sección de corridas. */
@Entity
@Table(name = "payroll_user_section", uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "pay_group"}))
@Getter
public class PayrollUserSectionEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "pay_group", nullable = false, length = 20)
    private String payGroup;
}
