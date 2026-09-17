package dev.apphub.core.legacy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LegacyRecordRepository extends JpaRepository<LegacyRecord, Long> {
    List<LegacyRecord> findByImportId(Long importId);
}
