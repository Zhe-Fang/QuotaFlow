package com.quotaflow.tenant.service;

import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * Validates upstream LLM channel base URLs against SSRF targets including loopback,
 * link-local, RFC1918 private networks, IPv6 ULA, cloud metadata endpoints, and internal service names.
 */
@Component
public class ChannelUrlValidator {

    private static final Set<String> BLOCKED_INTERNAL_HOSTS = Set.of(
            "localhost",
            "tenant-service",
            "billing-service",
            "ledger-service",
            "gateway",
            "nacos",
            "mysql",
            "redis",
            "rabbitmq",
            "metadata.google.internal",
            "100.100.100.200",
            "0.0.0.0",
            "::"
    );

    public String validateBaseUrl(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel baseUrl must not be blank");
        }
        String trimmed = rawBaseUrl.trim();
        if (trimmed.startsWith("mock://")) {
            return trimmed;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Invalid channel baseUrl: " + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel baseUrl must use http://, https://, or mock://");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String cleanHost = stripIpv6Brackets(host);
        if (isBlockedHostName(cleanHost)) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST,
                    "Blocked restricted or internal host in channel baseUrl: " + host);
        }
        validateResolvedAddresses(host, cleanHost);
        return trimmed;
    }

    public int validateTimeoutMs(int timeoutMs) {
        if (timeoutMs <= 0) {
            return 8000;
        }
        if (timeoutMs < 500 || timeoutMs > 120_000) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel timeoutMs must be between 500 and 120000 ms");
        }
        return timeoutMs;
    }

    private String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private boolean isBlockedHostName(String cleanHost) {
        return cleanHost.isEmpty()
                || cleanHost.startsWith("169.254.")
                || cleanHost.contains("169.254.")
                || cleanHost.endsWith(".localhost")
                || cleanHost.startsWith("quotaflow-")
                || BLOCKED_INTERNAL_HOSTS.contains(cleanHost);
    }

    private void validateResolvedAddresses(String originalHost, String cleanHost) {
        try {
            for (InetAddress addr : InetAddress.getAllByName(cleanHost)) {
                if (isBlockedAddress(addr)) {
                    throw new QuotaFlowException(ErrorCode.BAD_REQUEST,
                            "Blocked loopback/private/link-local address in channel baseUrl: " + originalHost);
                }
            }
        } catch (QuotaFlowException qfe) {
            throw qfe;
        } catch (UnknownHostException ignored) {
            // Allow unresolvable hosts in offline unit tests (runtime HTTP call will fail safely)
        }
    }

    private boolean isBlockedAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isAnyLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        // Block IPv6 Unique Local Addresses (fc00::/7)
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
    }
}
