package com.cnsportiot.cloud.repository;

import com.cnsportiot.cloud.domain.entity.AcademicTerm;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface AcademicTermRepository extends JpaRepository<AcademicTerm, UUID> {

    List<AcademicTerm> findAllByOrderByStartDateDesc();

    boolean existsByName(String name);
}
