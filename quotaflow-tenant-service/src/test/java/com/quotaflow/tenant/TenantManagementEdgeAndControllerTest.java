package com.quotaflow.tenant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.tenant.config.MdcRequestTraceFilter;
import com.quotaflow.tenant.controller.TenantAdminController;
import com.quotaflow.tenant.controller.TenantExceptionHandler;
import com.quotaflow.tenant.entity.ApiKeyEntity;
import com.quotaflow.tenant.entity.ModelPricingEntity;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.entity.UpstreamChannelEntity;
import com.quotaflow.tenant.repository.ApiKeyRepository;
import com.quotaflow.tenant.repository.ModelPricingRepository;
import com.quotaflow.tenant.repository.TenantRepository;
import com.quotaflow.tenant.repository.UpstreamChannelRepository;
import com.quotaflow.tenant.service.TenantManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantManagementEdgeAndControllerTest {

    @Mock
    private TenantRepository tenantRepository;
    @Mock
    private ApiKeyRepository apiKeyRepository;
    @Mock
    private ModelPricingRepository modelPricingRepository;
    @Mock
    private UpstreamChannelRepository upstreamChannelRepository;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private TenantManagementService service;
    private TenantAdminController controller;

    @BeforeEach
    void setUp() {
        service = new TenantManagementService(
                tenantRepository, apiKeyRepository, modelPricingRepository,
                upstreamChannelRepository, redisTemplate, new ObjectMapper()
        );
        controller = new TenantAdminController(service);
    }

    @Test
    void rejectsDuplicateTenantNameAndCreatesValidTenant() {
        TenantEntity existing = new TenantEntity();
        existing.setName("Core-Team");
        when(tenantRepository.findByName("Core-Team")).thenReturn(Optional.of(existing));

        QuotaFlowException ex = assertThrows(QuotaFlowException.class, () -> service.createTenant("Core-Team", 500_000L));
        assertEquals(ErrorCode.BAD_REQUEST, ex.errorCode());

        when(tenantRepository.findByName("New-Team")).thenReturn(Optional.empty());
        when(tenantRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        TenantEntity created = service.createTenant("  New-Team ", -100L);
        assertEquals("New-Team", created.getName());
        assertEquals(0L, created.getAlertThresholdMicroUsd());
    }

    @Test
    void toggleChannelEvictsExactModelKeysWithoutCallingBlockingRedisKeys() {
        UpstreamChannelEntity ch = new UpstreamChannelEntity();
        ch.setId(1L);
        ch.setName("deepseek-live");
        ch.setEnabled(true);
        when(upstreamChannelRepository.findById(1L)).thenReturn(Optional.of(ch));
        when(upstreamChannelRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ModelPricingEntity m1 = new ModelPricingEntity();
        m1.setModelName("gpt-6.1-sol");
        ModelPricingEntity m2 = new ModelPricingEntity();
        m2.setModelName("deepseek-flash");
        when(modelPricingRepository.findAll()).thenReturn(List.of(m1, m2));

        UpstreamChannelEntity toggled = service.toggleChannel(1L);
        assertFalse(toggled.isEnabled());
        verify(redisTemplate, never()).keys(anyString());
        verify(redisTemplate).delete(List.of("qf:model:gpt-6.1-sol", "qf:model:deepseek-flash"));
    }

    @Test
    void disableApiKeyDeletesL2AndBroadcastsPubSubInvalidation() {
        ApiKeyEntity key = new ApiKeyEntity();
        key.setId(9L);
        key.setKeyHash("abc123hash");
        key.setStatus("ACTIVE");
        when(apiKeyRepository.findById(9L)).thenReturn(Optional.of(key));
        when(apiKeyRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ApiKeyEntity disabled = service.disableApiKey(9L);
        assertEquals("DISABLED", disabled.getStatus());
        verify(redisTemplate).delete(QuotaFlowConstants.REDIS_API_KEY_CACHE + "abc123hash");
        verify(redisTemplate).convertAndSend(QuotaFlowConstants.REDIS_API_KEY_INVALIDATE_CHANNEL, "abc123hash");
    }

    @Test
    void getModelRouteRecoversFromCorruptedCacheJsonAndRejectsBlankModel() {
        assertThrows(QuotaFlowException.class, () -> service.getModelRoute("   "));

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("qf:model:gpt-6.1-sol")).thenReturn("{corrupted-json");
        ModelPricingEntity pricing = new ModelPricingEntity();
        pricing.setModelName("gpt-6.1-sol");
        pricing.setInputPricePer1kMicroUsd(2000L);
        pricing.setOutputPricePer1kMicroUsd(8000L);
        pricing.setDefaultMaxTokens(1024);
        pricing.setEnabled(true);
        when(modelPricingRepository.findByModelNameAndEnabledTrue("gpt-6.1-sol")).thenReturn(Optional.of(pricing));
        when(upstreamChannelRepository.findByEnabledTrueOrderByPriorityAscIdAsc()).thenReturn(List.of());

        ModelRouteInfo route = service.getModelRoute("gpt-6.1-sol");
        assertEquals("gpt-6.1-sol", route.modelName());
        assertEquals(2000L, route.inputPricePer1kMicroUsd());
    }

    @Test
    void adminControllerAndExceptionHandlerWrapResponsesWithRequestId() {
        when(tenantRepository.findAll()).thenReturn(List.of());
        ApiResponse<List<TenantEntity>> tenantsResp = controller.listTenants("req-adm-1");
        assertEquals("OK", tenantsResp.code());
        assertEquals("req-adm-1", tenantsResp.requestId());

        when(modelPricingRepository.findByModelName("deepseek-flash")).thenReturn(Optional.empty());
        when(modelPricingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        ApiResponse<ModelPricingEntity> modelResp = controller.upsertModel(
                new TenantAdminController.UpsertModelRequest("deepseek-flash", 280L, 420L, 2048), "req-adm-2"
        );
        assertEquals("deepseek-flash", modelResp.data().getModelName());

        TenantExceptionHandler handler = new TenantExceptionHandler();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-err-1");
        ResponseEntity<ApiResponse<Void>> errResp = handler.handleQuotaFlow(
                new QuotaFlowException(ErrorCode.TENANT_NOT_FOUND, "Tenant 99 missing"), req
        );
        assertEquals(404, errResp.getStatusCode().value());
        assertEquals("req-err-1", errResp.getBody().requestId());
    }

    @Test
    void mdcFilterBindsTraceContextAndAlwaysClearsInFinally() throws Exception {
        MdcRequestTraceFilter filter = new MdcRequestTraceFilter();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-mdc-tenant");
        req.addHeader(QuotaFlowConstants.HEADER_TENANT_ID, "42");

        AtomicReference<String> seenReq = new AtomicReference<>();
        AtomicReference<String> seenTenant = new AtomicReference<>();

        assertThrows(IllegalStateException.class, () -> filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> {
            seenReq.set(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID));
            seenTenant.set(MDC.get(QuotaFlowConstants.MDC_TENANT_ID));
            throw new IllegalStateException("downstream failure");
        }));

        assertEquals("req-mdc-tenant", seenReq.get());
        assertEquals("42", seenTenant.get());
        assertNull(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID), "MDC must be cleared after request");
        assertNull(MDC.get(QuotaFlowConstants.MDC_TENANT_ID), "MDC must be cleared after request");
    }
}
