package com.cnsportiot.cloud.repository;

import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface HolidayEntryRepository extends JpaRepository<HolidayEntry, UUID> {

    List<HolidayEntry> findByDayBetweenOrderByDayAsc(LocalDate from, LocalDate to);

    Optional<HolidayEntry> findByDay(LocalDate day);

    List<HolidayEntry> findByDayIn(Collection<LocalDate> days);
}
