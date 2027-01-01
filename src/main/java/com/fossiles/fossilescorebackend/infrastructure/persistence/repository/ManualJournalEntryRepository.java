package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ManualJournalEntryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

@Repository
public interface ManualJournalEntryRepository extends JpaRepository<ManualJournalEntryEntity, Long> {
    List<ManualJournalEntryEntity> findByEntryDateBetweenOrderByEntryDateDescIdDesc(LocalDate from, LocalDate to);
}
