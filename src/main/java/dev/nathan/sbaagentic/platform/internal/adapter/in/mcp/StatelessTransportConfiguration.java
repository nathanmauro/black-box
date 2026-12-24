package dev.nathan.sbaagentic.platform.internal.adapter.in.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.server.transport.WebMvcStatelessServerTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.util.List;
import java.util.Map;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerStatelessAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerStdioDisabledCondition;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(McpServerStreamableHttpProperties.class)
@Conditional({
    McpServerStdioDisabledCondition.class,
    McpServerStatelessAutoConfiguration.EnabledStatelessServerCondition.class
})
class StatelessTransportConfiguration {
    /** The auto-configured transport, except that it takes JSON bodies only, as the MCP spec requires. */
    @Bean
    WebMvcStatelessServerTransport webMvcStatelessServerTransport(
            @Qualifier("mcpServerObjectMapper") ObjectMapper objectMapper,
            McpServerStreamableHttpProperties properties) {
        return WebMvcStatelessServerTransport.builder()
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .messageEndpoint(properties.getMcpEndpoint())
                .securityValidator(StatelessTransportConfiguration::requireJson)
                .build();
    }

    private static void requireJson(Map<String, List<String>> headers) throws ServerTransportSecurityException {
        List<String> types = headers.getOrDefault(HttpHeaders.CONTENT_TYPE, List.of());
        try {
            if (types.size() == 1
                    && MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(types.getFirst()))) {
                return;
            }
        } catch (InvalidMediaTypeException malformed) {
            // Refused below like any other type.
        }
        throw new ServerTransportSecurityException(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(), "Send MCP requests with Content-Type: application/json");
    }

    @Bean
    @Primary
    McpStatelessServerTransport statelessServerTransport(WebMvcStatelessServerTransport web) {
        return new McpStatelessServerTransport() {
            @Override
            public void setMcpHandler(McpStatelessServerHandler handler) {
                web.setMcpHandler(new MethodErrors(handler));
            }

            @Override
            public Mono<Void> closeGracefully() {
                return web.closeGracefully();
            }

            @Override
            public List<String> protocolVersions() {
                return web.protocolVersions();
            }
        };
    }

    record MethodErrors(McpStatelessServerHandler delegate) implements McpStatelessServerHandler {
        @Override
        public Mono<McpSchema.JSONRPCResponse> handleRequest(
                McpTransportContext context, McpSchema.JSONRPCRequest request) {
            // SDK 0.18.2 reports a missing dispatch entry as an unstructured exception.
            return delegate.handleRequest(context, request).onErrorResume(McpError.class, error -> {
                if (error.getJsonRpcError() != null
                        || !("Missing handler for request type: " + request.method()).equals(error.getMessage())) {
                    return Mono.error(error);
                }
                var missing = new McpSchema.JSONRPCResponse.JSONRPCError(
                        McpSchema.ErrorCodes.METHOD_NOT_FOUND, "Method not found", null);

                return Mono.just(new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION, request.id(), null, missing));
            });
        }

        @Override
        public Mono<Void> handleNotification(McpTransportContext context, McpSchema.JSONRPCNotification notification) {
            return delegate.handleNotification(context, notification);
        }
    }
}
