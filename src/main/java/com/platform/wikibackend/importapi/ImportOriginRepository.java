package com.platform.wikibackend.importapi;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ImportOriginRepository extends JpaRepository<ImportOrigin, Long> {
    Optional<ImportOrigin> findByKindAndImportKey(ImportOrigin.Kind kind, String importKey);
}
