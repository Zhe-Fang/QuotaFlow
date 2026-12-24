package com.quotaflow.tenant.repository;

import com.quotaflow.tenant.entity.UpstreamChannelEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface UpstreamChannelRepository extends JpaRepository<UpstreamChannelEntity, Long> {
    List<UpstreamChannelEntity> findByEnabledTrueOrderByPriorityAscIdAsc();
    List<UpstreamChannelEntity> findAllByOrderByPriorityAscIdAsc();
}
