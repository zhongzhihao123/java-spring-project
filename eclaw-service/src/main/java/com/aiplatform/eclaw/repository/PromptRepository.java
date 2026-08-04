package com.aiplatform.eclaw.repository;

import com.aiplatform.eclaw.entity.Prompt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PromptRepository extends JpaRepository<Prompt, Long> {

    List<Prompt> findByCategoryOrderByUsageCountDesc(String category);

    List<Prompt> findByIsSystemTrueOrderByUsageCountDesc();

    List<Prompt> findByNameContainingOrDescriptionContainingOrderByName(String name, String description);

    List<Prompt> findAllByOrderByUsageCountDesc();
}
