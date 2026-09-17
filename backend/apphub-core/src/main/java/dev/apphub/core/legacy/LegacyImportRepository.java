package dev.apphub.core.legacy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface LegacyImportRepository extends JpaRepository<LegacyImport, Long> {

    /** The digest is the batch identity, so a replayed package must find the original batch. */
    Optional<LegacyImport> findBySourceDigest(String sourceDigest);
}
