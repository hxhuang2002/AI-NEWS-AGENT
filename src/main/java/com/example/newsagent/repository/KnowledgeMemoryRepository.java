package com.example.newsagent.repository;

import com.example.newsagent.entity.KnowledgeMemory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeMemoryRepository extends JpaRepository<KnowledgeMemory, Long> {
    List<KnowledgeMemory> findTop5ByUserIdOrderByTimestampDesc(Long userId);
    List<KnowledgeMemory> findTop20ByUserIdOrderByTimestampDesc(Long userId);
    List<KnowledgeMemory> findAllByUserIdOrderByTimestampDesc(Long userId);
    Optional<KnowledgeMemory> findFirstByUserIdAndSourceUrlOrderByTimestampDesc(Long userId, String sourceUrl);
    List<KnowledgeMemory> findByUserIdAndSourceUrlOrderByTimestampDesc(Long userId, String sourceUrl);
    long countByUserIdAndSourceUrl(Long userId, String sourceUrl);
}
