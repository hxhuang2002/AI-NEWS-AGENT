package com.example.newsagent.repository;

import com.example.newsagent.entity.ArticleCache;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.Collection;
import java.util.List;

public interface ArticleCacheRepository extends JpaRepository<ArticleCache, Long> {
    Optional<ArticleCache> findByUrl(String url);
    List<ArticleCache> findAllByUrlIn(Collection<String> urls);
    List<ArticleCache> findTop20ByOrderByPublishTimeDesc();
    List<ArticleCache> findTop20ByBroadCategoryOrderByPublishTimeDesc(String broadCategory);
    List<ArticleCache> findTop100ByOrderByPublishTimeDesc();
}
