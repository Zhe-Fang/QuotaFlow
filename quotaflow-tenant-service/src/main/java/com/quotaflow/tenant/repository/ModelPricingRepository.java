package com.quotaflow.tenant.repository;

import com.quotaflow.tenant.entity.ModelPricingEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ModelPricingRepository extends JpaRepository<ModelPricingEntity, Long> {
    Optional<ModelPricingEntity> findByModelNameAndEnabledTrue(String modelName);
    Optional<ModelPricingEntity> findByModelName(String modelName);
    List<ModelPricingEntity> findByEnabledTrue();
}
